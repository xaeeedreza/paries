using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

public sealed record LicenseState(bool Locked, string Reason, long RemainingMs, double TrialHours, string DeviceId, bool Offline);
public sealed record LicenseRecord(string DeviceId, string Name, string Platform, string Version, bool Locked, bool Approved, bool Revoked, string Reason, long RemainingMs, long LastSeenMs);
public sealed record SupportMessageRecord(string Id, string DeviceId, string Name, string Contact, string Platform, string Version, string Message, long SentAtMs);

/// <summary>
/// Server-enforced 14-hour Trial License Engine & Owner Purchase Inbox (Windows v5.1.1).
/// OWNER edition ALWAYS bypasses trial lock and unlocks License Manager + Purchase Inbox.
/// </summary>
public static class PariesLicenseClient
{
    public const string DefaultLicenseServer = "https://paries-relay.saeedrezaaj.workers.dev";
    private const long TrialMs = 14L * 3600_000L;
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(14) };

    public static string GetDeviceId()
    {
        var raw = $"{Environment.MachineName}_{Environment.UserName}_win";
        var hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(raw)))[..12].ToLowerInvariant();
        return $"win_{hash}";
    }

    public static string ServerBase(AppSettings s) =>
        string.IsNullOrWhiteSpace(s.RelayUrl) ? DefaultLicenseServer : s.RelayUrl.Trim().TrimEnd('/');

    public static string FormatRemaining(long ms)
    {
        if (ms <= 0) return "۰:۰۰ (منقضی‌شده)";
        var mins = ms / 60_000L;
        var h = mins / 60L;
        var m = mins % 60L;
        return h > 240 ? "نامحدود (تأییدشده ✓)" : $"{h} ساعت و {m} دقیقه";
    }

    public static async Task<LicenseState> CheckAsync(AppSettings s, bool isOwner, CancellationToken ct = default)
    {
        var devId = GetDeviceId();
        if (isOwner) return new LicenseState(false, "owner", long.MaxValue / 4, 14, devId, false);
        long nowLocal = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (s.TrialFirstSeenLocalMs <= 0) { s.TrialFirstSeenLocalMs = nowLocal; ConfigStore.SaveSettings(s); }

        try
        {
            var body = JsonSerializer.Serialize(new
            {
                deviceId = devId,
                name = Environment.MachineName,
                platform = $"Windows {Environment.OSVersion.Version.Major}",
                version = "5.1.1"
            });
            using var resp = await Http.PostAsync($"{ServerBase(s)}/license/check", new StringContent(body, Encoding.UTF8, "application/json"), ct).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (resp.IsSuccessStatusCode)
            {
                var j = JsonNode.Parse(raw)!;
                bool locked = j["locked"]?.GetValue<bool>() == true;
                string reason = j["reason"]?.GetValue<string>() ?? "trial_active";
                long rem = j["remainingMs"]?.GetValue<long>() ?? TrialMs;
                bool approved = j["approved"]?.GetValue<bool>() == true;
                bool revoked = j["revoked"]?.GetValue<bool>() == true;
                s.TrialFirstSeenLocalMs = j["firstSeenMs"]?.GetValue<long>() ?? s.TrialFirstSeenLocalMs;
                s.TrialApprovedCached = approved;
                s.TrialRevokedCached = revoked;
                s.LastServerCheckMs = j["serverMs"]?.GetValue<long>() ?? nowLocal;
                ConfigStore.SaveSettings(s);
                return new LicenseState(locked, reason, rem, j["trialHours"]?.GetValue<double>() ?? 14.0, devId, false);
            }
        }
        catch { }

        if (s.TrialRevokedCached) return new LicenseState(true, "revoked", 0, 14, devId, true);
        if (s.TrialApprovedCached) return new LicenseState(false, "approved", long.MaxValue / 4, 14, devId, true);
        long effNow = Math.Max(nowLocal, s.LastServerCheckMs);
        long remLocal = Math.Max(0, TrialMs - Math.Max(0, effNow - s.TrialFirstSeenLocalMs));
        return new LicenseState(remLocal <= 0, remLocal <= 0 ? "trial_expired" : "offline_trial", remLocal, 14, devId, true);
    }

    public static async Task<(bool Ok, string Message)> SendSupportMessageAsync(AppSettings s, string name, string contact, string message, CancellationToken ct = default)
    {
        try
        {
            var body = JsonSerializer.Serialize(new
            {
                deviceId = GetDeviceId(),
                name = name.Trim(),
                contact = contact.Trim(),
                message = message.Trim(),
                platform = $"Windows {Environment.OSVersion.Version.Major}",
                version = "5.1.1"
            });
            using var resp = await Http.PostAsync($"{ServerBase(s)}/support/message", new StringContent(body, Encoding.UTF8, "application/json"), ct).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (resp.IsSuccessStatusCode) return (true, "✓ پیام شما برای مالک ارسال شد! به‌زودی بررسی و دستگاهتان فعال می‌شود.");
            var err = JsonNode.Parse(raw)?["error"]?.GetValue<string>();
            return (false, err ?? $"HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, $"خطای شبکه: {ex.Message}"); }
    }

    public static async Task<(bool Ok, string Message, List<LicenseRecord> List)> FetchLicensesAsync(AppSettings s)
    {
        var tok = ConfigStore.GetRelayToken();
        if (string.IsNullOrWhiteSpace(tok)) return (false, "برای مدیریت لایسنس‌ها، RELAY_TOKEN در تنظیمات لازم است.", new());
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, $"{ServerBase(s)}/license/list");
            req.Headers.Add("X-Paries-Token", tok);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}", new());
            var arr = JsonNode.Parse(raw)?["licenses"]?.AsArray() ?? new JsonArray();
            var list = arr.Select(o => new LicenseRecord(
                o?["deviceId"]?.GetValue<string>() ?? "",
                o?["name"]?.GetValue<string>() ?? "",
                o?["platform"]?.GetValue<string>() ?? "",
                o?["version"]?.GetValue<string>() ?? "",
                o?["locked"]?.GetValue<bool>() == true,
                o?["approved"]?.GetValue<bool>() == true,
                o?["revoked"]?.GetValue<bool>() == true,
                o?["reason"]?.GetValue<string>() ?? "",
                o?["remainingMs"]?.GetValue<long>() ?? 0,
                o?["lastSeenMs"]?.GetValue<long>() ?? 0
            )).ToList();
            return (true, $"{list.Count} دستگاه ثبت شده", list);
        }
        catch (Exception ex) { return (false, ex.Message, new()); }
    }

    public static async Task<(bool Ok, string Message)> SetLicenseAsync(AppSettings s, string deviceId, string action)
    {
        var tok = ConfigStore.GetRelayToken();
        if (string.IsNullOrWhiteSpace(tok)) return (false, "RELAY_TOKEN لازم است.");
        try
        {
            var body = JsonSerializer.Serialize(new { deviceId, action });
            using var req = new HttpRequestMessage(HttpMethod.Post, $"{ServerBase(s)}/license/set") { Content = new StringContent(body, Encoding.UTF8, "application/json") };
            req.Headers.Add("X-Paries-Token", tok);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            return (resp.IsSuccessStatusCode, resp.IsSuccessStatusCode ? $"✓ عملیات «{action}» اعمال شد." : $"HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task<(bool Ok, string Message)> LockAllExistingAsync(AppSettings s)
    {
        var tok = ConfigStore.GetRelayToken();
        if (string.IsNullOrWhiteSpace(tok)) return (false, "RELAY_TOKEN لازم است.");
        try
        {
            var body = JsonSerializer.Serialize(new { lockAllExisting = true, trialHours = 14 });
            using var req = new HttpRequestMessage(HttpMethod.Post, $"{ServerBase(s)}/license/policy") { Content = new StringContent(body, Encoding.UTF8, "application/json") };
            req.Headers.Add("X-Paries-Token", tok);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            return (resp.IsSuccessStatusCode, resp.IsSuccessStatusCode ? "✓ همه کاربران تأییدنشده قبلی قفل شدند." : $"HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task<(bool Ok, List<SupportMessageRecord> List)> FetchInboxAsync(AppSettings s)
    {
        var tok = ConfigStore.GetRelayToken();
        if (string.IsNullOrWhiteSpace(tok)) return (false, new());
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, $"{ServerBase(s)}/support/inbox");
            req.Headers.Add("X-Paries-Token", tok);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (false, new());
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            var arr = JsonNode.Parse(raw)?["messages"]?.AsArray() ?? new JsonArray();
            var list = arr.Select(o => new SupportMessageRecord(
                o?["id"]?.GetValue<string>() ?? "",
                o?["deviceId"]?.GetValue<string>() ?? "",
                o?["name"]?.GetValue<string>() ?? "",
                o?["contact"]?.GetValue<string>() ?? "",
                o?["platform"]?.GetValue<string>() ?? "",
                o?["version"]?.GetValue<string>() ?? "",
                o?["message"]?.GetValue<string>() ?? "",
                o?["sentAtMs"]?.GetValue<long>() ?? 0
            )).ToList();
            return (true, list);
        }
        catch { return (false, new()); }
    }
}
