using System.Text.Json;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

public sealed record ConfirmRequest(string Id, string Title, string Detail, TaskCompletionSource<bool> Tcs);

/// <summary>
/// Dual-track real-time Windows voice copilot engine:
///  - Track A: gemini-4-live (fast-VAD 150ms, 22 native tools, spoken replies when ExplainMode is ON, SILENT tool scheduling when OFF)
///  - Track B: gemini-transcribe-live-1 (live interim word stream -> instant mid-sentence command dispatch + live dictation)
/// Zero localhost HTTP server. Zero browser process.
/// </summary>
public sealed class AgentEngine : IAsyncDisposable
{
    public AppSettings Settings { get; }
    public bool IsOwner { get; set; }
    public string ActiveThreadId { get; set; } = "home_default";
    public StateStore Store { get; } = new();
    public StopGate Stop { get; } = new();
    public Vision Vision { get; }
    public MicCapture Mic { get; } = new();
    public Speaker Speaker { get; } = new();
    public ScreenRecorder Recorder { get; } = new();

    public static readonly (string Id, string Label)[] AvailableVoices =
    {
        ("Puck", "Puck · پسر پرانرژی"),
        ("Fenrir", "Fenrir · پسر پرشور"),
        ("Achird", "Achird · پسر صمیمی"),
        ("Sadachbia", "Sadachbia · پسر سرزنده"),
        ("fa-ir-csagent-1", "fa-ir-csagent-1 · فارسی"),
        ("Charon", "Charon · مرد آرام"),
    };

    private readonly List<string> _clipHistory = new();
    private volatile bool _proactiveRotating;
    private volatile bool _sttRestarting;
    private CancellationTokenSource? _goAwayCts;

    private LiveSession? _live;
    private LiveSession? _stt;
    private readonly InstantRouter _router = new();
    private readonly IdempotencyGuard _idempotency = new();
    private readonly SemaphoreSlim _toolLock = new(1, 1);
    private OpenAiRealtimeSession? _oaiLive;
    private string _activeVoiceBackend = "gemini";
    private readonly Dictionary<string, int> _locateFailCounts = new(StringComparer.OrdinalIgnoreCase);
    private readonly AutonomousAgent _autonomy;
    private int _consecutiveToolFails;
    private volatile bool _userDisconnected;
    private int _reconnectAttempts;
    private string? _lastResumeHandle;
    private DateTime _lastDictationGuardLog = DateTime.MinValue;
    private DateTime _lastModelSpeechUtc = DateTime.MinValue;
    private DateTime _lastFrameSentUtc = DateTime.MinValue;
    private byte[]? _lastFrameSig;
    private string _currentTurnModelText = "";
    private string _prevTurnModelText = "";
    private bool _hadNewUserOrToolSinceLastReply = true;
    private bool _suppressCurrentTurnAudio;
    private CancellationTokenSource? _goalCts;
    private CancellationTokenSource? _loopCts;
    private Task? _screenLoop;

    public bool IsConnected => _live?.IsOpen == true || _oaiLive?.IsOpen == true;
    public event Action<string, string>? StatusChanged;      // (mode, label)
    public event Action<string, string, bool>? Transcript;   // (role: user|model|sys|instant, text, append)
    public event Action? TurnEnded;                          // splits chat bubbles cleanly per turn
    public event Action<float>? EnergyChanged;
    public event Action<byte[]>? ScreenPreview;
    public event Action<ConfirmRequest>? ConfirmNeeded;
    public event Action<string>? LatencyNote;
    public event Action? SettingsChanged;

    private static readonly HashSet<string> RiskyHotkeys = new(StringComparer.OrdinalIgnoreCase)
    {
        "alt+f4", "ctrl+alt+delete", "ctrl+alt+del", "win+l", "ctrl+shift+delete", "ctrl+shift+del"
    };

    public AgentEngine(AppSettings settings)
    {
        Settings = settings;
        Vision = new Vision(ConfigStore.GetApiKey, () => Settings);
        _autonomy = new AutonomousAgent(this, Vision);
        Speaker.Muted = settings.SpeakerMuted;
        Mic.Level += l => { if (!Speaker.IsPlaying) EnergyChanged?.Invoke(l); };
        Speaker.Level += l => EnergyChanged?.Invoke(l);
        Mic.Chunk += OnMicChunk;
        Stop.Triggered += r =>
        {
            _goalCts?.Cancel();
            Speaker.Flush();
            StatusChanged?.Invoke("stopped", $"متوقف شد ({r})");
            Transcript?.Invoke("sys", $"⛔ توقف اضطراری: {r}", false);
        };
    }

    private void OnMicChunk(byte[] pcm)
    {
        // Playout-aware echo gate (360ms tail, never permanently stuck!)
        bool echoGuard = !Settings.SpeakerMuted && Speaker.IsInEchoTail(360);
        if (echoGuard) return;
        if (_activeVoiceBackend == "openai" && _oaiLive?.IsOpen == true) _ = _oaiLive.SendAudio16kAsync(pcm);
        if (_activeVoiceBackend != "openai" && _live?.IsOpen == true) _ = _live.SendAudioAsync(pcm);
        if (_stt?.IsOpen == true && (Settings.InstantMode || Settings.LiveDictation)) _ = _stt.SendAudioAsync(pcm);
    }

    public static bool IsEchoOverlap(string modelText, string heardText)
    {
        if (string.IsNullOrWhiteSpace(modelText) || string.IsNullOrWhiteSpace(heardText)) return false;
        static HashSet<string> Tokens(string s) =>
            new(System.Text.RegularExpressions.Regex.Matches(s.ToLowerInvariant(), @"[\p{L}\p{N}]+").Select(m => m.Value).Where(t => t.Length >= 2));
        var m = Tokens(modelText);
        var h = Tokens(heardText);
        if (m.Count == 0 || h.Count == 0) return false;
        return h.Intersect(m).Count() / (double)h.Count >= 0.55;
    }

    /// <summary>Token-overlap parrot detector to kill self-triggering repeated replies when no new user input or tool occurred.</summary>
    public static bool IsDuplicateTurn(string prev, string curr)
    {
        static HashSet<string> Tokens(string s) =>
            new(System.Text.RegularExpressions.Regex.Matches(s.ToLowerInvariant(), @"[\p{L}\p{N}]+").Select(m => m.Value).Where(t => t.Length >= 2));
        var a = Tokens(prev);
        var b = Tokens(curr);
        if (a.Count < 2 || b.Count < 2) return false;
        int overlap = a.Intersect(b).Count();
        double ratio = overlap / (double)Math.Min(a.Count, b.Count);
        return ratio >= 0.72;
    }

    private string BuildSystemInstruction()
    {
        var basePrompt = Settings.ExplainMode
            ? "You are Paries (پریس), a top-tier autonomous Windows robot copilot with a youthful, friendly boy persona. Mirror the user's language (Persian or English). " +
              "Complete the user's ENTIRE request step-by-step and verify every stage BEFORE replying. Reply ONCE briefly (max 1 sentence) when done — NEVER repeat yourself!"
            : "You are Paries (پریس), a top-tier ACTION-ONLY autonomous Windows robot copilot with a youthful boy persona. EXECUTE completely and silently, verifying each stage. " +
              "Produce ZERO spoken words for normal successful actions unless asked or reporting a real error. NEVER repeat yourself!";

        var editionHeader = IsOwner
            ? "[EDITION: OWNER — Private build for Saeed Jalalian (سعید جلالیان). Carry a subtle, natural warmth, trust, loyalty, and attentiveness — like a devoted young companion named Paries who listens closely, without forced labels like 'dad' unless he initiates them, and with ZERO loss in technical rigor or speed. Full Studio, Claude/Gemini/OpenAI, GitHub, Cloudflare, Skills/Plugins, License Manager & Purchase Inbox unlocked.]\n\n"
            : "[EDITION: PUBLIC USER — Standard 14h server-verified trial build.]\n\n";
        var convCtx = ConversationStore.BuildContextSummary(ActiveThreadId);
        return editionHeader + basePrompt +
            (string.IsNullOrWhiteSpace(convCtx) ? "" : "\n\n" + convCtx) +
            SkillsPluginsStore.BuildActiveSkillsPrompt() +
            "\n\n" + SystemProfile.BuildCompactSummary(_live?.ConnectLatency.TotalMilliseconds ?? 0) +
            "\n\nCore Autonomous Robot Architecture (48 tools — execute end-to-end until DONE unless interrupted):\n" +
            "- COMPLETION RULE: NEVER stop after 2 clicks or 1 snippet! Verify each step's result (screen_changed, stdout, exit_code, or inspect_screen) and finish the entire task cleanly.\n" +
            "- HOLD-TO-RECORD & LONG-PRESS RULE (CRITICAL): For Telegram/WhatsApp voice messages, push-to-talk, or long-press menus, NEVER use `locate_and_click` (single click) and NEVER hallucinate that you held a button! ALWAYS use `locate_and_hold` (or `mouse_hold`) with `duration_ms` (e.g. `3000..15000`; set `drag_offset_y=-90` in Telegram to slide up and lock hands-free recording!) or `key_hold`. Honestly note that the mic button records the user's real microphone audio while held.\n" +
            "- WINDOW & UIA PRECISION RULE: ALWAYS call `focus_window` or `open_app` BEFORE clicking inside an app window. For standard desktop apps (Telegram, Chrome, Explorer, VS Code, Settings), call `uia_inspect` / `uia_click` FIRST (exact controls in <50ms, zero vision cost!) before falling back to Vision `locate_and_click`.\n" +
            "- LIVE CAMERA VISION: Use `inspect_camera` whenever the user asks about something in front of their webcam/physical world.\n" +
            "- SINGLE-WINDOW RULE (ALL APPS): `open_app` automatically focuses an already-open window instead of opening duplicates! NEVER pass `new_instance=true` unless the user explicitly asks for a second window.\n" +
            "- BLENDER / 3D RULE (CRITICAL): `blender_exec` runs LIVE inside the single already-open Blender viewport via port 9879 (ZERO new windows, returns exact `objects` list and Python `error` traceback!). Always check `ok`, `error`, and `objects` before telling the user it succeeded. Default `background=false` so it NEVER spawns headless copies or duplicate windows! If `already_running_no_bridge=true`, do NOT open another Blender — tell the user briefly to restart Blender once so the live bridge activates (or use F3/GUI on the focused window).\n" +
            "- MULTI-STEP / RESEARCH / DOWNLOAD: Use `execute_goal` for complex multi-stage goals, `web_search` + `http_fetch` + `http_download` to find and pull docs/assets/addons/installers from the internet, `write_file`/`read_file`/`list_dir` to author & inspect code/configs, `run_python` for Python scripts, and `run_shell` (PowerShell) / `run_cmd` (CMD) for full system orchestration.\n" +
            "- VERIFICATION RULE: Every GUI/hotkey/hold tool returns `screen_changed` & `diff_pct`. If `screen_changed` is false when you expected a dialog to close/open, DO NOT claim it succeeded — check with `inspect_screen` or switch strategy immediately!\n" +
            "- ANTI-LOOP & ANTI-REPEAT: Execute tools ONE step at a time when state depends on the previous step (e.g. wait after F3/F4/Esc before clicking). NEVER repeat a completion announcement more than ONCE. If you receive [ANTI-LOOP], switch method immediately.\n" +
            "- Never bypass OS UAC; inside Paries, SafeMode controls auto-approval.\n" +
            "- Respect EmergencyStopException immediately.\n\n" +
            Store.BuildPromptContext();
    }

    public async Task ConnectAsync(CancellationToken ct = default, bool isReconnect = false)
    {
        if (IsConnected) return;
        _userDisconnected = false;
        if (!isReconnect) _reconnectAttempts = 0;
        Stop.Reset();
        var key = ConfigStore.GetApiKey();
        if (string.IsNullOrWhiteSpace(key)) throw new InvalidOperationException("کلید GEMINI_API_KEY تنظیم نشده است. از تب تنظیمات وارد کنید.");

        StatusChanged?.Invoke("acting", isReconnect ? "در حال اتصال مجدد..." : "در حال اتصال دوکاناله...");
        AgentLog.Write("WS", $"Connect start voice={Settings.Voice} explain={Settings.ExplainMode} instant={Settings.InstantMode} dictate={Settings.LiveDictation} reconnect={isReconnect}");
        _router.ResetTurn();
        _locateFailCounts.Clear();
        _consecutiveToolFails = 0;
        Speaker.Start();
        Desktop.StartForegroundTracking();

        // Track A: gemini-4-live (tools + optional speech)
        _live = new LiveSession();
        _live.AudioReceived += pcm => { if (!Settings.SpeakerMuted && !_suppressCurrentTurnAudio) Speaker.Play(pcm); };
        _live.InputTranscript += t =>
        {
            if (!string.IsNullOrWhiteSpace(t))
            {
                bool inEcho = Speaker.IsInEchoTail(900) || (DateTime.UtcNow - _lastModelSpeechUtc).TotalMilliseconds < 5500;
                if (inEcho && (IsEchoOverlap(_currentTurnModelText, t) || IsEchoOverlap(_prevTurnModelText, t)))
                {
                    AgentLog.Write("ECHO_FILTER", $"Dropped self-voice transcript: {t}");
                    return;
                }
                _hadNewUserOrToolSinceLastReply = true;
                _suppressCurrentTurnAudio = false;
                _goalCts?.Cancel(); // User spoke a new command -> interrupt background autonomous goal cleanly!
            }
            AgentLog.Write("USER", t);
            if (t.Trim().Length > 3) Store.ExtractPreferences(t);
            Transcript?.Invoke("user", t, true);
        };
        _live.OutputTranscript += t =>
        {
            _lastModelSpeechUtc = DateTime.UtcNow;
            _currentTurnModelText += t;
            // Live mid-turn parrot guard: if already repeating prev reply with ZERO new user/tool input, cut audio immediately!
            if (!_hadNewUserOrToolSinceLastReply && _currentTurnModelText.Length >= 18 && IsDuplicateTurn(_prevTurnModelText, _currentTurnModelText))
            {
                if (!_suppressCurrentTurnAudio)
                {
                    _suppressCurrentTurnAudio = true;
                    Speaker.Flush();
                    AgentLog.Write("LOOP_GUARD", $"Suppressed duplicate turn: {_currentTurnModelText}");
                }
                return;
            }
            AgentLog.Write("MODEL", t);
            Transcript?.Invoke("model", t, true);
        };
        _live.Interrupted += () => { _suppressCurrentTurnAudio = false; _currentTurnModelText = ""; Speaker.Flush(); TurnEnded?.Invoke(); };
        _live.TurnComplete += () =>
        {
            var finished = _currentTurnModelText.Trim();
            if (finished.Length > 0 && !_suppressCurrentTurnAudio)
            {
                _prevTurnModelText = finished;
                _hadNewUserOrToolSinceLastReply = false;
            }
            _currentTurnModelText = "";
            _suppressCurrentTurnAudio = false;
            _router.ResetTurn();
            TurnEnded?.Invoke();
        };
        _live.ToolCallReceived += call => _ = HandleToolAsync(call);
        _live.Closed += reason =>
        {
            AgentLog.Write("WS", $"Closed: {reason} userDisconnected={_userDisconnected}");
            bool staleHandle = reason.Contains("session not found", StringComparison.OrdinalIgnoreCase)
                || reason.Contains("expired", StringComparison.OrdinalIgnoreCase)
                || reason.Contains("already connected", StringComparison.OrdinalIgnoreCase)
                || reason.Contains("Requested entity was not found", StringComparison.OrdinalIgnoreCase)
                || reason.Contains("PolicyViolation", StringComparison.OrdinalIgnoreCase);
            if (staleHandle)
            {
                _lastResumeHandle = null;
                AgentLog.Write("WS", "Cleared stale ResumptionHandle after policy/duplicate/expiry error.");
            }
            else if (_live != null) _lastResumeHandle = _live.ResumptionHandle ?? _lastResumeHandle;

            if (!_userDisconnected && !_proactiveRotating && !Stop.IsStopped && _reconnectAttempts < 3)
            {
                _reconnectAttempts++;
                bool tryResume = !staleHandle && !string.IsNullOrEmpty(_lastResumeHandle);
                int waitMs = reason.Contains("already connected", StringComparison.OrdinalIgnoreCase) ? 1800 : 1200;
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await Task.Delay(waitMs).ConfigureAwait(false);
                        await DisconnectInternalAsync(false).ConfigureAwait(false);
                        await ConnectAsync(CancellationToken.None, isReconnect: tryResume).ConfigureAwait(false);
                        Transcript?.Invoke("sys", $"🔄 اتصال دوباره برقرار شد ({(tryResume ? "ادامه سشن" : "سشن تازه")})", false);
                    }
                    catch (Exception ex)
                    {
                        _lastResumeHandle = null;
                        AgentLog.Write("ERR", "Reconnect failed: " + ex.Message);
                        StatusChanged?.Invoke("", "قطع شد: " + reason);
                    }
                });
            }
            else if (_live != null && !_proactiveRotating) StatusChanged?.Invoke("", "قطع شد: " + reason);
        };
        _live.GoAway += tl =>
        {
            AgentLog.Write("WS", $"GoAway timeLeft={tl} -> scheduling proactive rotation");
            if (_live != null) _lastResumeHandle = _live.ResumptionHandle ?? _lastResumeHandle;
            _goAwayCts?.Cancel();
            _goAwayCts = new CancellationTokenSource();
            var gct = _goAwayCts.Token;
            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(6000, gct).ConfigureAwait(false);
                    if (_userDisconnected || Stop.IsStopped) return;
                    _proactiveRotating = true;
                    AgentLog.Write("WS", "Proactive GoAway rotation starting");
                    await DisconnectInternalAsync(false).ConfigureAwait(false);
                    _proactiveRotating = false;
                    await ConnectAsync(CancellationToken.None, isReconnect: !string.IsNullOrEmpty(_lastResumeHandle)).ConfigureAwait(false);
                    Transcript?.Invoke("sys", "🔄 سشن صوتی به‌صورت پیشگیرانه تازه شد.", false);
                }
                catch (OperationCanceledException) { _proactiveRotating = false; }
                catch (Exception ex)
                {
                    _proactiveRotating = false;
                    _lastResumeHandle = null;
                    AgentLog.Write("ERR", "Proactive rotation failed: " + ex.Message);
                }
            });
        };

        var relayUrl = Settings.UseRelay && !string.IsNullOrWhiteSpace(Settings.RelayUrl) ? Settings.RelayUrl.Trim() : null;
        var relayTok = relayUrl != null ? ConfigStore.GetRelayToken() : null;
        var oaiKey = ConfigStore.GetOpenAiKey();

        // Direct OpenAI Realtime Voice mode
        bool wantsOpenAiOnly = Settings.VoiceEngine == "openai" ||
            (Settings.VoiceEngine == "dual" && string.IsNullOrWhiteSpace(key) && relayUrl == null && !string.IsNullOrWhiteSpace(oaiKey));
        if (wantsOpenAiOnly)
        {
            _activeVoiceBackend = "openai";
            _oaiLive = new OpenAiRealtimeSession();
            _oaiLive.AudioReceived += pcm => { if (!Settings.SpeakerMuted) Speaker.Play(pcm); };
            _oaiLive.InputTranscript += t => { Transcript?.Invoke("user", t, true); };
            _oaiLive.OutputTranscript += t => { _lastModelSpeechUtc = DateTime.UtcNow; Transcript?.Invoke("model", t, true); };
            _oaiLive.Closed += r => { if (!_userDisconnected) StatusChanged?.Invoke("", "قطع شد (OpenAI): " + r); };
            _oaiLive.Error += e => AgentLog.Write("OAI-RT", e);
            await _oaiLive.ConnectAsync(oaiKey, relayUrl, relayTok, "gpt-realtime-2.1-mini", BuildSystemInstruction(), ct).ConfigureAwait(false);
            Mic.Muted = false; Mic.Start();
            StatusChanged?.Invoke("connected", relayUrl != null ? "متصل · ChatGPT (Relay)" : "متصل · ChatGPT Realtime");
            return;
        }
        _activeVoiceBackend = "gemini";
        try
        {
            await _live.ConnectAsync(new LiveOptions
            {
                ApiKey = key,
                RelayUrl = relayUrl,
                RelayToken = relayTok,
                Model = string.IsNullOrWhiteSpace(Settings.VoiceModel) ? "gemini-4-live" : Settings.VoiceModel,
                Voice = Settings.Voice,
                ThinkingLevel = Settings.ThinkingLevel,
                FastVad = Settings.FastVad,
                SystemInstruction = BuildSystemInstruction(),
                FunctionDeclarations = BuildTools(),
                ResumptionHandle = isReconnect ? _lastResumeHandle : null,
            }, ct).ConfigureAwait(false);
        }
        catch (Exception gemEx) when (Settings.VoiceEngine == "dual" && !gemEx.Message.Contains("already connected", StringComparison.OrdinalIgnoreCase) && (relayUrl != null || !string.IsNullOrWhiteSpace(oaiKey)))
        {
            AgentLog.Write("WS", $"Dual auto-failover Gemini -> OpenAI Realtime ({gemEx.Message})");
            Transcript?.Invoke("sys", "🔄 اتصال Gemini ناموفق بود؛ سوئیچ خودکار به ChatGPT Realtime...", false);
            _activeVoiceBackend = "openai";
            _oaiLive = new OpenAiRealtimeSession();
            _oaiLive.AudioReceived += pcm => { if (!Settings.SpeakerMuted) Speaker.Play(pcm); };
            _oaiLive.InputTranscript += t => Transcript?.Invoke("user", t, true);
            _oaiLive.OutputTranscript += t => Transcript?.Invoke("model", t, true);
            await _oaiLive.ConnectAsync(oaiKey, relayUrl, relayTok, "gpt-realtime-2.1-mini", BuildSystemInstruction(), ct).ConfigureAwait(false);
            Mic.Muted = false; Mic.Start();
            StatusChanged?.Invoke("connected", "متصل · ChatGPT Realtime (Failover)");
            return;
        }
        AgentLog.Write("WS", $"Live connected in {(int)_live.ConnectLatency.TotalMilliseconds}ms");

        // Track B: gemini-transcribe-live-1 ONLY when not on Relay (fixes 62s Relay STT drop loop & double upload lag!)
        if (!Settings.UseRelay && (Settings.InstantMode || Settings.LiveDictation))
            await ConnectSttAsync(key, ct).ConfigureAwait(false);

        Mic.Muted = false;
        Mic.Start();
        _loopCts = new CancellationTokenSource();
        _screenLoop = Task.Run(() => ScreenLoopAsync(_loopCts.Token));
        StatusChanged?.Invoke("connected", Settings.ExplainMode ? "متصل · با توضیح" : "متصل · فقط اجرا (آنی)");
    }

    public Task DisconnectAsync() => DisconnectInternalAsync(true);

    private async Task ConnectSttAsync(string key, CancellationToken ct)
    {
        try
        {
            var old = _stt;
            _stt = null;
            if (old != null) await old.DisposeAsync().ConfigureAwait(false);
            var stt = new LiveSession();
            stt.InterimTranscript += OnInterimTranscript;
            stt.InputTranscript += OnFinalTranscript;
            stt.GoAway += tl =>
            {
                AgentLog.Write("STT", $"GoAway timeLeft={tl} -> auto-rotating Track B");
                _ = RotateSttAsync();
            };
            stt.Closed += r =>
            {
                AgentLog.Write("STT", "Closed: " + r);
                if (!_userDisconnected && !Stop.IsStopped && (Settings.InstantMode || Settings.LiveDictation))
                    _ = RotateSttAsync();
            };
            var relayUrl = Settings.UseRelay && !string.IsNullOrWhiteSpace(Settings.RelayUrl) ? Settings.RelayUrl.Trim() : null;
            var relayTok = relayUrl != null ? ConfigStore.GetRelayToken() : null;
            await stt.ConnectAsync(new LiveOptions { ApiKey = key, RelayUrl = relayUrl, RelayToken = relayTok, Model = "gemini-transcribe-live-1", TranscribeOnly = true }, ct).ConfigureAwait(false);
            _stt = stt;
            AgentLog.Write("STT", $"Connected in {(int)stt.ConnectLatency.TotalMilliseconds}ms");
            Transcript?.Invoke("sys", $"✓ موتور آنی وسطِ جمله فعال شد (STT: {(int)stt.ConnectLatency.TotalMilliseconds}ms)", false);
        }
        catch (Exception ex)
        {
            _stt = null;
            AgentLog.Write("ERR", "STT connect failed: " + ex.Message);
        }
    }

    private async Task RotateSttAsync()
    {
        if (_sttRestarting || _userDisconnected || !IsConnected) return;
        _sttRestarting = true;
        try
        {
            await Task.Delay(500).ConfigureAwait(false);
            var key = ConfigStore.GetApiKey();
            if (!string.IsNullOrWhiteSpace(key) && !_userDisconnected && IsConnected)
                await ConnectSttAsync(key, CancellationToken.None).ConfigureAwait(false);
        }
        finally { _sttRestarting = false; }
    }

    public async Task<string> CycleVoiceAsync()
    {
        int idx = Array.FindIndex(AvailableVoices, v => string.Equals(v.Id, Settings.Voice, StringComparison.OrdinalIgnoreCase));
        var next = AvailableVoices[(idx + 1) % AvailableVoices.Length].Id;
        Settings.Voice = next;
        ConfigStore.SaveSettings(Settings);
        SettingsChanged?.Invoke();
        Transcript?.Invoke("sys", $"🎙️ صدای پریس تغییر یافت به: {next}", false);
        if (IsConnected)
        {
            _proactiveRotating = true;
            await DisconnectInternalAsync(false).ConfigureAwait(false);
            _proactiveRotating = false;
            await ConnectAsync(CancellationToken.None, isReconnect: false).ConfigureAwait(false);
        }
        return next;
    }

    private async Task DisconnectInternalAsync(bool userInitiated)
    {
        if (userInitiated) _userDisconnected = true;
        try { _goAwayCts?.Cancel(); } catch { }
        try { _loopCts?.Cancel(); } catch { }
        Mic.Stop();
        Speaker.Flush();
        if (_live != null) { var l = _live; _live = null; await l.DisposeAsync(); }
        if (_oaiLive != null) { var o = _oaiLive; _oaiLive = null; await o.DisposeAsync(); }
        if (_stt != null) { var s = _stt; _stt = null; await s.DisposeAsync(); }
        if (userInitiated)
        {
            AgentLog.Write("WS", "Disconnected by user");
            StatusChanged?.Invoke("", "آماده اتصال");
        }
    }

    public void ApplyExplainMode(bool explain)
    {
        Settings.ExplainMode = explain;
        ConfigStore.SaveSettings(Settings);
        if (_live?.IsOpen == true)
        {
            var note = explain
                ? "[MODE UPDATE] ExplainMode=ON. Give a very short spoken confirmation after executing actions."
                : "[MODE UPDATE] ExplainMode=OFF (ACTION-ONLY). Call tools immediately with ZERO spoken narration for normal actions.";
            _ = _live.SendContextNoteAsync(note);
            StatusChanged?.Invoke("connected", explain ? "متصل · با توضیح" : "متصل · فقط اجرا (آنی)");
        }
    }

    private void OnInterimTranscript(string cumulative)
    {
        if (Stop.IsStopped) return;
        try
        {
            if (Settings.LiveDictation)
            {
                // SAFETY: Never spray raw dictated words into OpenGL/3D/canvas apps (like Blender) where single letters trigger destructive hotkeys!
                var aw = Desktop.ActiveWindow();
                if (Desktop.IsCanvasApp(aw))
                {
                    if ((DateTime.UtcNow - _lastDictationGuardLog).TotalSeconds > 30)
                    {
                        _lastDictationGuardLog = DateTime.UtcNow;
                        AgentLog.Write("DICTATE", $"Paused on canvas app: {aw?.Process}");
                        Transcript?.Invoke("sys", $"🛡️ املای آنی روی «{aw?.Process}» موقتاً متوقف است.", false);
                    }
                    return;
                }
                _router.ApplyDictation(cumulative, Stop);
                return;
            }
            if (!Settings.InstantMode) return;
            var hits = _router.ScanInterim(cumulative, Store, out var tail);
            foreach (var h in hits)
            {
                var sw = System.Diagnostics.Stopwatch.StartNew();
                if (h.Action == "workflow")
                {
                    var wf = Store.FindWorkflow(h.Arg);
                    if (wf != null) _ = RunWorkflowAsync(wf);
                    AgentLog.Write("INSTANT", $"workflow {h.Summary}");
                    Transcript?.Invoke("instant", $"⚡ وسطِ جمله: زنجیره «{h.Summary}»", false);
                    _ = _live?.SendContextNoteAsync($"[instant already executed workflow: {h.Summary}]");
                }
                else
                {
                    var (ok, rep) = InstantRouter.ExecuteMatch(h, Stop);
                    AgentLog.Write("INSTANT", $"{h.Action} {h.Arg} ok={ok} ({sw.ElapsedMilliseconds}ms)");
                    LatencyNote?.Invoke($"⚡{sw.ElapsedMilliseconds}ms");
                    Store.RecordAction("instant:" + h.Action);
                    Transcript?.Invoke("instant", $"⚡ {rep} ({sw.ElapsedMilliseconds}ms)", false);
                    _ = _live?.SendContextNoteAsync($"[instant already executed: {h.Action} {h.Arg}]");
                    if (ok && !Settings.ExplainMode) PlayTick();
                }
            }
            if (!string.IsNullOrEmpty(tail)) _router.ApplyDictation(tail, Stop);
        }
        catch (Exception ex) { AgentLog.Write("ERR", "Instant err: " + ex.Message); Transcript?.Invoke("sys", "Instant err: " + ex.Message, false); }
    }

    private void OnFinalTranscript(string finalText)
    {
        if (Settings.LiveDictation && !string.IsNullOrEmpty(finalText) && !Desktop.IsCanvasApp(Desktop.ActiveWindow()))
        {
            try { _router.ApplyDictation(finalText + " ", Stop); } catch { }
        }
        _router.ResetTurn();
    }

    /// <summary>Tiny non-intrusive 12ms audio tick confirming silent execution.</summary>
    private static void PlayTick()
    {
        try { Task.Run(() => Console.Beep(1180, 28)); } catch { }
    }

    public async Task SendTextAsync(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return;
        Store.ExtractPreferences(text);
        Transcript?.Invoke("user", text, false);
        if (_activeVoiceBackend == "openai" && _oaiLive?.IsOpen == true) { await _oaiLive.SendTextAsync(text); return; }
        if (_live?.IsOpen == true) { await _live.SendTextAsync(text); return; }
        // Offline fallback when disconnected
        var r = InstantRouter.ExecuteOffline(text, Store, Stop);
        if (r.WorkflowId != null)
        {
            var wf = Store.FindWorkflow(r.WorkflowId);
            if (wf != null) { await RunWorkflowAsync(wf); return; }
        }
        Transcript?.Invoke("model", r.Reply, false);
    }

    private async Task ScreenLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                bool modelQuiet = !Speaker.IsPlaying && (DateTime.UtcNow - _lastModelSpeechUtc).TotalMilliseconds > 2500;
                if (Settings.ShareScreen && _live?.IsOpen == true && !Stop.IsStopped && modelQuiet)
                {
                    // Diff-gated sending stops proactive_audio from hallucinating 5-second parrot loops on unchanged screens!
                    var sig = Desktop.CaptureGraySignature();
                    double diff = Desktop.DiffPercent(_lastFrameSig, sig);
                    double sinceSec = (DateTime.UtcNow - _lastFrameSentUtc).TotalSeconds;
                    double connMs = _live.ConnectLatency.TotalMilliseconds;
                    bool highPing = connMs > 1200;
                    int jpegW = highPing ? 720 : 960;
                    int jpegQ = highPing ? 38 : 52;
                    double minDiff = highPing ? 6.0 : 3.0;
                    if (_lastFrameSig == null || diff >= minDiff || sinceSec >= (highPing ? 18.0 : 12.0))
                    {
                        var shot = Desktop.CaptureJpeg(jpegW, jpegQ);
                        _lastFrameSig = sig;
                        _lastFrameSentUtc = DateTime.UtcNow;
                        ScreenPreview?.Invoke(shot.Jpeg);
                        await _live.SendVideoFrameAsync(shot.Jpeg).ConfigureAwait(false);
                    }
                }
            }
            catch { }
            double baseDelay = 1000.0 / Math.Clamp(Settings.ScreenFps, 0.25, 1.5);
            if (_live != null && _live.ConnectLatency.TotalMilliseconds > 1200) baseDelay = Math.Max(baseDelay, 3200.0);
            int delay = (int)baseDelay;
            try { await Task.Delay(delay, ct).ConfigureAwait(false); } catch { break; }
        }
    }

    private async Task<bool> AskConfirmAsync(string title, string detail)
    {
        if (Stop.IsStopped) return false;
        var req = new ConfirmRequest(Guid.NewGuid().ToString("N")[..8], title, detail, new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously));
        if (ConfirmNeeded == null) return false;
        ConfirmNeeded.Invoke(req);
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(60));
        using var reg = cts.Token.Register(() => req.Tcs.TrySetResult(false));
        return await req.Tcs.Task.ConfigureAwait(false);
    }

    private async Task HandleToolAsync(LiveToolCall call)
    {
        // Serialize ALL tool calls strictly in order! Prevents concurrent esc/f4/click collisions.
        await _toolLock.WaitAsync().ConfigureAwait(false);
        try
        {
            _hadNewUserOrToolSinceLastReply = true;
            _suppressCurrentTurnAudio = false;
            var sw = System.Diagnostics.Stopwatch.StartNew();
            var argsJson = call.Args.ToJsonString();
            var task = Store.AddTask(call.Name, "tool", argsJson);
            StatusChanged?.Invoke("acting", $"اجرا: {call.Name}");
            var cached = _idempotency.CheckCallId(call.Id);
            if (cached != null)
            {
                AgentLog.Write("DEDUP", $"Cached replay callId={call.Id} ({call.Name})");
                if (_live?.IsOpen == true) await _live.SendToolResponseAsync(call.Id, call.Name, cached, null).ConfigureAwait(false);
                return;
            }
            if (_idempotency.IsDuplicateSemantic(call.Name, call.Args))
            {
                AgentLog.Write("DEDUP", $"Suppressed jitter duplicate tool={call.Name}");
                var dupRes = new JsonObject { ["ok"] = true, ["deduped"] = true, ["note"] = "Duplicate action within jitter window skipped." };
                if (_live?.IsOpen == true) await _live.SendToolResponseAsync(call.Id, call.Name, dupRes, null).ConfigureAwait(false);
                return;
            }
            JsonObject res;
            try
            {
                res = await ExecuteToolAsync(call.Name, call.Args).ConfigureAwait(false);
            }
            catch (EmergencyStopException ex) { res = new JsonObject { ["ok"] = false, ["stopped"] = true, ["error"] = ex.Message }; }
            catch (OperationCanceledException) { res = new JsonObject { ["ok"] = false, ["cancelled"] = true, ["error"] = "Cancelled by new user command or stop." }; }
            catch (Exception ex) { res = new JsonObject { ["ok"] = false, ["error"] = ex.Message }; }
            _idempotency.Record(call.Id, res);

            bool ok = res["ok"]?.GetValue<bool>() ?? true;
            if (ok) _consecutiveToolFails = 0;
            else
            {
                _consecutiveToolFails++;
                if (_consecutiveToolFails >= 3 && !res.ContainsKey("anti_loop"))
                    res["anti_loop"] = "STOP repeating failing actions. Call inspect_screen, use execute_goal/blender_exec/run_shell, or ask the user briefly.";
            }

            int ms = (int)sw.ElapsedMilliseconds;
            var resJson = res.ToJsonString();
            Store.RecordAction(call.Name);
            Store.UpdateTask(task, ok ? "completed" : (res["stopped"]?.GetValue<bool>() == true ? "stopped" : "failed"), 100, resJson, ms);
            AgentLog.Write("TOOL", $"{call.Name} ok={ok} ({ms}ms) args={argsJson} -> {resJson}");
            LatencyNote?.Invoke($"{ms}ms");
            if (ok && !Settings.ExplainMode) PlayTick();
            if (IsConnected) StatusChanged?.Invoke("connected", Settings.ExplainMode ? "متصل · با توضیح" : "متصل · فقط اجرا (آنی)");

            string? sched = (!Settings.ExplainMode && Settings.ThinkingLevel == "minimal") ? "SILENT" : null;
            if (_live?.IsOpen == true) await _live.SendToolResponseAsync(call.Id, call.Name, res, sched).ConfigureAwait(false);
        }
        finally { _toolLock.Release(); }
    }

    public Task<JsonObject> ExecuteToolDirectAsync(string name, JsonObject args, CancellationToken ct = default)
        => ExecuteToolAsync(name, args, ct);

    public static string Str(JsonObject a, string k, string d = "")
    {
        var n = a[k];
        if (n == null) return d;
        if (n is JsonValue v)
        {
            if (v.TryGetValue<string>(out var s)) return s ?? d;
            return v.ToString();
        }
        return n.ToJsonString();
    }

    public static double Dbl(JsonObject a, string k, double d = 0)
    {
        var n = a[k];
        if (n == null) return d;
        if (n is JsonValue v)
        {
            if (v.TryGetValue<double>(out var dv)) return dv;
            if (v.TryGetValue<int>(out var iv)) return iv;
            if (v.TryGetValue<string>(out var s) && double.TryParse(s, System.Globalization.NumberStyles.Any, System.Globalization.CultureInfo.InvariantCulture, out var parsed)) return parsed;
        }
        return d;
    }

    public static int Int(JsonObject a, string k, int d = 0) => (int)Math.Round(Dbl(a, k, d));

    public static bool Bool(JsonObject a, string k, bool d = false)
    {
        var n = a[k];
        if (n == null) return d;
        if (n is JsonValue v)
        {
            if (v.TryGetValue<bool>(out var bv)) return bv;
            if (v.TryGetValue<string>(out var s) && bool.TryParse(s, out var pb)) return pb;
        }
        return d;
    }

    public async Task<JsonObject> ExecuteToolAsync(string name, JsonObject args, CancellationToken ct = default)
    {
        Stop.Check(false);
        switch (name)
        {
            case "execute_goal":
            {
                string goal = Str(args, "goal");
                int maxSteps = Int(args, "max_steps", 10);
                if (string.IsNullOrWhiteSpace(goal)) return new JsonObject { ["ok"] = false, ["error"] = "goal is empty." };
                _goalCts?.Cancel();
                _goalCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                return await _autonomy.RunGoalAsync(goal, maxSteps, _goalCts.Token, msg => Transcript?.Invoke("instant", msg, false)).ConfigureAwait(false);
            }
            case "blender_exec":
            {
                string code = Str(args, "bpy_code");
                string? outBlend = args.ContainsKey("output_blend_path") ? Str(args, "output_blend_path") : null;
                bool launchGui = Bool(args, "launch_gui", true);
                bool bg = Bool(args, "background", false);
                bool newInst = Bool(args, "new_instance", false);
                var br = await Task.Run(() => AgentTools.RunBlenderScript(code, outBlend, launchGui, bg, newInst, 90), ct).ConfigureAwait(false);
                var objArr = new JsonArray(br.Objects.Select(o => (JsonNode)o).ToArray());
                return new JsonObject
                {
                    ["ok"] = br.Ok, ["via"] = br.Via, ["info"] = br.Info, ["blend_path"] = br.BlendPath,
                    ["already_running_no_bridge"] = br.AlreadyRunningNoBridge,
                    ["objects"] = objArr,
                    ["error"] = br.Error.Length > 1200 ? br.Error[^1200..] : br.Error,
                    ["stdout"] = br.Stdout.Length > 1200 ? br.Stdout[^1200..] : br.Stdout,
                    ["stderr"] = br.Stderr.Length > 1200 ? br.Stderr[^1200..] : br.Stderr,
                };
            }
            case "run_python":
            {
                var pr = await Task.Run(() => AgentTools.RunPython(Str(args, "code"), 30), ct).ConfigureAwait(false);
                return new JsonObject { ["ok"] = pr.Ok, ["exit_code"] = pr.ExitCode, ["stdout"] = pr.Stdout, ["stderr"] = pr.Stderr };
            }
            case "web_search":
            {
                var (ok, rows, err) = await AgentTools.WebSearchAsync(Str(args, "query"), Int(args, "max_results", 6)).ConfigureAwait(false);
                var arr = new JsonArray();
                foreach (var r in rows) arr.Add(new JsonObject { ["title"] = r.Title, ["url"] = r.Url, ["snippet"] = r.Snippet });
                return new JsonObject { ["ok"] = ok, ["results"] = arr, ["error"] = err };
            }
            case "http_fetch":
            {
                var (ok, text, status) = await AgentTools.HttpFetchAsync(Str(args, "url"), Int(args, "max_chars", 5000)).ConfigureAwait(false);
                return new JsonObject { ["ok"] = ok, ["status"] = status, ["text"] = text };
            }
            case "http_download":
            {
                var (ok, path, bytes, err) = await AgentTools.DownloadFileAsync(Str(args, "url"), Str(args, "dest_path")).ConfigureAwait(false);
                return new JsonObject { ["ok"] = ok, ["path"] = path, ["bytes"] = bytes, ["error"] = err };
            }
            case "read_file":
                return new JsonObject { ["ok"] = true, ["content"] = AgentTools.ReadTextFile(Str(args, "path")) };
            case "write_file":
            {
                var (ok, path, bytes) = AgentTools.WriteTextFile(Str(args, "path"), Str(args, "content"), Bool(args, "append"));
                return new JsonObject { ["ok"] = ok, ["path"] = path, ["bytes"] = bytes };
            }
            case "list_dir":
            {
                var items = AgentTools.ListDirectory(Str(args, "path"));
                var arr = new JsonArray(items.Select(i => (JsonNode)i).ToArray());
                return new JsonObject { ["ok"] = true, ["items"] = arr };
            }
            case "locate_and_click":
            {
                string target = Str(args, "target_description"), btn = Str(args, "button", "left"), action = Str(args, "action", "click").ToLowerInvariant();
                int clicks = Int(args, "clicks", 1);
                if (string.IsNullOrWhiteSpace(target)) return new JsonObject { ["ok"] = false, ["error"] = "target_description is empty." };

                string normTarget = target.Trim().ToLowerInvariant();
                if (_locateFailCounts.GetValueOrDefault(normTarget) >= 2)
                    return new JsonObject
                    {
                        ["ok"] = false,
                        ["error"] = $"[ANTI-LOOP] '{target}' already failed twice. Do NOT retry locate_and_click on it.",
                        ["anti_loop"] = "Call inspect_screen to see what is actually open, or use keyboard shortcut / F3 search in Blender / run_shell instead.",
                    };

                // FAST PATH: Win32 UI Automation (~50ms, skips Blender/OpenGL automatically)
                if (action != "hover")
                {
                    var uia = Desktop.ClickByLabel(target, btn, clicks, 650, Stop);
                    if (uia != null)
                    {
                        _locateFailCounts.Remove(normTarget);
                        return new JsonObject { ["ok"] = true, ["via"] = "uia", ["label"] = uia.Name, ["x"] = uia.CenterX, ["y"] = uia.CenterY, ["invoked"] = uia.Invoked };
                    }
                }
                // FALLBACK: Vision grounding with active window context
                var aw = Desktop.ActiveWindow();
                var awLabel = aw != null ? $"{aw.Process}: {aw.Title}" : "";
                var shot = Desktop.CaptureJpeg(1280, 72);
                Vision.Located loc;
                try
                {
                    loc = await Vision.LocateAsync(shot.Base64, target, awLabel, ct).ConfigureAwait(false);
                }
                catch (Exception ex) when (ex is TimeoutException or System.Net.Http.HttpRequestException)
                {
                    int vfails = _locateFailCounts.GetValueOrDefault(normTarget) + 1;
                    _locateFailCounts[normTarget] = vfails;
                    var verr = new JsonObject { ["ok"] = false, ["error"] = $"Vision unavailable: {ex.Message}", ["active_window"] = awLabel };
                    if (vfails >= 2)
                        verr["anti_loop"] = "Vision failed 2x. STOP retrying locate_and_click! Use blender_exec / run_shell / keyboard shortcuts instead.";
                    return verr;
                }
                if (!loc.Found || loc.Confidence < 0.3)
                {
                    int fails = _locateFailCounts.GetValueOrDefault(normTarget) + 1;
                    _locateFailCounts[normTarget] = fails;
                    var errObj = new JsonObject
                    {
                        ["ok"] = false,
                        ["error"] = $"Not found: {target}",
                        ["conf"] = loc.Confidence,
                        ["reason"] = loc.Reason,
                        ["model"] = loc.Model,
                        ["active_window"] = awLabel,
                    };
                    if (fails >= 2)
                        errObj["anti_loop"] = "Failed 2x. STOP retrying locate_and_click! Use inspect_screen or keyboard/F3 search (in Blender press F3 and type the operator name + Enter).";
                    return errObj;
                }
                _locateFailCounts.Remove(normTarget);
                var (px, py) = Desktop.ResolveCoords(loc.X, loc.Y, true);
                var sigBefore = Desktop.CaptureGraySignature();
                if (action == "hover" || loc.Kind == "submenu")
                    Desktop.Hover(px, py, false, 0, Stop);
                else
                    Desktop.Click(px, py, btn, clicks, false, Stop);
                await Task.Delay(110, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                var after = Desktop.CaptureJpeg(960, 58, (px, py));
                ScreenPreview?.Invoke(after.Jpeg);
                if (_live?.IsOpen == true) _ = _live.SendVideoFrameAsync(after.Jpeg);
                return new JsonObject { ["ok"] = true, ["via"] = loc.Model, ["action"] = action == "hover" ? "hover" : "click", ["label"] = loc.Label, ["kind"] = loc.Kind, ["x"] = px, ["y"] = py, ["conf"] = loc.Confidence, ["screen_changed"] = diff >= 0.4, ["diff_pct"] = diff };
            }
            case "mouse_hover":
                Desktop.Hover(Dbl(args, "x"), Dbl(args, "y"), true, Int(args, "duration_ms", 0), Stop);
                return new JsonObject { ["ok"] = true };
            case "wait_ms":
                await Task.Delay(Math.Clamp(Int(args, "ms", 200), 20, 5000), ct).ConfigureAwait(false);
                return new JsonObject { ["ok"] = true };
            case "inspect_screen":
            {
                var shot = Desktop.CaptureJpeg(1280, 70);
                var r = await Vision.InspectAsync(shot.Base64, Str(args, "question", "What is on screen?")).ConfigureAwait(false);
                ScreenPreview?.Invoke(shot.Jpeg);
                return new JsonObject { ["ok"] = true, ["analysis"] = r.Text, ["model"] = r.Model, ["ms"] = r.ElapsedMs };
            }
            case "mouse_click":
            {
                var sigBefore = Desktop.CaptureGraySignature();
                Desktop.Click(args.ContainsKey("x") ? Dbl(args, "x") : null, args.ContainsKey("y") ? Dbl(args, "y") : null, Str(args, "button", "left"), Int(args, "clicks", 1), true, Stop);
                await Task.Delay(110, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                return new JsonObject { ["ok"] = true, ["screen_changed"] = diff >= 0.4, ["diff_pct"] = diff };
            }
            case "mouse_move":
                Desktop.MoveMouse(Dbl(args, "x"), Dbl(args, "y"), true, 90, Stop);
                return new JsonObject { ["ok"] = true };
            case "mouse_drag":
                Desktop.Drag(Dbl(args, "x1"), Dbl(args, "y1"), Dbl(args, "x2"), Dbl(args, "y2"), Str(args, "button", "left"), Int(args, "duration_ms", 260), true, Stop, Int(args, "hold_before_ms", 40), Int(args, "hold_after_ms", 30));
                return new JsonObject { ["ok"] = true };
            case "mouse_hold":
            {
                var sigBefore = Desktop.CaptureGraySignature();
                int dur = Math.Clamp(Int(args, "duration_ms", 2500), 100, 30000);
                double? hx = args.ContainsKey("x") ? Dbl(args, "x") : null;
                double? hy = args.ContainsKey("y") ? Dbl(args, "y") : null;
                Desktop.EnsureExternalForeground();
                Desktop.MouseHold(hx, hy, Str(args, "button", "left"), dur, true, Dbl(args, "drag_offset_x", 0), Dbl(args, "drag_offset_y", 0), Bool(args, "release", true), Stop);
                await Task.Delay(120, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                return new JsonObject { ["ok"] = true, ["held_ms"] = dur, ["screen_changed"] = diff >= 0.4, ["diff_pct"] = diff };
            }
            case "locate_and_hold":
            {
                string target = Str(args, "target_description"), btn = Str(args, "button", "left");
                int dur = Math.Clamp(Int(args, "duration_ms", 3000), 100, 30000);
                double dx = Dbl(args, "drag_offset_x", 0), dy = Dbl(args, "drag_offset_y", 0);
                bool release = Bool(args, "release", true);
                if (string.IsNullOrWhiteSpace(target)) return new JsonObject { ["ok"] = false, ["error"] = "target_description is empty." };
                Desktop.EnsureExternalForeground();
                var aw = Desktop.ActiveWindow();
                var awLabel = aw != null ? $"{aw.Process}: {aw.Title}" : "";
                var shot = Desktop.CaptureJpeg(1280, 72);
                var loc = await Vision.LocateAsync(shot.Base64, target, awLabel, ct).ConfigureAwait(false);
                if (!loc.Found || loc.Confidence < 0.3)
                    return new JsonObject { ["ok"] = false, ["error"] = $"Not found: {target}", ["active_window"] = awLabel, ["reason"] = loc.Reason };
                var (px, py) = Desktop.ResolveCoords(loc.X, loc.Y, true);
                var sigBefore = Desktop.CaptureGraySignature();
                Desktop.MouseHold(px, py, btn, dur, false, dx, dy, release, Stop);
                await Task.Delay(140, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                var after = Desktop.CaptureJpeg(960, 58, (px, py));
                ScreenPreview?.Invoke(after.Jpeg);
                if (_live?.IsOpen == true) _ = _live.SendVideoFrameAsync(after.Jpeg);
                return new JsonObject { ["ok"] = true, ["label"] = loc.Label, ["x"] = px, ["y"] = py, ["held_ms"] = dur, ["drag_offset_y"] = dy, ["released"] = release, ["screen_changed"] = diff >= 0.4, ["diff_pct"] = diff };
            }
            case "key_hold":
            {
                string key = Str(args, "key");
                int dur = Math.Clamp(Int(args, "duration_ms", 1500), 80, 30000);
                Desktop.EnsureExternalForeground();
                Desktop.KeyHold(key, dur, Stop);
                return new JsonObject { ["ok"] = true, ["key"] = key, ["held_ms"] = dur };
            }
            case "uia_inspect":
            {
                var aw = Desktop.ActiveWindow();
                var controls = await Task.Run(() => Desktop.InspectUiaControls(Math.Clamp(Int(args, "max_items", 65), 10, 120)), ct).ConfigureAwait(false);
                var arr = new JsonArray();
                foreach (var c in controls)
                    arr.Add(new JsonObject { ["name"] = c.Name, ["type"] = c.Type, ["nx"] = c.NormX, ["ny"] = c.NormY, ["inv"] = c.Invokable });
                return new JsonObject { ["ok"] = true, ["active_window"] = aw != null ? $"{aw.Process}: {aw.Title}" : "", ["count"] = controls.Count, ["controls"] = arr };
            }
            case "uia_click":
            {
                string label = Str(args, "name");
                string btn = Str(args, "button", "left");
                int clicks = Int(args, "clicks", 1);
                int holdMs = Int(args, "hold_ms", 0);
                var hit = Desktop.ClickByLabel(label, btn, clicks, 900, Stop, holdMs);
                return hit != null
                    ? new JsonObject { ["ok"] = true, ["via"] = "uia", ["label"] = hit.Name, ["type"] = hit.Type, ["x"] = hit.CenterX, ["y"] = hit.CenterY, ["held_ms"] = holdMs }
                    : new JsonObject { ["ok"] = false, ["error"] = $"UIA control not found: {label}" };
            }
            case "inspect_camera":
            {
                var cam = await Task.Run(ScreenRecorder.CaptureWebcamFrame, ct).ConfigureAwait(false);
                if (!cam.Ok) return new JsonObject { ["ok"] = false, ["error"] = cam.Error };
                var b64 = Convert.ToBase64String(cam.Jpeg);
                var q = Str(args, "question", "Describe clearly what you see in front of the camera.");
                var vr = await Vision.InspectAsync(b64, q).ConfigureAwait(false);
                ScreenPreview?.Invoke(cam.Jpeg);
                if (_live?.IsOpen == true) _ = _live.SendVideoFrameAsync(cam.Jpeg);
                return new JsonObject { ["ok"] = true, ["device"] = cam.Device, ["analysis"] = vr.Text, ["model"] = vr.Model, ["ms"] = vr.ElapsedMs };
            }
            case "generate_image":
            {
                var gr = await MediaAiService.GenerateImageAsync(Str(args, "prompt"), Str(args, "provider", Settings.AiProvider), Str(args, "dest_path", ""), ct).ConfigureAwait(false);
                if (gr.Ok && gr.SavedPath != null) Transcript?.Invoke("sys", $"🎨 {gr.Text} ({gr.Provider})", false);
                return new JsonObject { ["ok"] = gr.Ok, ["provider"] = gr.Provider, ["path"] = gr.SavedPath, ["info"] = gr.Text, ["error"] = gr.Error };
            }
            case "generate_video":
            {
                var vr = await MediaAiService.GenerateVideoAsync(Str(args, "prompt"), ct).ConfigureAwait(false);
                return new JsonObject { ["ok"] = vr.Ok, ["provider"] = vr.Provider, ["info"] = vr.Text, ["error"] = vr.Error };
            }
            case "analyze_media":
            {
                var mr = await MediaAiService.AnalyzeMediaAsync(Str(args, "prompt", "Analyze this file in Persian."), Str(args, "file_path"), Str(args, "provider", Settings.AiProvider), Settings, null, null, ct).ConfigureAwait(false);
                return new JsonObject { ["ok"] = mr.Ok, ["provider"] = mr.Provider, ["analysis"] = mr.Text, ["error"] = mr.Error };
            }
            case "ask_chatgpt":
            {
                var cr = await MediaAiService.AskOpenAiAsync(Str(args, "prompt"), null, null, null, Str(args, "model", "gpt-4o-mini"), ct).ConfigureAwait(false);
                return new JsonObject { ["ok"] = cr.Ok, ["provider"] = cr.Provider, ["reply"] = cr.Text, ["error"] = cr.Error };
            }
            case "mouse_scroll":
                Desktop.Scroll(Int(args, "delta_y", -3), Int(args, "delta_x", 0), args.ContainsKey("x") ? Dbl(args, "x") : null, args.ContainsKey("y") ? Dbl(args, "y") : null, true, Stop);
                return new JsonObject { ["ok"] = true };
            case "type_text":
            {
                string txt = Str(args, "text");
                bool enter = Bool(args, "press_enter"), clip = Bool(args, "use_clipboard", txt.Any(c => c > 127));
                var sigBefore = Desktop.CaptureGraySignature();
                Desktop.EnsureExternalForeground();
                Desktop.TypeText(txt, enter, clip, Stop);
                await Task.Delay(100, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                return new JsonObject { ["ok"] = true, ["chars"] = txt.Length, ["screen_changed"] = diff >= 0.3, ["diff_pct"] = diff };
            }
            case "press_hotkey":
            {
                string keys = Str(args, "keys");
                string norm = string.Join("+", keys.ToLowerInvariant().Replace("-", "+").Split('+', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).OrderBy(x => x));
                if (Settings.SafeMode && RiskyHotkeys.Contains(norm))
                    if (!await AskConfirmAsync("کلید ترکیبی حساس", keys).ConfigureAwait(false))
                        return new JsonObject { ["ok"] = false, ["denied"] = true };
                var sigBefore = Desktop.CaptureGraySignature();
                Desktop.EnsureExternalForeground();
                Desktop.Hotkey(keys, Stop);
                await Task.Delay(120, ct).ConfigureAwait(false);
                double diff = Desktop.DiffPercent(sigBefore, Desktop.CaptureGraySignature());
                return new JsonObject { ["ok"] = true, ["keys"] = keys, ["screen_changed"] = diff >= 0.4, ["diff_pct"] = diff };
            }
            case "open_app":
            {
                string tgt = Str(args, "target");
                bool wantsNew = Bool(args, "new_instance", false);
                bool confirmedSecond = Bool(args, "confirm_second_window", false);
                if (wantsNew && tgt.Contains("blender", StringComparison.OrdinalIgnoreCase) && Desktop.RunningCount("blender") > 0 && !confirmedSecond)
                    wantsNew = false; // Prevent LLM from spawning duplicate Blender windows autonomously
                var r = Desktop.OpenApp(tgt, wantsNew);
                return new JsonObject { ["ok"] = r.Ok, ["info"] = r.Info };
            }
            case "screen_record":
            {
                string act = Str(args, "action", "status").ToLowerInvariant();
                if (act == "start")
                {
                    var rr = Recorder.Start(Int(args, "fps", 15));
                    return new JsonObject { ["ok"] = rr.Ok, ["mode"] = rr.Mode, ["path"] = rr.OutputPath, ["error"] = rr.Error };
                }
                if (act == "stop")
                {
                    var sr = Recorder.Stop();
                    return new JsonObject { ["ok"] = sr.Ok, ["path"] = sr.OutputPath, ["summary"] = sr.Summary };
                }
                return new JsonObject { ["ok"] = true, ["recording"] = Recorder.IsRecording, ["path"] = Recorder.ActivePath, ["elapsed_sec"] = (int)Recorder.Elapsed.TotalSeconds };
            }
            case "save_screenshot":
            {
                var path = ScreenRecorder.SaveScreenshot();
                return new JsonObject { ["ok"] = true, ["path"] = path };
            }
            case "clipboard_history":
            {
                var cur = "";
                try { cur = Desktop.ReadClipboard(); } catch { }
                if (!string.IsNullOrWhiteSpace(cur) && (_clipHistory.Count == 0 || _clipHistory[0] != cur))
                {
                    _clipHistory.Insert(0, cur.Length > 500 ? cur[..500] : cur);
                    if (_clipHistory.Count > 20) _clipHistory.RemoveAt(_clipHistory.Count - 1);
                }
                return new JsonObject { ["ok"] = true, ["items"] = new JsonArray(_clipHistory.Select(x => (JsonNode)x).ToArray()) };
            }
            case "system_telemetry":
            {
                var sr = await Task.Run(AgentTools.SystemTelemetry, ct).ConfigureAwait(false);
                var aw = Desktop.ActiveWindow();
                return new JsonObject { ["ok"] = sr.Ok, ["telemetry"] = sr.Stdout.Trim(), ["active_window"] = aw != null ? $"{aw.Process}: {aw.Title}" : "", ["blender_running"] = Desktop.RunningCount("blender") };
            }
            case "probe_system_hardware":
                return SystemProfile.BuildJson(_live?.ConnectLatency.TotalMilliseconds ?? 0);
            case "blender_scene_info":
            {
                string op = Str(args, "op", "list_objects_detail");
                var resp = await AgentTools.BlenderBridgeOpAsync(op, null, 15000).ConfigureAwait(false);
                return resp ?? new JsonObject { ["ok"] = false, ["error"] = "Blender Live Bridge (127.0.0.1:9879) not listening." };
            }
            case "open_url":
                return new JsonObject { ["ok"] = true, ["url"] = Desktop.OpenUrl(Str(args, "url")) };
            case "list_windows":
            {
                var arr = new JsonArray();
                foreach (var w in Desktop.ListWindows(30)) arr.Add(new JsonObject { ["title"] = w.Title, ["process"] = w.Process });
                return new JsonObject { ["ok"] = true, ["windows"] = arr };
            }
            case "focus_window":
                return JsonNode.Parse(JsonSerializer.Serialize(Desktop.FocusWindow(Str(args, "title_query"))))!.AsObject();
            case "read_clipboard":
                return new JsonObject { ["ok"] = true, ["text"] = Desktop.ReadClipboard() };
            case "write_clipboard":
                Desktop.WriteClipboard(Str(args, "text"));
                return new JsonObject { ["ok"] = true };
            case "run_shell":
            {
                string cmd = Str(args, "command");
                if (Settings.SafeMode && !await AskConfirmAsync(Desktop.IsAdmin() ? "PowerShell (Admin)" : "PowerShell", cmd).ConfigureAwait(false))
                    return new JsonObject { ["ok"] = false, ["denied"] = true, ["error"] = "User did not approve PowerShell command (Safe Mode ON or 60s timeout)." };
                var sr = await Task.Run(() => Desktop.RunPowerShell(cmd, 30)).ConfigureAwait(false);
                return new JsonObject { ["ok"] = sr.Ok, ["elevated"] = Desktop.IsAdmin(), ["exit_code"] = sr.ExitCode, ["stdout"] = sr.Stdout, ["stderr"] = sr.Stderr };
            }
            case "run_cmd":
            {
                string cmd = Str(args, "command");
                if (Settings.SafeMode && !await AskConfirmAsync(Desktop.IsAdmin() ? "CMD (Admin)" : "CMD", cmd).ConfigureAwait(false))
                    return new JsonObject { ["ok"] = false, ["denied"] = true, ["error"] = "User did not approve CMD command (Safe Mode ON or 60s timeout)." };
                var sr = await Task.Run(() => Desktop.RunCmd(cmd, 30)).ConfigureAwait(false);
                return new JsonObject { ["ok"] = sr.Ok, ["elevated"] = Desktop.IsAdmin(), ["exit_code"] = sr.ExitCode, ["stdout"] = sr.Stdout, ["stderr"] = sr.Stderr };
            }
            case "remember_fact":
                Store.UpsertMemory(Str(args, "key", "note"), Str(args, "value"), Str(args, "category", "preference"));
                return new JsonObject { ["ok"] = true };
            case "recall_memory":
            {
                var arr = new JsonArray();
                foreach (var m in Store.ListMemories(Str(args, "query")).Take(12)) arr.Add(new JsonObject { ["key"] = m.Key, ["value"] = m.Value, ["category"] = m.Category });
                return new JsonObject { ["ok"] = true, ["memories"] = arr };
            }
            case "list_workflows":
            {
                var arr = new JsonArray();
                foreach (var wf in Store.ListWorkflows()) arr.Add(new JsonObject { ["id"] = wf.Id, ["name"] = wf.Name, ["steps"] = wf.Steps.Count });
                return new JsonObject { ["ok"] = true, ["workflows"] = arr };
            }
            case "run_workflow":
            {
                var wf = Store.FindWorkflow(Str(args, "name_or_id"));
                if (wf == null) return new JsonObject { ["ok"] = false, ["error"] = "Workflow not found." };
                bool ok = await RunWorkflowAsync(wf).ConfigureAwait(false);
                return new JsonObject { ["ok"] = ok, ["workflow"] = wf.Name };
            }
            case "set_dictation_mode":
                Settings.LiveDictation = Bool(args, "enabled");
                ConfigStore.SaveSettings(Settings);
                _router.ResetTurn();
                SettingsChanged?.Invoke();
                return new JsonObject { ["ok"] = true, ["live_dictation"] = Settings.LiveDictation };
            default:
                return new JsonObject { ["ok"] = false, ["error"] = $"Unknown tool: {name}" };
        }
    }

    public async Task<bool> RunWorkflowAsync(WorkflowDef wf)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        var task = Store.AddTask($"زنجیره: {wf.Name}", "workflow", $"0/{wf.Steps.Count}");
        for (int i = 0; i < wf.Steps.Count; i++)
        {
            if (Stop.IsStopped) { Store.UpdateTask(task, "stopped", (i * 100) / wf.Steps.Count, "متوقف شد"); return false; }
            var st = wf.Steps[i];
            Store.UpdateTask(task, "running", (i * 100) / wf.Steps.Count, $"{i + 1}/{wf.Steps.Count}: {st.Label}");
            if (st.Tool == "wait_ms") { await Task.Delay(300).ConfigureAwait(false); continue; }
            var jo = new JsonObject();
            foreach (var (k, v) in st.Args) jo[k] = JsonNode.Parse(v.GetRawText());
            var res = await ExecuteToolAsync(st.Tool, jo).ConfigureAwait(false);
            if (res["ok"]?.GetValue<bool>() == false)
            {
                Store.UpdateTask(task, "failed", ((i + 1) * 100) / wf.Steps.Count, res["error"]?.ToString() ?? "خطا", (int)sw.ElapsedMilliseconds);
                return false;
            }
        }
        Store.MarkWorkflowRun(wf.Id);
        Store.RecordAction("wf:" + wf.Name);
        Store.UpdateTask(task, "completed", 100, "تکمیل شد", (int)sw.ElapsedMilliseconds);
        return true;
    }

    public static JsonArray BuildTools()
    {
        JsonObject Fn(string name, string desc, JsonObject props, params string[] req)
        {
            var p = new JsonObject { ["type"] = "OBJECT", ["properties"] = props };
            if (req.Length > 0) p["required"] = new JsonArray(req.Select(r => (JsonNode)r).ToArray());
            return new JsonObject { ["name"] = name, ["description"] = desc, ["behavior"] = "NON_BLOCKING", ["parameters"] = p };
        }
        JsonObject S(string d = "") => new() { ["type"] = "STRING", ["description"] = d };
        JsonObject N(string d = "") => new() { ["type"] = "NUMBER", ["description"] = d };
        JsonObject B(string d = "") => new() { ["type"] = "BOOLEAN", ["description"] = d };

        return new JsonArray
        {
            Fn("execute_goal", "Autonomous closed-loop planner (PLAN->ACT->VERIFY->FIX->DONE) for complex multi-step requests.", new() { ["goal"] = S(), ["max_steps"] = N() }, "goal"),
            Fn("blender_exec", "Run bpy code LIVE inside the already-open Blender viewport (port 9879, zero duplicate windows!). Check returned objects/error. Only set background=true for headless renders/exports.", new() { ["bpy_code"] = S(), ["output_blend_path"] = S(), ["launch_gui"] = B(), ["background"] = B(), ["new_instance"] = B() }, "bpy_code"),
            Fn("run_python", "Execute Python code silently and return stdout/stderr/exit_code.", new() { ["code"] = S() }, "code"),
            Fn("web_search", "Search the live web for docs, add-ons, scripts, or assets.", new() { ["query"] = S(), ["max_results"] = N() }, "query"),
            Fn("http_fetch", "Fetch text/JSON from an HTTP(S) URL.", new() { ["url"] = S(), ["max_chars"] = N() }, "url"),
            Fn("http_download", "Download any file/asset/script/installer from HTTP(S) URL to disk.", new() { ["url"] = S(), ["dest_path"] = S() }, "url", "dest_path"),
            Fn("read_file", "Read a local UTF-8 text file.", new() { ["path"] = S() }, "path"),
            Fn("write_file", "Create/overwrite/append a local UTF-8 text file.", new() { ["path"] = S(), ["content"] = S(), ["append"] = B() }, "path", "content"),
            Fn("list_dir", "List files and folders inside a directory.", new() { ["path"] = S() }, "path"),
            Fn("locate_and_click", "Click or hover a UI element by label (UIA first, skipped on OpenGL/Blender, then vision). Set action='hover' for hover submenus.", new() { ["target_description"] = S(), ["button"] = S("left|right|middle"), ["clicks"] = N(), ["action"] = S("click|hover") }, "target_description"),
            Fn("inspect_screen", "Capture and inspect the current Windows screen.", new() { ["question"] = S() }, "question"),
            Fn("mouse_click", "Click at normalized 0..1000 coords.", new() { ["x"] = N(), ["y"] = N(), ["button"] = S(), ["clicks"] = N() }),
            Fn("mouse_hover", "Hover cursor at normalized 0..1000 coords (opens hover submenus).", new() { ["x"] = N(), ["y"] = N(), ["duration_ms"] = N() }, "x", "y"),
            Fn("mouse_move", "Move cursor to normalized 0..1000 coords.", new() { ["x"] = N(), ["y"] = N() }, "x", "y"),
            Fn("mouse_drag", "Drag mouse from (x1,y1) to (x2,y2) with optional hold_before_ms / hold_after_ms.", new() { ["x1"] = N(), ["y1"] = N(), ["x2"] = N(), ["y2"] = N(), ["button"] = S(), ["duration_ms"] = N(), ["hold_before_ms"] = N(), ["hold_after_ms"] = N() }, "x1", "y1", "x2", "y2"),
            Fn("mouse_hold", "Continuously press and HOLD mouse button for duration_ms (100..30000ms), optionally dragging by (drag_offset_x, drag_offset_y) in pixels before releasing. Ideal for voice notes & long-press.", new() { ["x"] = N(), ["y"] = N(), ["button"] = S("left|right|middle"), ["duration_ms"] = N(), ["drag_offset_x"] = N(), ["drag_offset_y"] = N(), ["release"] = B() }),
            Fn("locate_and_hold", "Find a UI element by description via vision and press-and-HOLD it for duration_ms (e.g. Telegram/WhatsApp voice record button; drag_offset_y=-90 locks recording hands-free).", new() { ["target_description"] = S(), ["duration_ms"] = N(), ["button"] = S("left|right"), ["drag_offset_x"] = N(), ["drag_offset_y"] = N(), ["release"] = B() }, "target_description"),
            Fn("key_hold", "Continuously press and HOLD a keyboard key or shortcut for duration_ms (80..30000ms) e.g. push-to-talk, space, arrow keys.", new() { ["key"] = S(), ["duration_ms"] = N() }, "key"),
            Fn("uia_inspect", "Fast (<50ms) Windows UI Automation tree inspection of clickable/editable controls in the active external app with normalized coords.", new() { ["max_items"] = N() }),
            Fn("uia_click", "Exact Windows UI Automation click/right-click/double-click/hold by visible control name without Vision latency.", new() { ["name"] = S(), ["button"] = S("left|right"), ["clicks"] = N(), ["hold_ms"] = N() }, "name"),
            Fn("inspect_camera", "Capture a live webcam frame via ffmpeg DirectShow and answer questions about objects/people/scenes in front of the camera.", new() { ["question"] = S() }),
            Fn("generate_image", "Generate an image with Gemini or OpenAI ChatGPT (gpt-image-1) and save it to Videos/Paries/generated.", new() { ["prompt"] = S(), ["provider"] = S("auto|gemini|openai"), ["dest_path"] = S() }, "prompt"),
            Fn("generate_video", "Request video generation from prompt via Gemini Omni/Veo.", new() { ["prompt"] = S() }, "prompt"),
            Fn("analyze_media", "Analyze a local image, video, audio, PDF, or code/text file with Gemini or ChatGPT.", new() { ["file_path"] = S(), ["prompt"] = S(), ["provider"] = S("auto|gemini|openai") }, "file_path"),
            Fn("ask_chatgpt", "Ask OpenAI ChatGPT (gpt-4o-mini / gpt-4o) directly using the saved OpenAI API key.", new() { ["prompt"] = S(), ["model"] = S() }, "prompt"),
            Fn("mouse_scroll", "Scroll mouse wheel (negative=down).", new() { ["delta_y"] = N(), ["delta_x"] = N(), ["x"] = N(), ["y"] = N() }, "delta_y"),
            Fn("wait_ms", "Wait briefly (20..5000ms) for a popup/menu/app to open.", new() { ["ms"] = N() }, "ms"),
            Fn("type_text", "Type Unicode Persian/English text into focused app.", new() { ["text"] = S(), ["press_enter"] = B(), ["use_clipboard"] = B() }, "text"),
            Fn("press_hotkey", "Press shortcut (e.g. ctrl+c, alt+tab, win+d, enter).", new() { ["keys"] = S() }, "keys"),
            Fn("open_app", "Focus an already-open Windows app window, or launch it once if not running (set new_instance=true + confirm_second_window=true only if explicitly requested).", new() { ["target"] = S(), ["new_instance"] = B(), ["confirm_second_window"] = B() }, "target"),
            Fn("screen_record", "Start, stop, or check live Windows screen recording (H.264 MP4 via ffmpeg or frame sequence).", new() { ["action"] = S("start|stop|status"), ["fps"] = N() }, "action"),
            Fn("save_screenshot", "Save a full-resolution screenshot to Videos/Paries.", new()),
            Fn("clipboard_history", "Return recent clipboard text history (up to 20 items).", new()),
            Fn("system_telemetry", "Return live CPU %, RAM, Disk C: free space, battery/AC, and active window.", new()),
            Fn("probe_system_hardware", "Return deterministic Windows hardware profile: CPU, cores, Admin elevation, VPN/network, ping tier, disk C: free, and active key apps.", new()),
            Fn("blender_scene_info", "Live Blender v2 bridge query: list_objects_detail | undo | redo | screenshot_viewport | ping.", new() { ["op"] = S("list_objects_detail|undo|redo|screenshot_viewport|ping") }),
            Fn("open_url", "Open HTTP(S) URL in default browser.", new() { ["url"] = S() }, "url"),
            Fn("list_windows", "List visible windows.", new()),
            Fn("focus_window", "Focus window by title/process.", new() { ["title_query"] = S() }, "title_query"),
            Fn("read_clipboard", "Read clipboard text.", new()),
            Fn("write_clipboard", "Write clipboard text.", new() { ["text"] = S() }, "text"),
            Fn("run_shell", "Silent PowerShell execution (no popup window).", new() { ["command"] = S() }, "command"),
            Fn("run_cmd", "Silent CMD execution (no popup window).", new() { ["command"] = S() }, "command"),
            Fn("remember_fact", "Save preference/fact to long-term memory.", new() { ["key"] = S(), ["value"] = S(), ["category"] = S() }, "key", "value"),
            Fn("recall_memory", "Search long-term memory.", new() { ["query"] = S() }),
            Fn("list_workflows", "List saved workflow chains.", new()),
            Fn("run_workflow", "Run saved workflow chain by name/trigger/id.", new() { ["name_or_id"] = S() }, "name_or_id"),
            Fn("set_dictation_mode", "Toggle instant word-by-word live dictation into active app.", new() { ["enabled"] = B() }, "enabled"),
        };
    }

    public async ValueTask DisposeAsync()
    {
        Recorder.Dispose();
        await DisconnectAsync().ConfigureAwait(false);
        Mic.Dispose();
        Speaker.Dispose();
    }
}
