using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

public sealed record LiveToolCall(string Id, string Name, JsonObject Args);

public sealed class LiveOptions
{
    public string ApiKey { get; set; } = "";
    public string Model { get; set; } = "gemini-4-live";
    public string? RelayUrl { get; set; }
    public string? RelayToken { get; set; }
    /// <summary>True for gemini-transcribe-live-1 (text-only streaming speech-to-text with interim hypotheses).</summary>
    public bool TranscribeOnly { get; set; }
    public string Voice { get; set; } = "Puck";
    public string? SystemInstruction { get; set; }
    public JsonArray? FunctionDeclarations { get; set; }
    public string ThinkingLevel { get; set; } = "minimal";
    public bool FastVad { get; set; } = true;
    public string? ResumptionHandle { get; set; }
}

/// <summary>
/// Raw WebSocket client for the Gemini Live API (BidiGenerateContent). Wire protocol validated against the live service
/// (setup/setupComplete, realtimeInput audio/text/video, toolCall/toolResponse, voiceActivity, sessionResumptionUpdate).
/// </summary>
public sealed class LiveSession : IAsyncDisposable
{
    private const string Endpoint =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private ClientWebSocket? _ws;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private CancellationTokenSource? _cts;
    private Task? _recvLoop;
    private readonly TaskCompletionSource<bool> _setupDone = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private LiveOptions _opt = new();

    public bool IsOpen => _ws?.State == WebSocketState.Open;
    public string? ResumptionHandle { get; private set; }
    public string Model => _opt.Model;
    public TimeSpan ConnectLatency { get; private set; }

    /// <summary>Model audio (24 kHz mono PCM16).</summary>
    public event Action<byte[]>? AudioReceived;
    /// <summary>Incremental or final input transcript from the Live model session.</summary>
    public event Action<string>? InputTranscript;
    public event Action<string>? OutputTranscript;
    /// <summary>Transcribe-only sessions: cumulative hypothesis for the current utterance (changes as audio flows).</summary>
    public event Action<string>? InterimTranscript;
    public event Action? TurnComplete;
    public event Action? Interrupted;
    /// <summary>"ACTIVITY_START" / "ACTIVITY_END" from server-side VAD.</summary>
    public event Action<string>? VoiceActivity;
    public event Action<LiveToolCall>? ToolCallReceived;
    public event Action<string>? GoAway;
    public event Action<string>? Error;
    public event Action<string>? Closed;

    public async Task ConnectAsync(LiveOptions opt, CancellationToken ct = default)
    {
        _opt = opt;
        bool useRelay = !string.IsNullOrWhiteSpace(opt.RelayUrl);
        if (!useRelay && string.IsNullOrWhiteSpace(opt.ApiKey)) throw new InvalidOperationException("Gemini API key is not configured.");
        var sw = System.Diagnostics.Stopwatch.StartNew();
        _cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        _ws = new ClientWebSocket();
        _ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
        string targetUri;
        if (useRelay)
        {
            var wsBase = opt.RelayUrl!.Trim().TrimEnd('/').Replace("https://", "wss://", StringComparison.OrdinalIgnoreCase).Replace("http://", "ws://", StringComparison.OrdinalIgnoreCase);
            targetUri = $"{wsBase}/ws/gemini?token={Uri.EscapeDataString(opt.RelayToken ?? "")}";
        }
        else
        {
            targetUri = $"{Endpoint}?key={Uri.EscapeDataString(opt.ApiKey)}";
        }
        await _ws.ConnectAsync(new Uri(targetUri), _cts.Token).ConfigureAwait(false);
        _recvLoop = Task.Run(() => ReceiveLoopAsync(_cts.Token));
        await SendJsonAsync(BuildSetup(opt)).ConfigureAwait(false);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(25));
        using var reg = timeout.Token.Register(() => _setupDone.TrySetException(new TimeoutException("Live setup timed out.")));
        await _setupDone.Task.ConfigureAwait(false);
        ConnectLatency = sw.Elapsed;
    }

    private static string BuildSetup(LiveOptions o)
    {
        var setup = new JsonObject { ["model"] = $"models/{o.Model}" };
        if (o.TranscribeOnly)
        {
            setup["generationConfig"] = new JsonObject { ["responseModalities"] = new JsonArray("TEXT") };
            setup["inputAudioTranscription"] = new JsonObject { ["mode"] = "VERBATIM" };
        }
        else
        {
            var gen = new JsonObject
            {
                ["responseModalities"] = new JsonArray("AUDIO"),
                ["speechConfig"] = new JsonObject
                {
                    ["voiceConfig"] = new JsonObject { ["prebuiltVoiceConfig"] = new JsonObject { ["voiceName"] = o.Voice } }
                },
            };
            if (o.ThinkingLevel is "low" or "medium" or "high")
                gen["thinkingConfig"] = new JsonObject { ["thinkingLevel"] = o.ThinkingLevel };
            setup["generationConfig"] = gen;
            if (!string.IsNullOrWhiteSpace(o.SystemInstruction))
                setup["systemInstruction"] = new JsonObject { ["parts"] = new JsonArray(new JsonObject { ["text"] = o.SystemInstruction }) };
            setup["inputAudioTranscription"] = new JsonObject();
            setup["outputAudioTranscription"] = new JsonObject();
            if (o.FunctionDeclarations is { Count: > 0 })
                setup["tools"] = new JsonArray(new JsonObject { ["functionDeclarations"] = JsonNode.Parse(o.FunctionDeclarations.ToJsonString()) });
            if (o.FastVad)
                setup["realtimeInputConfig"] = new JsonObject
                {
                    ["automaticActivityDetection"] = new JsonObject
                    {
                        ["startOfSpeechSensitivity"] = "START_SENSITIVITY_HIGH",
                        ["endOfSpeechSensitivity"] = "END_SENSITIVITY_HIGH",
                        ["prefixPaddingMs"] = 20,
                        ["silenceDurationMs"] = 150,
                    }
                };
            setup["contextWindowCompression"] = new JsonObject { ["slidingWindow"] = new JsonObject() };
            setup["sessionResumption"] = string.IsNullOrEmpty(o.ResumptionHandle)
                ? new JsonObject()
                : new JsonObject { ["handle"] = o.ResumptionHandle };
        }
        return new JsonObject { ["setup"] = setup }.ToJsonString();
    }

    // ---------------------------------------------------------------- sending

    private async Task SendJsonAsync(string json)
    {
        var ws = _ws;
        if (ws == null || ws.State != WebSocketState.Open) return;
        var bytes = Encoding.UTF8.GetBytes(json);
        await _sendLock.WaitAsync().ConfigureAwait(false);
        try
        {
            if (ws.State == WebSocketState.Open)
                await ws.SendAsync(bytes, WebSocketMessageType.Text, true, _cts?.Token ?? CancellationToken.None).ConfigureAwait(false);
        }
        finally { _sendLock.Release(); }
    }

    public Task SendAudioAsync(ReadOnlyMemory<byte> pcm16k)
    {
        if (!IsOpen) return Task.CompletedTask;
        var b64 = Convert.ToBase64String(pcm16k.Span);
        return SendJsonAsync("{\"realtimeInput\":{\"audio\":{\"data\":\"" + b64 + "\",\"mimeType\":\"audio/pcm;rate=16000\"}}}");
    }

    public Task SendVideoFrameAsync(byte[] jpeg) =>
        SendJsonAsync("{\"realtimeInput\":{\"video\":{\"data\":\"" + Convert.ToBase64String(jpeg) + "\",\"mimeType\":\"image/jpeg\"}}}");

    public Task SendTextAsync(string text) =>
        SendJsonAsync(new JsonObject { ["realtimeInput"] = new JsonObject { ["text"] = text } }.ToJsonString());

    public Task SendAudioStreamEndAsync() => SendJsonAsync("{\"realtimeInput\":{\"audioStreamEnd\":true}}");

    /// <summary>Adds a user-role note to the context without triggering a model response (turnComplete=false).</summary>
    public Task SendContextNoteAsync(string text) =>
        SendJsonAsync(new JsonObject
        {
            ["clientContent"] = new JsonObject
            {
                ["turns"] = new JsonArray(new JsonObject { ["role"] = "user", ["parts"] = new JsonArray(new JsonObject { ["text"] = text }) }),
                ["turnComplete"] = false,
            }
        }.ToJsonString());

    public Task SendToolResponseAsync(string id, string name, JsonNode response, string? scheduling = null)
    {
        var fr = new JsonObject { ["id"] = id, ["name"] = name, ["response"] = response };
        if (!string.IsNullOrEmpty(scheduling)) fr["scheduling"] = scheduling;
        return SendJsonAsync(new JsonObject { ["toolResponse"] = new JsonObject { ["functionResponses"] = new JsonArray(fr) } }.ToJsonString());
    }

    // ---------------------------------------------------------------- receiving

    private async Task ReceiveLoopAsync(CancellationToken ct)
    {
        var ws = _ws!;
        var buffer = new byte[64 * 1024];
        using var ms = new MemoryStream();
        try
        {
            while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
            {
                ms.SetLength(0);
                ValueWebSocketReceiveResult r;
                do
                {
                    r = await ws.ReceiveAsync(buffer.AsMemory(), ct).ConfigureAwait(false);
                    if (r.MessageType == WebSocketMessageType.Close)
                    {
                        Closed?.Invoke($"{ws.CloseStatus} {ws.CloseStatusDescription}");
                        _setupDone.TrySetException(new InvalidOperationException($"Socket closed: {ws.CloseStatus} {ws.CloseStatusDescription}"));
                        return;
                    }
                    ms.Write(buffer, 0, r.Count);
                } while (!r.EndOfMessage);

                try { Dispatch(JsonNode.Parse(ms.GetBuffer().AsSpan(0, (int)ms.Length))); }
                catch (Exception ex) { Error?.Invoke("parse: " + ex.Message); }
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            _setupDone.TrySetException(ex);
            Closed?.Invoke(ex.Message);
        }
    }

    private void Dispatch(JsonNode? root)
    {
        if (root is not JsonObject msg) return;

        if (msg.ContainsKey("setupComplete")) { _setupDone.TrySetResult(true); return; }

        if (msg["sessionResumptionUpdate"] is JsonObject sru && sru["resumable"]?.GetValue<bool>() == true)
            ResumptionHandle = sru["newHandle"]?.GetValue<string>() ?? ResumptionHandle;

        if (msg["voiceActivity"] is JsonObject va && va["type"]?.GetValue<string>() is { } vt) VoiceActivity?.Invoke(vt);
        if (msg["goAway"] is JsonObject ga) GoAway?.Invoke(ga["timeLeft"]?.ToString() ?? "");

        if (msg["toolCall"]?["functionCalls"] is JsonArray calls)
            foreach (var c in calls)
                if (c is JsonObject co)
                    ToolCallReceived?.Invoke(new LiveToolCall(
                        co["id"]?.GetValue<string>() ?? "", co["name"]?.GetValue<string>() ?? "",
                        co["args"] as JsonObject ?? new JsonObject()));

        if (msg["serverContent"] is JsonObject sc)
        {
            if (sc["interrupted"]?.GetValue<bool>() == true) Interrupted?.Invoke();
            if (sc["interimInputTranscription"]?["text"]?.GetValue<string>() is { } interim) InterimTranscript?.Invoke(interim);
            if (sc["inputTranscription"]?["text"]?.GetValue<string>() is { } it) InputTranscript?.Invoke(it);
            if (sc["outputTranscription"]?["text"]?.GetValue<string>() is { } ot) OutputTranscript?.Invoke(ot);
            if (sc["modelTurn"]?["parts"] is JsonArray parts)
                foreach (var p in parts)
                    if (p?["inlineData"]?["data"]?.GetValue<string>() is { Length: > 0 } b64)
                        AudioReceived?.Invoke(Convert.FromBase64String(b64));
            if (sc["turnComplete"]?.GetValue<bool>() == true) TurnComplete?.Invoke();
        }
    }

    public async ValueTask DisposeAsync()
    {
        try { _cts?.Cancel(); } catch { }
        var ws = _ws;
        if (ws != null)
        {
            try
            {
                if (ws.State == WebSocketState.Open)
                    await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", new CancellationTokenSource(1500).Token).ConfigureAwait(false);
            }
            catch { }
            ws.Dispose();
        }
        _ws = null;
    }
}
