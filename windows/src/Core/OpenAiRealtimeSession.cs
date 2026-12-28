using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

/// <summary>
/// Native OpenAI Realtime Voice WebSocket client (gpt-realtime-2.1-mini).
/// Supports direct OpenAI API or zero-VPN Cloudflare Worker Relay (/ws/openai).
/// </summary>
public sealed class OpenAiRealtimeSession : IAsyncDisposable
{
    private ClientWebSocket? _ws;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private CancellationTokenSource? _cts;
    private Task? _recvLoop;
    private readonly TaskCompletionSource<bool> _readyTcs = new(TaskCreationOptions.RunContinuationsAsynchronously);

    public bool IsOpen => _ws?.State == WebSocketState.Open;
    public event Action<byte[]>? AudioReceived;
    public event Action<string>? InputTranscript;
    public event Action<string>? OutputTranscript;
    public event Action<string, string, JsonObject>? ToolCallReceived;
    public event Action<string>? Error;
    public event Action<string>? Closed;

    public async Task ConnectAsync(string apiKey, string? relayUrl = null, string? relayToken = null, string model = "gpt-realtime-2.1-mini", string instructions = "", CancellationToken ct = default)
    {
        bool useRelay = !string.IsNullOrWhiteSpace(relayUrl);
        if (!useRelay && string.IsNullOrWhiteSpace(apiKey))
            throw new InvalidOperationException("کلید OpenAI تنظیم نشده است.");

        _cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        _ws = new ClientWebSocket();
        _ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
        Uri uri;
        if (useRelay)
        {
            var wsBase = relayUrl!.Trim().TrimEnd('/').Replace("https://", "wss://", StringComparison.OrdinalIgnoreCase).Replace("http://", "ws://", StringComparison.OrdinalIgnoreCase);
            uri = new Uri($"{wsBase}/ws/openai?model={Uri.EscapeDataString(model)}&token={Uri.EscapeDataString(relayToken ?? "")}");
        }
        else
        {
            uri = new Uri($"wss://api.openai.com/v1/realtime?model={Uri.EscapeDataString(model)}");
            _ws.Options.SetRequestHeader("Authorization", $"Bearer {apiKey.Trim()}");
        }
        await _ws.ConnectAsync(uri, _cts.Token).ConfigureAwait(false);
        _recvLoop = Task.Run(() => RecvAsync(_cts.Token));

        var upd = new JsonObject
        {
            ["type"] = "session.update",
            ["session"] = new JsonObject
            {
                ["type"] = "realtime",
                ["instructions"] = string.IsNullOrWhiteSpace(instructions) ? "You are Paries (پریس), a fast friendly teenage-boy Windows voice assistant. Mirror Persian/English." : instructions,
                ["output_modalities"] = new JsonArray("audio"),
                ["audio"] = new JsonObject
                {
                    ["input"] = new JsonObject { ["format"] = new JsonObject { ["type"] = "audio/pcm", ["rate"] = 24000 } },
                    ["output"] = new JsonObject { ["format"] = new JsonObject { ["type"] = "audio/pcm", ["rate"] = 24000 }, ["voice"] = "cedar" }
                }
            }
        };
        await SendAsync(upd.ToJsonString()).ConfigureAwait(false);
        using var to = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        using var reg = to.Token.Register(() => _readyTcs.TrySetException(new TimeoutException("OpenAI Realtime setup timed out.")));
        await _readyTcs.Task.ConfigureAwait(false);
    }

    public async Task SendAudio16kAsync(byte[] pcm16k)
    {
        if (!IsOpen || pcm16k.Length < 4) return;
        var up = Upsample16to24(pcm16k);
        await SendAsync($"{{\"type\":\"input_audio_buffer.append\",\"audio\":\"{Convert.ToBase64String(up)}\"}}").ConfigureAwait(false);
    }

    public async Task SendTextAsync(string text)
    {
        var item = new JsonObject
        {
            ["type"] = "conversation.item.create",
            ["item"] = new JsonObject
            {
                ["type"] = "message",
                ["role"] = "user",
                ["content"] = new JsonArray(new JsonObject { ["type"] = "input_text", ["text"] = text })
            }
        };
        await SendAsync(item.ToJsonString()).ConfigureAwait(false);
        await SendAsync("{\"type\":\"response.create\"}").ConfigureAwait(false);
    }

    public async Task SendToolOutputAsync(string callId, JsonObject result)
    {
        var item = new JsonObject
        {
            ["type"] = "conversation.item.create",
            ["item"] = new JsonObject { ["type"] = "function_call_output", ["call_id"] = callId, ["output"] = result.ToJsonString() }
        };
        await SendAsync(item.ToJsonString()).ConfigureAwait(false);
        await SendAsync("{\"type\":\"response.create\"}").ConfigureAwait(false);
    }

    private async Task SendAsync(string json)
    {
        if (_ws?.State != WebSocketState.Open) return;
        await _sendLock.WaitAsync().ConfigureAwait(false);
        try
        {
            var bytes = Encoding.UTF8.GetBytes(json);
            await _ws.SendAsync(bytes, WebSocketMessageType.Text, true, _cts?.Token ?? CancellationToken.None).ConfigureAwait(false);
        }
        catch { }
        finally { _sendLock.Release(); }
    }

    private async Task RecvAsync(CancellationToken ct)
    {
        var buf = new byte[64 * 1024];
        using var ms = new MemoryStream();
        try
        {
            while (!ct.IsCancellationRequested && _ws?.State == WebSocketState.Open)
            {
                ms.SetLength(0);
                WebSocketReceiveResult r;
                do
                {
                    r = await _ws.ReceiveAsync(buf, ct).ConfigureAwait(false);
                    if (r.MessageType == WebSocketMessageType.Close) { Closed?.Invoke(r.CloseStatusDescription ?? "closed"); return; }
                    ms.Write(buf, 0, r.Count);
                } while (!r.EndOfMessage);
                Handle(Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length));
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) { _readyTcs.TrySetException(ex); Error?.Invoke(ex.Message); Closed?.Invoke(ex.Message); }
    }

    private void Handle(string raw)
    {
        JsonObject? m;
        try { m = JsonNode.Parse(raw)?.AsObject(); } catch { return; }
        if (m == null) return;
        var type = m["type"]?.GetValue<string>() ?? "";
        switch (type)
        {
            case "session.updated":
                _readyTcs.TrySetResult(true);
                break;
            case "response.output_audio.delta":
            case "response.audio.delta":
                var ab = m["delta"]?.GetValue<string>();
                if (!string.IsNullOrEmpty(ab)) AudioReceived?.Invoke(Convert.FromBase64String(ab));
                break;
            case "response.output_audio_transcript.delta":
            case "response.audio_transcript.delta":
                var td = m["delta"]?.GetValue<string>();
                if (!string.IsNullOrEmpty(td)) OutputTranscript?.Invoke(td);
                break;
            case "conversation.item.input_audio_transcription.completed":
                var it = m["transcript"]?.GetValue<string>();
                if (!string.IsNullOrWhiteSpace(it)) InputTranscript?.Invoke(it);
                break;
            case "response.function_call_arguments.done":
                var cid = m["call_id"]?.GetValue<string>() ?? "";
                var name = m["name"]?.GetValue<string>() ?? "";
                var args = JsonNode.Parse(m["arguments"]?.GetValue<string>() ?? "{}")?.AsObject() ?? new JsonObject();
                ToolCallReceived?.Invoke(cid, name, args);
                break;
            case "error":
                var err = m["error"]?.AsObject();
                var code = err?["code"]?.GetValue<string>() ?? "";
                var msg = err?["message"]?.GetValue<string>() ?? raw;
                if (code is "credit_balance_exhausted" or "insufficient_quota")
                    _readyTcs.TrySetException(new InvalidOperationException("اعتبار OpenAI تمام شده است (credit_balance_exhausted)."));
                Error?.Invoke($"{code}: {msg}");
                break;
        }
    }

    private static byte[] Upsample16to24(byte[] src)
    {
        int n = src.Length / 2;
        int m = (n * 3) / 2;
        var outBytes = new byte[m * 2];
        for (int i = 0; i < m; i++)
        {
            double pos = i * 2.0 / 3.0;
            int idx = Math.Clamp((int)pos, 0, n - 1);
            int idx2 = Math.Min(idx + 1, n - 1);
            double frac = pos - idx;
            short a = BitConverter.ToInt16(src, idx * 2);
            short b = BitConverter.ToInt16(src, idx2 * 2);
            short s = (short)Math.Clamp((int)(a + (b - a) * frac), -32768, 32767);
            BitConverter.TryWriteBytes(outBytes.AsSpan(i * 2, 2), s);
        }
        return outBytes;
    }

    public async ValueTask DisposeAsync()
    {
        try { _cts?.Cancel(); } catch { }
        try { if (_ws != null && _ws.State == WebSocketState.Open) await _ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None).ConfigureAwait(false); } catch { }
        _ws?.Dispose();
        _cts?.Dispose();
    }
}
