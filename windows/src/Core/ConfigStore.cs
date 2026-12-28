using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace GeminiLive.Core;

public sealed class AppSettings
{
    public string Theme { get; set; } = "harmony";
    public string Voice { get; set; } = "Puck";
    public string ThinkingLevel { get; set; } = "minimal";
    public bool ExplainMode { get; set; } = false;      // false = Action-Only (fast, no chatter)
    public bool InstantMode { get; set; } = true;       // mid-sentence speculative command execution
    public bool LiveDictation { get; set; } = false;    // stream spoken words directly into active app
    public bool FastVad { get; set; } = true;           // 150ms silence detection
    public bool SafeMode { get; set; } = false;         // user requested full auto-approve for personal app (toggleable in UI)
    public bool ShareScreen { get; set; } = true;
    public double ScreenFps { get; set; } = 0.5;
    public bool AmbientOn { get; set; } = false;
    public bool PinTopmost { get; set; } = false;
    public bool SpeakerMuted { get; set; } = false;
    public bool ShowFloatingOrb { get; set; } = true;
    public bool KeepAliveInBackground { get; set; } = true;
    public double OrbOpacity { get; set; } = 0.94;
    public string AiProvider { get; set; } = "auto"; // auto | gemini | openai
    public string VoiceEngine { get; set; } = "dual"; // dual | gemini | openai
    public bool UseRelay { get; set; } = false;
    public string RelayUrl { get; set; } = "";
}

/// <summary>DPAPI-encrypted API key vault (compatible with %LOCALAPPDATA%\GeminiVoiceAgent\config.dpapi) + app settings.</summary>
public static class ConfigStore
{
    public static string DataDir
    {
        get
        {
            var baseDir = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            var dir = Path.Combine(baseDir, "GeminiVoiceAgent");
            Directory.CreateDirectory(dir);
            return dir;
        }
    }

    private static string KeyFile => Path.Combine(DataDir, "config.dpapi");
    private static string SettingsFile => Path.Combine(DataDir, "native_settings.json");

    private static Dictionary<string, JsonElement> ReadDpapiDict()
    {
        try
        {
            if (!File.Exists(KeyFile)) return new();
            var enc = File.ReadAllBytes(KeyFile);
            var raw = ProtectedData.Unprotect(enc, null, DataProtectionScope.CurrentUser);
            return JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(raw) ?? new();
        }
        catch { return new(); }
    }

    private static void WriteDpapiDict(Dictionary<string, object> dict)
    {
        var raw = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(dict));
        var enc = ProtectedData.Protect(raw, null, DataProtectionScope.CurrentUser);
        File.WriteAllBytes(KeyFile, enc);
    }

    public static string GetApiKey()
    {
        var d = ReadDpapiDict();
        if (d.TryGetValue("gemini_api_key", out var el) && el.ValueKind == JsonValueKind.String)
        {
            var s = (el.GetString() ?? "").Trim();
            if (s.Length > 0) return s;
        }
        return (Environment.GetEnvironmentVariable("GEMINI_API_KEY") ?? "").Trim();
    }

    public static (bool Configured, string Source, string Masked) GetKeyStatus()
    {
        var d = ReadDpapiDict();
        string saved = d.TryGetValue("gemini_api_key", out var el) && el.ValueKind == JsonValueKind.String ? (el.GetString() ?? "").Trim() : "";
        string env = (Environment.GetEnvironmentVariable("GEMINI_API_KEY") ?? "").Trim();
        if (saved.Length > 0) return (true, "DPAPI Vault", Mask(saved));
        if (env.Length > 0) return (true, "Environment", Mask(env));
        return (false, "None", "");
    }

    public static string Mask(string k)
    {
        k = k.Trim();
        if (k.Length == 0) return "";
        return k.Length <= 8 ? new string('•', k.Length) : $"{k[..4]}••••••••{k[^4..]}";
    }

    public static void SaveApiKey(string key)
    {
        var clean = key.Trim();
        if (clean.Length < 12 || clean.Any(char.IsWhiteSpace)) throw new ArgumentException("فرمت کلید API نامعتبر است.");
        var existing = ReadDpapiDict().ToDictionary(kv => kv.Key, kv => (object)kv.Value);
        existing["gemini_api_key"] = clean;
        WriteDpapiDict(existing);
    }

    public static void ClearApiKey()
    {
        var existing = ReadDpapiDict().ToDictionary(kv => kv.Key, kv => (object)kv.Value);
        if (existing.Remove("gemini_api_key"))
        {
            if (existing.Count > 0) WriteDpapiDict(existing);
            else if (File.Exists(KeyFile)) File.Delete(KeyFile);
        }
    }

    public static string GetOpenAiKey()
    {
        var d = ReadDpapiDict();
        if (d.TryGetValue("openai_api_key", out var el) && el.ValueKind == JsonValueKind.String)
        {
            var s = (el.GetString() ?? "").Trim();
            if (s.Length > 0) return s;
        }
        return (Environment.GetEnvironmentVariable("OPENAI_API_KEY") ?? "").Trim();
    }

    public static (bool Configured, string Source, string Masked) GetOpenAiKeyStatus()
    {
        var d = ReadDpapiDict();
        string saved = d.TryGetValue("openai_api_key", out var el) && el.ValueKind == JsonValueKind.String ? (el.GetString() ?? "").Trim() : "";
        string env = (Environment.GetEnvironmentVariable("OPENAI_API_KEY") ?? "").Trim();
        if (saved.Length > 0) return (true, "DPAPI Vault", Mask(saved));
        if (env.Length > 0) return (true, "Environment", Mask(env));
        return (false, "None", "");
    }

    public static void SaveOpenAiKey(string key)
    {
        var clean = key.Trim();
        if (clean.Length < 15 || clean.Any(char.IsWhiteSpace)) throw new ArgumentException("فرمت کلید OpenAI نامعتبر است (معمولاً با sk- شروع می‌شود).");
        var existing = ReadDpapiDict().ToDictionary(kv => kv.Key, kv => (object)kv.Value);
        existing["openai_api_key"] = clean;
        WriteDpapiDict(existing);
    }

    public static void ClearOpenAiKey()
    {
        var existing = ReadDpapiDict().ToDictionary(kv => kv.Key, kv => (object)kv.Value);
        if (existing.Remove("openai_api_key"))
        {
            if (existing.Count > 0) WriteDpapiDict(existing);
            else if (File.Exists(KeyFile)) File.Delete(KeyFile);
        }
    }

    public static async Task<(bool Ok, string Message)> TestOpenAiKeyAsync(string? candidate = null)
    {
        var key = string.IsNullOrWhiteSpace(candidate) ? GetOpenAiKey() : candidate.Trim();
        if (string.IsNullOrWhiteSpace(key)) return (false, "کلید OpenAI وارد نشده است.");
        var sw = System.Diagnostics.Stopwatch.StartNew();
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        using var req = new HttpRequestMessage(HttpMethod.Get, "https://api.openai.com/v1/models");
        req.Headers.Add("Authorization", $"Bearer {key}");
        using var resp = await http.SendAsync(req).ConfigureAwait(false);
        var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode} ({sw.ElapsedMilliseconds}ms)");
        int count = 0;
        try { count = JsonDocument.Parse(body).RootElement.GetProperty("data").GetArrayLength(); } catch { }
        return (true, $"ChatGPT متصل ({sw.ElapsedMilliseconds}ms) · {count} مدل فعال ✓");
    }

    public static string GetRelayToken()
    {
        var d = ReadDpapiDict();
        if (d.TryGetValue("relay_token", out var el) && el.ValueKind == JsonValueKind.String)
            return (el.GetString() ?? "").Trim();
        return (Environment.GetEnvironmentVariable("PARIES_RELAY_TOKEN") ?? "").Trim();
    }

    public static void SaveRelayToken(string token)
    {
        var existing = ReadDpapiDict().ToDictionary(kv => kv.Key, kv => (object)kv.Value);
        existing["relay_token"] = token.Trim();
        WriteDpapiDict(existing);
    }

    public static async Task<(bool Ok, string Message)> TestRelayAsync(string relayUrl)
    {
        var baseUrl = relayUrl.Trim().TrimEnd('/');
        if (!baseUrl.StartsWith("https://", StringComparison.OrdinalIgnoreCase) && !baseUrl.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
            return (false, "آدرس Cloudflare Worker باید با https:// شروع شود.");
        var sw = System.Diagnostics.Stopwatch.StartNew();
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(12) };
        using var resp = await http.GetAsync($"{baseUrl}/health").ConfigureAwait(false);
        var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) return (false, $"Relay HTTP {(int)resp.StatusCode}");
        using var doc = JsonDocument.Parse(body);
        int g = doc.RootElement.TryGetProperty("geminiKeyCount", out var ge) ? ge.GetInt32() : 0;
        bool o = doc.RootElement.TryGetProperty("openaiConfigured", out var oe) && oe.GetBoolean();
        return (true, $"Relay متصل ({sw.ElapsedMilliseconds}ms) · Gemini: {g} کلید · OpenAI: {(o ? "✓" : "✗")}");
    }

    public static async Task<(bool Ok, string Message)> TestApiKeyAsync(string? candidate = null)
    {
        var key = string.IsNullOrWhiteSpace(candidate) ? GetApiKey() : candidate.Trim();
        if (string.IsNullOrWhiteSpace(key)) return (false, "کلید API وارد نشده است.");
        var sw = System.Diagnostics.Stopwatch.StartNew();
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        using var req = new HttpRequestMessage(HttpMethod.Get, "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100");
        req.Headers.Add("x-goog-api-key", key);
        using var resp = await http.SendAsync(req).ConfigureAwait(false);
        var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}");
        bool hasLive = body.Contains("gemini-4-live", StringComparison.OrdinalIgnoreCase);
        return (true, $"متصل ({sw.ElapsedMilliseconds}ms) · Gemini 4 Live: {(hasLive ? "✓" : "✗")}");
    }

    public static AppSettings LoadSettings()
    {
        try
        {
            if (File.Exists(SettingsFile))
                return JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(SettingsFile)) ?? new AppSettings();
        }
        catch { }
        return new AppSettings();
    }

    public static void SaveSettings(AppSettings s)
    {
        try { File.WriteAllText(SettingsFile, JsonSerializer.Serialize(s, new JsonSerializerOptions { WriteIndented = true })); }
        catch { }
    }
}
