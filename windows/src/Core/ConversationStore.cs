using System.Text.Json;

namespace GeminiLive.Core;

public sealed class ConvMsgDto
{
    public string Role { get; set; } = "user";
    public string Text { get; set; } = "";
    public long TsMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public sealed class ConversationThreadDto
{
    public string Id { get; set; } = "";
    public string Title { get; set; } = "گفت‌وگو";
    public string Scope { get; set; } = "home"; // home | studio
    public List<ConvMsgDto> Messages { get; set; } = new();
    public string Code { get; set; } = "";
    public string CodeLang { get; set; } = "HTML/CSS/JS";
    public long UpdatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

/// <summary>Multi-conversation thread persistence for Windows Home & Studio (v5.2.0).</summary>
public static class ConversationStore
{
    private static readonly object LockObj = new();
    private static string FilePath => Path.Combine(ConfigStore.DataDir, "conversations_v52.json");

    public static List<ConversationThreadDto> LoadAll()
    {
        lock (LockObj)
        {
            try
            {
                if (File.Exists(FilePath))
                {
                    var list = JsonSerializer.Deserialize<List<ConversationThreadDto>>(File.ReadAllText(FilePath));
                    if (list is { Count: > 0 })
                    {
                        EnsureDefaults(list);
                        return list;
                    }
                }
            }
            catch { }
            var fresh = new List<ConversationThreadDto>();
            EnsureDefaults(fresh);
            return fresh;
        }
    }

    private static void EnsureDefaults(List<ConversationThreadDto> list)
    {
        if (!list.Any(x => x.Scope == "home"))
            list.Add(new ConversationThreadDto { Id = "home_default", Title = "گفت‌وگوی اصلی", Scope = "home" });
        if (!list.Any(x => x.Scope == "studio"))
            list.Add(new ConversationThreadDto { Id = "studio_default", Title = "استودیو اصلی", Scope = "studio" });
    }

    public static void SaveAll(List<ConversationThreadDto> list)
    {
        lock (LockObj)
        {
            try
            {
                File.WriteAllText(FilePath, JsonSerializer.Serialize(list.Take(60).ToList(), new JsonSerializerOptions { WriteIndented = false }));
            }
            catch { }
        }
    }

    public static ConversationThreadDto Create(string scope)
    {
        var all = LoadAll();
        int n = all.Count(x => x.Scope == scope) + 1;
        var t = new ConversationThreadDto
        {
            Id = $"{scope}_{Guid.NewGuid():N}"[..16],
            Title = scope == "studio" ? $"استودیو #{n}" : $"گفت‌وگو #{n}",
            Scope = scope,
        };
        all.Insert(0, t);
        SaveAll(all);
        return t;
    }

    public static void AppendMessage(string threadId, string role, string text)
    {
        if (string.IsNullOrWhiteSpace(text) || string.IsNullOrWhiteSpace(threadId)) return;
        var all = LoadAll();
        var t = all.FirstOrDefault(x => x.Id == threadId);
        if (t == null) return;
        if (t.Messages.Count > 0 && t.Messages[^1].Role == role && role != "sys" &&
            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - t.Messages[^1].TsMs < 10_000)
        {
            t.Messages[^1].Text += text;
            t.Messages[^1].TsMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        }
        else
        {
            t.Messages.Add(new ConvMsgDto { Role = role, Text = text });
        }
        if (t.Messages.Count == 1 && role == "user")
            t.Title = text.Trim().Length > 24 ? text.Trim()[..24] : text.Trim();
        if (t.Messages.Count > 120) t.Messages = t.Messages.TakeLast(120).ToList();
        t.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        SaveAll(all);
    }

    public static void UpdateCode(string threadId, string code, string lang)
    {
        var all = LoadAll();
        var t = all.FirstOrDefault(x => x.Id == threadId);
        if (t == null) return;
        t.Code = code;
        t.CodeLang = lang;
        t.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        SaveAll(all);
    }

    public static string BuildContextSummary(string threadId)
    {
        var t = LoadAll().FirstOrDefault(x => x.Id == threadId);
        if (t == null || t.Messages.Count == 0) return "";
        return $"[ACTIVE CONVERSATION: {t.Title}]\n" +
               string.Join("\n", t.Messages.TakeLast(12).Select(m => $"{m.Role}: {(m.Text.Length > 260 ? m.Text[..260] : m.Text)}"));
    }
}
