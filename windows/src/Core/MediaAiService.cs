using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

/// <summary>
/// Dual-provider (Gemini + OpenAI ChatGPT) multimodal media analysis, code/file helper,
/// image generation, and video generation service for Paries v4.1.
/// </summary>
public static class MediaAiService
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(90) };

    public sealed record MediaResult(bool Ok, string Text, string Provider, string? SavedPath = null, string? Error = null);

    public static string GeneratedDir
    {
        get
        {
            var dir = Path.Combine(ScreenRecorder.RecordingsDir, "generated");
            Directory.CreateDirectory(dir);
            return dir;
        }
    }

    public static bool IsTextOrCodeFile(string pathOrName)
    {
        var ext = Path.GetExtension(pathOrName).ToLowerInvariant();
        return ext is ".txt" or ".md" or ".cs" or ".py" or ".js" or ".ts" or ".tsx" or ".jsx" or ".json"
            or ".xml" or ".html" or ".css" or ".sql" or ".sh" or ".ps1" or ".yaml" or ".yml" or ".csv" or ".log" or ".kt" or ".swift";
    }

    public static string GuessMime(string path) => Path.GetExtension(path).ToLowerInvariant() switch
    {
        ".jpg" or ".jpeg" => "image/jpeg",
        ".png" => "image/png",
        ".webp" => "image/webp",
        ".gif" => "image/gif",
        ".mp4" => "video/mp4",
        ".mov" => "video/quicktime",
        ".webm" => "video/webm",
        ".mkv" => "video/x-matroska",
        ".mp3" => "audio/mpeg",
        ".wav" => "audio/wav",
        ".m4a" => "audio/mp4",
        ".ogg" => "audio/ogg",
        ".pdf" => "application/pdf",
        _ when IsTextOrCodeFile(path) => "text/plain",
        _ => "application/octet-stream",
    };

    public static async Task<MediaResult> AskOpenAiAsync(string prompt, string? imgB64 = null, string? imgMime = null, string? fileText = null, string model = "gpt-4o-mini", CancellationToken ct = default)
    {
        var key = ConfigStore.GetOpenAiKey();
        if (string.IsNullOrWhiteSpace(key))
            return new MediaResult(false, "", "ChatGPT", Error: "کلید OpenAI وارد نشده است (از تب تنظیمات ذخیره کنید).");

        var content = new JsonArray();
        var fullPrompt = string.IsNullOrEmpty(fileText)
            ? prompt
            : $"Attached file:\n```\n{(fileText.Length > 28000 ? fileText[..28000] : fileText)}\n```\n\n{prompt}";
        content.Add(new JsonObject { ["type"] = "text", ["text"] = string.IsNullOrWhiteSpace(fullPrompt) ? "این محتوا را دقیق فارسی توضیح بده." : fullPrompt });
        if (!string.IsNullOrEmpty(imgB64) && !string.IsNullOrEmpty(imgMime) && imgMime.StartsWith("image/", StringComparison.OrdinalIgnoreCase))
        {
            content.Add(new JsonObject
            {
                ["type"] = "image_url",
                ["image_url"] = new JsonObject { ["url"] = $"data:{imgMime};base64,{imgB64}" }
            });
        }

        var payload = new JsonObject
        {
            ["model"] = model,
            ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = content } }
        };
        using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.openai.com/v1/chat/completions")
        {
            Content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json")
        };
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", key);
        using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
        var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            return new MediaResult(false, "", "ChatGPT", Error: $"OpenAI HTTP {(int)resp.StatusCode}: {(raw.Length > 240 ? raw[..240] : raw)}");
        var txt = JsonNode.Parse(raw)?["choices"]?[0]?["message"]?["content"]?.GetValue<string>() ?? "";
        return new MediaResult(true, txt, $"ChatGPT · {model}");
    }

    public static async Task<MediaResult> AskClaudeAsync(AppSettings? settings, string prompt, string? imgB64 = null, string? imgMime = null, string? fileText = null, string model = "claude-sonnet-4-5", CancellationToken ct = default)
    {
        bool useRelay = settings != null && settings.UseRelay && !string.IsNullOrWhiteSpace(settings.RelayUrl);
        var key = ConfigStore.GetClaudeKey();
        if (!useRelay && string.IsNullOrWhiteSpace(key))
            return new MediaResult(false, "", "Claude", Error: "کلید Claude (sk-ant-...) یا Cloudflare Relay وارد نشده است.");

        var content = new JsonArray();
        var skills = SkillsPluginsStore.BuildActiveSkillsPrompt();
        var fullPrompt = string.IsNullOrEmpty(fileText)
            ? prompt
            : $"Attached file:\n```\n{(fileText.Length > 30000 ? fileText[..30000] : fileText)}\n```\n\n{prompt}";
        if (!string.IsNullOrEmpty(imgB64) && !string.IsNullOrEmpty(imgMime) && imgMime.StartsWith("image/", StringComparison.OrdinalIgnoreCase))
        {
            content.Add(new JsonObject
            {
                ["type"] = "image",
                ["source"] = new JsonObject { ["type"] = "base64", ["media_type"] = imgMime, ["data"] = imgB64 }
            });
        }
        content.Add(new JsonObject { ["type"] = "text", ["text"] = (string.IsNullOrWhiteSpace(fullPrompt) ? "این محتوا را دقیق فارسی توضیح بده." : fullPrompt) + skills });

        var payload = new JsonObject
        {
            ["model"] = string.IsNullOrWhiteSpace(model) ? "claude-sonnet-4-5" : model,
            ["max_tokens"] = 4096,
            ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = content } }
        };
        var url = useRelay ? $"{settings!.RelayUrl.Trim().TrimEnd('/')}/claude/v1/messages" : "https://api.anthropic.com/v1/messages";
        using var req = new HttpRequestMessage(HttpMethod.Post, url)
        {
            Content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json")
        };
        req.Headers.Add("anthropic-version", "2023-06-01");
        if (useRelay) req.Headers.Add("X-Paries-Token", ConfigStore.GetRelayToken());
        if (!string.IsNullOrWhiteSpace(key)) req.Headers.Add("x-api-key", key);
        using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
        var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            return new MediaResult(false, "", "Claude", Error: $"Claude HTTP {(int)resp.StatusCode}: {(raw.Length > 240 ? raw[..240] : raw)}");
        var arr = JsonNode.Parse(raw)?["content"]?.AsArray();
        var txt = arr == null ? "" : string.Join("\n", arr.Where(x => x?["type"]?.GetValue<string>() == "text").Select(x => x?["text"]?.GetValue<string>()));
        return new MediaResult(true, txt, $"Claude · {model}");
    }

    public static async Task<MediaResult> AnalyzeMediaAsync(string prompt, string? filePath, string provider = "auto", AppSettings? settings = null, byte[]? rawBytes = null, string? rawMime = null, CancellationToken ct = default)
    {
        byte[]? bytes = rawBytes;
        string? mime = rawMime, fileText = null;
        if (bytes == null && !string.IsNullOrWhiteSpace(filePath) && File.Exists(filePath))
        {
            mime = GuessMime(filePath);
            if (IsTextOrCodeFile(filePath)) fileText = await File.ReadAllTextAsync(filePath, ct).ConfigureAwait(false);
            else bytes = await File.ReadAllBytesAsync(filePath, ct).ConfigureAwait(false);
            if (bytes != null && bytes.Length > 18 * 1024 * 1024)
                return new MediaResult(false, "", provider, Error: $"حجم فایل زیاد است ({bytes.Length / (1024 * 1024)}MB > 18MB).");
        }

        bool useRelay = settings != null && settings.UseRelay && !string.IsNullOrWhiteSpace(settings.RelayUrl);
        var gemKey = ConfigStore.GetApiKey();
        var oaiKey = ConfigStore.GetOpenAiKey();
        var claudeKey = ConfigStore.GetClaudeKey();
        if (provider == "claude" && (claudeKey.Length > 0 || useRelay))
            return await AskClaudeAsync(settings, prompt, bytes != null ? Convert.ToBase64String(bytes) : null, mime, fileText, settings?.ClaudeModel ?? "claude-sonnet-4-5", ct).ConfigureAwait(false);

        // Native audio/video/camera frames ALWAYS route directly to Gemini multimodal (NOT STT text!)
        bool isNativeAudioOrVideo = mime != null && (mime.StartsWith("audio/", StringComparison.OrdinalIgnoreCase) || mime.StartsWith("video/", StringComparison.OrdinalIgnoreCase));
        if (!isNativeAudioOrVideo)
        {
            bool wantsOpenAi = (provider == "openai" && oaiKey.Length > 0) || (provider == "auto" && !useRelay && gemKey.Length == 0 && oaiKey.Length > 0);
            if (wantsOpenAi && (mime == null || mime.StartsWith("image/") || fileText != null))
                return await AskOpenAiAsync(prompt, bytes != null ? Convert.ToBase64String(bytes) : null, mime, fileText, "gpt-4o-mini", ct).ConfigureAwait(false);
        }

        if (!useRelay && string.IsNullOrWhiteSpace(gemKey))
            return new MediaResult(false, "", "Gemini", Error: "کلید Gemini یا Cloudflare Relay تنظیم نشده است.");

        var parts = new JsonArray();
        if (fileText != null)
            parts.Add(new JsonObject { ["text"] = $"File ({Path.GetFileName(filePath)}):\n```\n{(fileText.Length > 32000 ? fileText[..32000] : fileText)}\n```" });
        else if (bytes != null && mime != null)
            parts.Add(new JsonObject { ["inlineData"] = new JsonObject { ["mimeType"] = mime, ["data"] = Convert.ToBase64String(bytes) } });
        parts.Add(new JsonObject { ["text"] = string.IsNullOrWhiteSpace(prompt) ? "این صدا/تصویر/فایل را مستقیماً درک و دقیق به فارسی تحلیل کن." : prompt });

        var body = new JsonObject { ["contents"] = new JsonArray { new JsonObject { ["parts"] = parts } } };
        var pref = string.IsNullOrWhiteSpace(settings?.GeminiModel) ? "gemini-4-neon" : settings!.GeminiModel;
        string lastErr = "";
        foreach (var model in new[] { pref, "gemini-4-helium", "gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.5-flash" }.Distinct())
        {
            var url = useRelay
                ? $"{settings!.RelayUrl.Trim().TrimEnd('/')}/gemini/v1beta/models/{model}:generateContent"
                : $"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent";
            using var req = new HttpRequestMessage(HttpMethod.Post, url)
            {
                Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json")
            };
            req.Headers.Add(useRelay ? "X-Paries-Token" : "x-goog-api-key", useRelay ? ConfigStore.GetRelayToken() : gemKey);
            try
            {
                using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
                var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode) { lastErr = $"HTTP {(int)resp.StatusCode} ({model}): {(raw.Length > 180 ? raw[..180] : raw)}"; continue; }
                var txt = ExtractGeminiText(raw);
                if (!string.IsNullOrWhiteSpace(txt)) return new MediaResult(true, txt, $"Gemini · {model}");
            }
            catch (Exception ex) { lastErr = $"{model}: {ex.Message}"; }
        }
        if (provider == "auto" && oaiKey.Length > 0 && (mime == null || mime.StartsWith("image/") || fileText != null))
            return await AskOpenAiAsync(prompt, bytes != null ? Convert.ToBase64String(bytes) : null, mime, fileText, "gpt-4o-mini", ct).ConfigureAwait(false);
        return new MediaResult(false, "", "Gemini", Error: lastErr);
    }

    public static async Task<MediaResult> GenerateImageAsync(string prompt, string provider = "auto", string? destPath = null, CancellationToken ct = default)
    {
        var gemKey = ConfigStore.GetApiKey();
        var oaiKey = ConfigStore.GetOpenAiKey();
        var outPath = string.IsNullOrWhiteSpace(destPath)
            ? Path.Combine(GeneratedDir, $"paries_img_{DateTime.Now:yyyyMMdd_HHmmss}.png")
            : destPath;

        if (oaiKey.Length > 0 && (provider == "openai" || gemKey.Length == 0))
            return await GenImageOpenAiAsync(oaiKey, prompt, outPath, ct).ConfigureAwait(false);

        if (gemKey.Length > 0)
        {
            var gr = await GenImageGeminiAsync(gemKey, prompt, outPath, ct).ConfigureAwait(false);
            if (gr.Ok || provider == "gemini" || oaiKey.Length == 0) return gr;
            return await GenImageOpenAiAsync(oaiKey, prompt, outPath, ct).ConfigureAwait(false);
        }
        return new MediaResult(false, "", provider, Error: "برای تولید عکس، کلید Gemini یا OpenAI لازم است.");
    }

    private static async Task<MediaResult> GenImageGeminiAsync(string key, string prompt, string outPath, CancellationToken ct)
    {
        var body = new JsonObject
        {
            ["contents"] = new JsonArray { new JsonObject { ["parts"] = new JsonArray { new JsonObject { ["text"] = prompt } } } },
            ["generationConfig"] = new JsonObject { ["responseModalities"] = new JsonArray("IMAGE", "TEXT") }
        };
        string lastErr = "";
        foreach (var model in new[] { "gemini-3.1-flash-lite-image", "gemini-2.5-flash-image" })
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, $"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent")
            {
                Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json")
            };
            req.Headers.Add("x-goog-api-key", key);
            try
            {
                using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
                var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode) { lastErr = $"HTTP {(int)resp.StatusCode} ({model}): {(raw.Length > 180 ? raw[..180] : raw)}"; continue; }
                var parts = JsonNode.Parse(raw)?["candidates"]?[0]?["content"]?["parts"]?.AsArray();
                if (parts == null) continue;
                foreach (var p in parts)
                {
                    var id = p?["inlineData"] ?? p?["inline_data"];
                    var b64 = id?["data"]?.GetValue<string>();
                    if (!string.IsNullOrEmpty(b64))
                    {
                        Directory.CreateDirectory(Path.GetDirectoryName(outPath)!);
                        await File.WriteAllBytesAsync(outPath, Convert.FromBase64String(b64), ct).ConfigureAwait(false);
                        return new MediaResult(true, $"تصویر ساخته و ذخیره شد: {outPath}", $"Gemini · {model}", outPath);
                    }
                }
            }
            catch (Exception ex) { lastErr = $"{model}: {ex.Message}"; }
        }
        return new MediaResult(false, "", "Gemini", Error: lastErr);
    }

    private static async Task<MediaResult> GenImageOpenAiAsync(string key, string prompt, string outPath, CancellationToken ct)
    {
        string lastErr = "";
        foreach (var model in new[] { "gpt-image-2.5-flare", "gpt-image-2", "gpt-image-1" })
        {
            var body = new JsonObject { ["model"] = model, ["prompt"] = prompt, ["size"] = "1024x1024" };
            using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.openai.com/v1/images/generations")
            {
                Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json")
            };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", key);
            try
            {
                using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
                var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode) { lastErr = $"OpenAI Image HTTP {(int)resp.StatusCode} ({model}): {(raw.Length > 180 ? raw[..180] : raw)}"; continue; }
                var b64 = JsonNode.Parse(raw)?["data"]?[0]?["b64_json"]?.GetValue<string>();
                if (string.IsNullOrEmpty(b64)) { lastErr = "پاسخ تصویر بدون داده خام بود."; continue; }
                Directory.CreateDirectory(Path.GetDirectoryName(outPath)!);
                await File.WriteAllBytesAsync(outPath, Convert.FromBase64String(b64), ct).ConfigureAwait(false);
                return new MediaResult(true, $"تصویر با ChatGPT ({model}) ساخته و ذخیره شد: {outPath}", $"ChatGPT · {model}", outPath);
            }
            catch (Exception ex) { lastErr = $"{model}: {ex.Message}"; }
        }
        return new MediaResult(false, "", "ChatGPT", Error: lastErr);
    }

    public static async Task<MediaResult> GenerateVideoAsync(string prompt, CancellationToken ct = default)
    {
        var gemKey = ConfigStore.GetApiKey();
        if (string.IsNullOrWhiteSpace(gemKey))
            return new MediaResult(false, "", "Gemini Video", Error: "برای تولید ویدیو کلید Gemini فعال لازم است.");
        var body = new JsonObject
        {
            ["contents"] = new JsonArray { new JsonObject { ["parts"] = new JsonArray { new JsonObject { ["text"] = prompt } } } },
            ["generationConfig"] = new JsonObject { ["responseModalities"] = new JsonArray("VIDEO") }
        };
        using var req = new HttpRequestMessage(HttpMethod.Post, "https://generativelanguage.googleapis.com/v1beta/models/gemini-omni-1.2-flash:generateContent")
        {
            Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json")
        };
        req.Headers.Add("x-goog-api-key", gemKey);
        using var resp = await Http.SendAsync(req, ct).ConfigureAwait(false);
        var raw = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            return new MediaResult(false, "", "Gemini Video", Error: $"HTTP {(int)resp.StatusCode}: {(raw.Length > 240 ? raw[..240] : raw)}");
        return new MediaResult(true, raw.Length > 300 ? raw[..300] : raw, "Gemini · gemini-omni-1.2-flash");
    }

    private static string ExtractGeminiText(string raw)
    {
        try
        {
            var parts = JsonNode.Parse(raw)?["candidates"]?[0]?["content"]?["parts"]?.AsArray();
            if (parts == null) return "";
            return string.Join("\n", parts.Select(p => p?["text"]?.GetValue<string>()).Where(s => !string.IsNullOrEmpty(s)));
        }
        catch { return ""; }
    }
}
