using System.Security.Cryptography;
using System.Text;

namespace Paries.Linux;

public sealed class IdempotencyGuard
{
    private readonly object _lock = new();
    private readonly Dictionary<string, (DateTime At, string Result)> _callIds = new();
    private readonly Dictionary<string, DateTime> _semantic = new();

    public string? CheckCallId(string id)
    {
        if (string.IsNullOrWhiteSpace(id)) return null;
        lock (_lock)
        {
            if (_callIds.TryGetValue(id, out var e) && (DateTime.UtcNow - e.At).TotalMinutes <= 5) return e.Result;
            return null;
        }
    }

    public bool IsDuplicate(string tool, string argsJson)
    {
        var fp = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes($"{tool}|{argsJson.Trim().ToLowerInvariant()}")));
        var now = DateTime.UtcNow;
        var ttl = tool is "open_app" or "create_file" or "generate_image" ? 10.0 : 2.6;
        lock (_lock)
        {
            foreach (var k in _semantic.Where(kv => (now - kv.Value).TotalSeconds > 15).Select(kv => kv.Key).ToList())
                _semantic.Remove(k);
            if (_semantic.TryGetValue(fp, out var last) && (now - last).TotalSeconds < ttl) return true;
            _semantic[fp] = now;
            return false;
        }
    }

    public void Record(string id, string result)
    {
        if (string.IsNullOrWhiteSpace(id)) return;
        lock (_lock) { _callIds[id] = (DateTime.UtcNow, result); }
    }
}
