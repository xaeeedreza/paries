using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

/// <summary>
/// Ping-safe idempotency & semantic action deduplication engine (Stripe/Temporal pattern).
/// Prevents high-ping WebSocket retransmits, packet jitter, or repeated transcripts from executing
/// the same click/hotkey/open_app/generation action multiple times.
/// </summary>
public sealed class IdempotencyGuard
{
    private readonly object _lock = new();
    private readonly Dictionary<string, (DateTime At, JsonObject Result)> _byCallId = new(StringComparer.Ordinal);
    private readonly Queue<string> _order = new();
    private readonly Dictionary<string, DateTime> _semantic = new(StringComparer.Ordinal);

    private static TimeSpan TtlFor(string tool) => tool switch
    {
        "open_app" or "create_file" or "write_file" or "generate_image" or "generate_video" or "screen_record" => TimeSpan.FromSeconds(10),
        "locate_and_click" or "locate_and_hold" or "mouse_click" or "mouse_hold" or "uia_click" or "press_hotkey" or "type_text" => TimeSpan.FromMilliseconds(2600),
        _ => TimeSpan.FromMilliseconds(1800),
    };

    private static bool Exempt(string tool) =>
        tool is "wait_ms" or "inspect_screen" or "uia_inspect" or "list_windows" or "read_clipboard" or "system_telemetry" or "blender_scene_info" or "recall_memory";

    private static string Fingerprint(string tool, JsonObject args)
    {
        var bytes = Encoding.UTF8.GetBytes($"{tool}|{args.ToJsonString().Trim().ToLowerInvariant()}");
        return Convert.ToHexString(SHA256.HashData(bytes));
    }

    public JsonObject? CheckCallId(string callId)
    {
        if (string.IsNullOrWhiteSpace(callId)) return null;
        lock (_lock)
        {
            if (_byCallId.TryGetValue(callId, out var e))
            {
                if (DateTime.UtcNow - e.At <= TimeSpan.FromMinutes(5))
                    return JsonNode.Parse(e.Result.ToJsonString())!.AsObject();
                _byCallId.Remove(callId);
            }
            return null;
        }
    }

    public bool IsDuplicateSemantic(string tool, JsonObject args)
    {
        if (Exempt(tool)) return false;
        var fp = Fingerprint(tool, args);
        var now = DateTime.UtcNow;
        var ttl = TtlFor(tool);
        lock (_lock)
        {
            var expired = _semantic.Where(kv => now - kv.Value > TimeSpan.FromSeconds(15)).Select(kv => kv.Key).ToList();
            foreach (var k in expired) _semantic.Remove(k);
            if (_semantic.TryGetValue(fp, out var last) && now - last < ttl) return true;
            _semantic[fp] = now;
            return false;
        }
    }

    public void Record(string callId, JsonObject result)
    {
        if (string.IsNullOrWhiteSpace(callId)) return;
        lock (_lock)
        {
            _byCallId[callId] = (DateTime.UtcNow, JsonNode.Parse(result.ToJsonString())!.AsObject());
            _order.Enqueue(callId);
            while (_order.Count > 256)
            {
                var old = _order.Dequeue();
                _byCallId.Remove(old);
            }
        }
    }
}
