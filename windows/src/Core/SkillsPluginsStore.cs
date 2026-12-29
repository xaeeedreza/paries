using System.Net.Http;
using System.Text;
using System.Text.Json;

namespace GeminiLive.Core;

public sealed record PariesSkillItem(string Id, string Name, string Prompt, bool Enabled = true);
public sealed record PariesPluginItem(string Id, string Name, string Url, string Method = "POST", string Auth = "", bool Enabled = true);

public sealed class SkillsPluginsBundle
{
    public List<PariesSkillItem> Skills { get; set; } = new();
    public List<PariesPluginItem> Plugins { get; set; } = new();
}

/// <summary>Antigravity / Claude-inspired extensible Skills & Plugins store for Windows Paries Studio v5.1.1.</summary>
public static class SkillsPluginsStore
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(25) };
    private static string StorePath => Path.Combine(ConfigStore.DataDir, "skills_plugins.json");

    private static List<PariesSkillItem> Defaults => new()
    {
        new("builtin_arch", "معمار ارشد کد", "Write complete, runnable, production-grade code with full error handling and zero placeholders.", true),
        new("builtin_glass", "طراحی Harmony Glass UI", "Use luminous azure/cyan/emerald glassmorphism, RTL Persian typography, and responsive animations.", true),
    };

    public static SkillsPluginsBundle Load()
    {
        try
        {
            if (File.Exists(StorePath))
            {
                var b = JsonSerializer.Deserialize<SkillsPluginsBundle>(File.ReadAllText(StorePath));
                if (b != null)
                {
                    if (b.Skills.Count == 0) b.Skills = Defaults;
                    return b;
                }
            }
        }
        catch { }
        return new SkillsPluginsBundle { Skills = Defaults, Plugins = new() };
    }

    public static void Save(SkillsPluginsBundle b)
    {
        try { File.WriteAllText(StorePath, JsonSerializer.Serialize(b, new JsonSerializerOptions { WriteIndented = true })); }
        catch { }
    }

    public static string BuildActiveSkillsPrompt()
    {
        var active = Load().Skills.Where(s => s.Enabled).ToList();
        if (active.Count == 0) return "";
        return "\n[ACTIVE STUDIO SKILLS]\n" + string.Join("\n", active.Select(s => $"- {s.Name}: {s.Prompt}"));
    }

    public static async Task<(bool Ok, string Output)> InvokePluginAsync(PariesPluginItem pl, string payloadJson = "{}")
    {
        try
        {
            using var req = new HttpRequestMessage(pl.Method.Equals("GET", StringComparison.OrdinalIgnoreCase) ? HttpMethod.Get : HttpMethod.Post, pl.Url);
            if (!pl.Method.Equals("GET", StringComparison.OrdinalIgnoreCase))
                req.Content = new StringContent(string.IsNullOrWhiteSpace(payloadJson) ? "{}" : payloadJson, Encoding.UTF8, "application/json");
            if (!string.IsNullOrWhiteSpace(pl.Auth))
            {
                if (pl.Auth.Contains(':'))
                {
                    var parts = pl.Auth.Split(':', 2);
                    req.Headers.TryAddWithoutValidation(parts[0].Trim(), parts[1].Trim());
                }
                else req.Headers.TryAddWithoutValidation("Authorization", $"Bearer {pl.Auth.Trim()}");
            }
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            return (resp.IsSuccessStatusCode, $"HTTP {(int)resp.StatusCode}:\n{(raw.Length > 800 ? raw[..800] : raw)}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }
}
