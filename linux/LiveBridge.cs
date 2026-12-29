using System.Net.Http.Headers;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Paries.Linux;

public sealed class LinuxAiBridge
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(60) };
    private readonly IdempotencyGuard _dedup = new();
    private ClientWebSocket? _ws;

    public async Task<(bool Ok, string Msg)> TestRelayAsync(LinuxVault v)
    {
        var b = v.RelayUrl.Trim().TrimEnd('/');
        if (!b.StartsWith("http")) return (false, "آدرس Cloudflare Worker باید با https:// شروع شود.");
        try
        {
            using var r = await Http.GetAsync($"{b}/health");
            var body = await r.Content.ReadAsStringAsync();
            if (!r.IsSuccessStatusCode) return (false, $"Relay HTTP {(int)r.StatusCode}");
            var j = JsonNode.Parse(body);
            return (true, $"Relay متصل · Gemini: {j?["geminiKeyCount"]} کلید · OpenAI: {(j?["openaiConfigured"]?.GetValue<bool>() == true ? "✓" : "✗")}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public async Task<(bool Ok, string Msg)> TestGeminiAsync(LinuxVault v)
    {
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        var url = useRelay ? $"{v.RelayUrl.TrimEnd('/')}/gemini/v1beta/models?pageSize=100" : "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100";
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        if (useRelay) req.Headers.Add("X-Paries-Token", v.RelayToken);
        else req.Headers.Add("x-goog-api-key", v.GeminiKey);
        try
        {
            using var resp = await Http.SendAsync(req);
            var raw = await resp.Content.ReadAsStringAsync();
            if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}: {raw[..Math.Min(160, raw.Length)]}");
            bool live = raw.Contains("gemini-4-live", StringComparison.OrdinalIgnoreCase);
            return (true, $"Gemini متصل · Gemini 4 Live: {(live ? "✓" : "✗")}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public async Task<(bool Ok, string Msg)> TestOpenAiAsync(LinuxVault v)
    {
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        var url = useRelay ? $"{v.RelayUrl.TrimEnd('/')}/openai/v1/models" : "https://api.openai.com/v1/models";
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        if (useRelay) req.Headers.Add("X-Paries-Token", v.RelayToken);
        else req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", v.OpenAiKey);
        try
        {
            using var resp = await Http.SendAsync(req);
            var raw = await resp.Content.ReadAsStringAsync();
            return resp.IsSuccessStatusCode ? (true, "ChatGPT متصل ✓") : (false, $"OpenAI HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public async Task<(bool Ok, string Msg)> TestClaudeAsync(LinuxVault v)
    {
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        if (!useRelay && string.IsNullOrWhiteSpace(v.ClaudeKey)) return (false, "کلید Claude وارد نشده (اختیاری).");
        var url = useRelay ? $"{v.RelayUrl.TrimEnd('/')}/claude/v1/messages" : "https://api.anthropic.com/v1/messages";
        var body = new JsonObject { ["model"] = "claude-sonnet-4-5", ["max_tokens"] = 16, ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = "OK" } } };
        using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json") };
        req.Headers.Add("anthropic-version", "2023-06-01");
        if (useRelay) req.Headers.Add("X-Paries-Token", v.RelayToken);
        if (!string.IsNullOrWhiteSpace(v.ClaudeKey)) req.Headers.Add("x-api-key", v.ClaudeKey);
        try
        {
            using var resp = await Http.SendAsync(req);
            return resp.IsSuccessStatusCode ? (true, "Claude متصل ✓") : (false, $"Claude HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public async Task<(bool Ok, string Text)> ChatOrAnalyzeAsync(LinuxVault v, string prompt, string? filePath)
    {
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        if (v.AiProvider == "claude" && (!string.IsNullOrWhiteSpace(v.ClaudeKey) || useRelay))
        {
            var cUrl = useRelay ? $"{v.RelayUrl.TrimEnd('/')}/claude/v1/messages" : "https://api.anthropic.com/v1/messages";
            var cBody = new JsonObject { ["model"] = "claude-sonnet-4-5", ["max_tokens"] = 4096, ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = prompt } } };
            using var creq = new HttpRequestMessage(HttpMethod.Post, cUrl) { Content = new StringContent(cBody.ToJsonString(), Encoding.UTF8, "application/json") };
            creq.Headers.Add("anthropic-version", "2023-06-01");
            if (useRelay) creq.Headers.Add("X-Paries-Token", v.RelayToken);
            if (!string.IsNullOrWhiteSpace(v.ClaudeKey)) creq.Headers.Add("x-api-key", v.ClaudeKey);
            using var cresp = await Http.SendAsync(creq);
            var craw = await cresp.Content.ReadAsStringAsync();
            if (!cresp.IsSuccessStatusCode) return (false, $"Claude HTTP {(int)cresp.StatusCode}: {craw[..Math.Min(180, craw.Length)]}");
            var ctxt = JsonNode.Parse(craw)?["content"]?[0]?["text"]?.GetValue<string>() ?? "";
            return (true, $"[Claude]\n{ctxt}");
        }
        bool useOai = (v.AiProvider == "openai" && (!string.IsNullOrWhiteSpace(v.OpenAiKey) || useRelay)) ||
            (v.AiProvider == "auto" && string.IsNullOrWhiteSpace(v.GeminiKey) && !string.IsNullOrWhiteSpace(v.OpenAiKey));

        byte[]? bytes = null; string? textFile = null; string mime = "text/plain";
        if (!string.IsNullOrWhiteSpace(filePath) && File.Exists(filePath))
        {
            var ext = Path.GetExtension(filePath).ToLowerInvariant();
            if (ext is ".txt" or ".md" or ".py" or ".cs" or ".sh" or ".js" or ".ts" or ".json" or ".html" or ".css")
                textFile = await File.ReadAllTextAsync(filePath);
            else
            {
                bytes = await File.ReadAllBytesAsync(filePath);
                mime = ext switch { ".png" => "image/png", ".jpg" or ".jpeg" => "image/jpeg", ".mp4" => "video/mp4", ".mp3" => "audio/mpeg", ".wav" => "audio/wav", ".pdf" => "application/pdf", _ => "application/octet-stream" };
            }
        }

        if (useOai)
        {
            var content = new JsonArray { new JsonObject { ["type"] = "text", ["text"] = textFile != null ? $"{textFile[..Math.Min(20000, textFile.Length)]}\n\n{prompt}" : prompt } };
            if (bytes != null && mime.StartsWith("image/"))
                content.Add(new JsonObject { ["type"] = "image_url", ["image_url"] = new JsonObject { ["url"] = $"data:{mime};base64,{Convert.ToBase64String(bytes)}" } });
            var body = new JsonObject { ["model"] = "gpt-4o-mini", ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = content } } };
            var url = useRelay ? $"{v.RelayUrl.TrimEnd('/')}/openai/v1/chat/completions" : "https://api.openai.com/v1/chat/completions";
            using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json") };
            if (useRelay) req.Headers.Add("X-Paries-Token", v.RelayToken);
            else req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", v.OpenAiKey);
            using var resp = await Http.SendAsync(req);
            var raw = await resp.Content.ReadAsStringAsync();
            if (!resp.IsSuccessStatusCode) return (false, $"OpenAI HTTP {(int)resp.StatusCode}: {raw[..Math.Min(180, raw.Length)]}");
            var reply = JsonNode.Parse(raw)?["choices"]?[0]?["message"]?["content"]?.GetValue<string>() ?? "";
            return (true, $"[ChatGPT]\n{reply}");
        }

        var parts = new JsonArray();
        if (textFile != null) parts.Add(new JsonObject { ["text"] = textFile[..Math.Min(28000, textFile.Length)] });
        else if (bytes != null) parts.Add(new JsonObject { ["inlineData"] = new JsonObject { ["mimeType"] = mime, ["data"] = Convert.ToBase64String(bytes) } });
        parts.Add(new JsonObject { ["text"] = string.IsNullOrWhiteSpace(prompt) ? "این محتوا را فارسی تحلیل کن." : prompt });
        var gemBody = new JsonObject { ["contents"] = new JsonArray { new JsonObject { ["parts"] = parts } } };
        var gemUrl = useRelay
            ? $"{v.RelayUrl.TrimEnd('/')}/gemini/v1beta/models/gemini-3.5-flash:generateContent"
            : "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash:generateContent";
        using var greq = new HttpRequestMessage(HttpMethod.Post, gemUrl) { Content = new StringContent(gemBody.ToJsonString(), Encoding.UTF8, "application/json") };
        if (useRelay) greq.Headers.Add("X-Paries-Token", v.RelayToken);
        else greq.Headers.Add("x-goog-api-key", v.GeminiKey);
        using var gresp = await Http.SendAsync(greq);
        var graw = await gresp.Content.ReadAsStringAsync();
        if (!gresp.IsSuccessStatusCode) return (false, $"Gemini HTTP {(int)gresp.StatusCode}: {graw[..Math.Min(180, graw.Length)]}");
        var txt = JsonNode.Parse(graw)?["candidates"]?[0]?["content"]?["parts"]?[0]?["text"]?.GetValue<string>() ?? "";
        return (true, $"[Gemini]\n{txt}");
    }

    public async Task<(bool Ok, string Msg)> GenerateImageAsync(LinuxVault v, string prompt)
    {
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        var url = useRelay
            ? $"{v.RelayUrl.TrimEnd('/')}/gemini/v1beta/models/gemini-3.1-flash-lite-image:generateContent"
            : "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite-image:generateContent";
        var body = new JsonObject
        {
            ["contents"] = new JsonArray { new JsonObject { ["parts"] = new JsonArray { new JsonObject { ["text"] = prompt } } } },
            ["generationConfig"] = new JsonObject { ["responseModalities"] = new JsonArray("IMAGE", "TEXT") }
        };
        using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json") };
        if (useRelay) req.Headers.Add("X-Paries-Token", v.RelayToken);
        else req.Headers.Add("x-goog-api-key", v.GeminiKey);
        try
        {
            using var resp = await Http.SendAsync(req);
            var raw = await resp.Content.ReadAsStringAsync();
            if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}: {raw[..Math.Min(180, raw.Length)]}");
            var parts = JsonNode.Parse(raw)?["candidates"]?[0]?["content"]?["parts"]?.AsArray();
            if (parts != null)
            {
                foreach (var p in parts)
                {
                    var b64 = (p?["inlineData"] ?? p?["inline_data"])?["data"]?.GetValue<string>();
                    if (!string.IsNullOrEmpty(b64))
                    {
                        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Pictures", "Paries");
                        Directory.CreateDirectory(dir);
                        var path = Path.Combine(dir, $"paries_{DateTime.Now:yyyyMMdd_HHmmss}.png");
                        await File.WriteAllBytesAsync(path, Convert.FromBase64String(b64));
                        return (true, $"🎨 تصویر ساخته و ذخیره شد: {path}");
                    }
                }
            }
            return (false, "پاسخ بدون داده تصویر بود.");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public async Task<(bool Ok, string Msg)> ConnectLiveAsync(LinuxVault v, Action<string> onLog)
    {
        DisconnectLive();
        var useRelay = v.UseRelay && !string.IsNullOrWhiteSpace(v.RelayUrl);
        string uri;
        if (useRelay)
        {
            var wb = v.RelayUrl.TrimEnd('/').Replace("https://", "wss://").Replace("http://", "ws://");
            var path = v.VoiceEngine == "openai" ? $"/ws/openai?model=gpt-realtime-2.1-mini&token={Uri.EscapeDataString(v.RelayToken)}" : $"/ws/gemini?token={Uri.EscapeDataString(v.RelayToken)}";
            uri = wb + path;
        }
        else if (v.VoiceEngine == "openai")
        {
            uri = "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1-mini";
        }
        else
        {
            uri = $"wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key={Uri.EscapeDataString(v.GeminiKey)}";
        }
        _ws = new ClientWebSocket();
        if (!useRelay && v.VoiceEngine == "openai") _ws.Options.SetRequestHeader("Authorization", $"Bearer {v.OpenAiKey}");
        try
        {
            await _ws.ConnectAsync(new Uri(uri), CancellationToken.None);
            onLog($"WS open ({(useRelay ? "Cloudflare Relay" : "Direct")}), sending setup...");
            var setupPayload = v.VoiceEngine == "openai"
                ? new JsonObject
                {
                    ["type"] = "session.update",
                    ["session"] = new JsonObject
                    {
                        ["type"] = "realtime",
                        ["instructions"] = "You are Paries (پریس), a fast friendly Linux voice assistant. Mirror Persian/English.",
                        ["output_modalities"] = new JsonArray("text")
                    }
                }.ToJsonString()
                : new JsonObject
                {
                    ["setup"] = new JsonObject
                    {
                        ["model"] = "models/gemini-4-live",
                        ["generationConfig"] = new JsonObject
                        {
                            ["responseModalities"] = new JsonArray("AUDIO"),
                            ["speechConfig"] = new JsonObject { ["voiceConfig"] = new JsonObject { ["prebuiltVoiceConfig"] = new JsonObject { ["voiceName"] = "Puck" } } }
                        },
                        ["systemInstruction"] = new JsonObject
                        {
                            ["parts"] = new JsonArray(new JsonObject { ["text"] = "You are Paries (پریس), a fast friendly Linux assistant.\n\n" + LinuxAutomation.BuildHardwareProfile() })
                        },
                        ["inputAudioTranscription"] = new JsonObject(),
                        ["outputAudioTranscription"] = new JsonObject()
                    }
                }.ToJsonString();
            await _ws.SendAsync(Encoding.UTF8.GetBytes(setupPayload), WebSocketMessageType.Text, true, CancellationToken.None);

            // ReceiveLoop reads both Text AND Binary frames (Gemini Live sends setupComplete as Binary).
            var sock = _ws;
            _ = Task.Run(async () =>
            {
                var buf = new byte[64 * 1024];
                using var ms = new MemoryStream();
                try
                {
                    while (sock.State == WebSocketState.Open)
                    {
                        ms.SetLength(0);
                        WebSocketReceiveResult r;
                        do
                        {
                            r = await sock.ReceiveAsync(buf, CancellationToken.None);
                            if (r.MessageType == WebSocketMessageType.Close) { onLog($"WS closed {r.CloseStatus}"); return; }
                            ms.Write(buf, 0, r.Count);
                        } while (!r.EndOfMessage);
                        var txt = Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length);
                        if (txt.Contains("setupComplete")) onLog("setupComplete OK ✓");
                        else if (txt.Contains("session.updated")) onLog("OpenAI session.updated OK ✓");
                        else if (txt.Contains("\"error\"")) onLog($"SERVER ERR: {txt[..Math.Min(180, txt.Length)]}");
                    }
                }
                catch (Exception ex) { onLog($"WS recv ended: {ex.Message}"); }
            });
            return (true, "متصل ✓");
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
    }

    public string RunLinuxToolDedup(string callId, string tool, string argsJson, Func<string> exec)
    {
        var hit = _dedup.CheckCallId(callId);
        if (hit != null) return hit;
        if (_dedup.IsDuplicate(tool, argsJson)) return "{\"ok\":true,\"deduped\":true}";
        var res = exec();
        _dedup.Record(callId, res);
        return res;
    }

    public void DisconnectLive()
    {
        try { _ws?.Dispose(); } catch { }
        _ws = null;
    }
}
