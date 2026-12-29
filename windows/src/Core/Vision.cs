using System.Collections.Concurrent;
using System.Net.Http;
using System.Text;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

/// <summary>
/// Vision / multimodal helpers v4.0 (F9/F11 Circuit-Breaker Cooldown):
/// - Serializes parts snapshot once (zero "The node already has a parent." crashes).
/// - 60s per-model cooldown after 503/429/timeout so dead models never stall 37s per click!
/// - Faster 6.5s per-model timeout + 1 jittered retry on primary before fallback.
/// </summary>
public sealed class Vision
{
    public static readonly string[] Models = { "gemini-4-neon", "gemini-4-helium", "gemini-4-hydrogen", "gemini-4-carbon", "gemini-3.8-flash", "gemini-3.5-flash-lite" };
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(18) };
    private static readonly ConcurrentDictionary<string, DateTime> CooldownUntilUtc = new(StringComparer.OrdinalIgnoreCase);
    private readonly Func<string> _key;
    private readonly Func<AppSettings?>? _settings;

    public Vision(Func<string> apiKey, Func<AppSettings?>? settingsProvider = null)
    {
        _key = apiKey;
        _settings = settingsProvider;
    }

    public sealed record Result(string Text, string Model, int ElapsedMs);

    public static void ResetCooldowns() => CooldownUntilUtc.Clear();

    public static bool IsCoolingDown(string model) =>
        CooldownUntilUtc.TryGetValue(model, out var until) && until > DateTime.UtcNow;

    private static void MarkCooldown(string model, int seconds = 60) =>
        CooldownUntilUtc[model] = DateTime.UtcNow.AddSeconds(seconds);

    public async Task<Result> GenerateAsync(string system, IEnumerable<JsonObject> parts, bool json, CancellationToken ct, string[]? modelsOverride = null)
    {
        var s = _settings?.Invoke();
        bool useRelay = s != null && s.UseRelay && !string.IsNullOrWhiteSpace(s.RelayUrl);
        var key = _key();
        if (!useRelay && string.IsNullOrWhiteSpace(key)) throw new InvalidOperationException("Gemini API key or Cloudflare Relay is not configured.");
        var partsSnapshot = parts.Select(p => p.ToJsonString()).ToArray();
        var preferred = s?.GeminiModel;
        var pool = (modelsOverride ?? (string.IsNullOrWhiteSpace(preferred) ? Models : new[] { preferred! }.Concat(Models).Distinct().ToArray())).ToList();

        // Put non-cooling models first; if ALL models are cooling down, still try primary once!
        var active = pool.Where(m => !IsCoolingDown(m)).ToList();
        if (active.Count == 0) active = pool.Take(2).ToList();
        else if (active.Count == 1 && pool.Count > 1 && modelsOverride == null)
        {
            // Keep primary at head with one fast retry if it temporarily blipped
            active.Add(active[0]);
        }

        Exception? last = null;
        for (int idx = 0; idx < active.Count; idx++)
        {
            var model = active[idx];
            var sw = System.Diagnostics.Stopwatch.StartNew();
            using var perModelCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            perModelCts.CancelAfter(TimeSpan.FromMilliseconds(model == "gemini-3.5-flash-lite" ? 7500 : 6500));
            try
            {
                var clonedParts = new JsonArray();
                foreach (var raw in partsSnapshot)
                    clonedParts.Add(JsonNode.Parse(raw));

                var body = new JsonObject
                {
                    ["systemInstruction"] = new JsonObject { ["parts"] = new JsonArray(new JsonObject { ["text"] = system }) },
                    ["contents"] = new JsonArray(new JsonObject { ["role"] = "user", ["parts"] = clonedParts }),
                };
                if (json) body["generationConfig"] = new JsonObject { ["responseMimeType"] = "application/json" };
                var url = useRelay
                    ? $"{s!.RelayUrl.Trim().TrimEnd('/')}/gemini/v1beta/models/{model}:generateContent"
                    : $"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent";
                using var req = new HttpRequestMessage(HttpMethod.Post, url);
                if (useRelay) req.Headers.Add("X-Paries-Token", ConfigStore.GetRelayToken());
                else req.Headers.Add("x-goog-api-key", key);
                req.Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json");
                using var resp = await Http.SendAsync(req, perModelCts.Token).ConfigureAwait(false);
                var txt = await resp.Content.ReadAsStringAsync(perModelCts.Token).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode)
                {
                    int code = (int)resp.StatusCode;
                    AgentLog.Write("VISION", $"FAIL {model} HTTP {code} ({sw.ElapsedMilliseconds}ms): {Trunc(txt, 140)}");
                    last = new HttpRequestException($"{model}: HTTP {code} {Trunc(txt, 160)}");
                    if (code is 503 or 502 or 504 or 429)
                    {
                        if (idx == 0 && modelsOverride == null && model == "gemini-3.5-flash-lite")
                            await Task.Delay(320, ct).ConfigureAwait(false);
                        else
                            MarkCooldown(model, 60);
                        continue;
                    }
                    if (code is 404 or 500 or 400) { MarkCooldown(model, 120); continue; }
                    throw last;
                }
                CooldownUntilUtc.TryRemove(model, out _);
                var root = JsonNode.Parse(txt);
                var sb = new StringBuilder();
                if (root?["candidates"]?[0]?["content"]?["parts"] is JsonArray ps)
                    foreach (var p in ps) if (p?["text"]?.GetValue<string>() is { } t) sb.Append(t);
                AgentLog.Write("VISION", $"OK {model} ({sw.ElapsedMilliseconds}ms) json={json}");
                return new Result(sb.ToString().Trim(), model, (int)sw.ElapsedMilliseconds);
            }
            catch (OperationCanceledException ex) when (!ct.IsCancellationRequested)
            {
                MarkCooldown(model, 60);
                AgentLog.Write("VISION", $"TIMEOUT {model} ({sw.ElapsedMilliseconds}ms) -> cooldown 60s");
                last = new TimeoutException($"{model} timed out after {sw.ElapsedMilliseconds}ms", ex);
            }
            catch (HttpRequestException ex)
            {
                MarkCooldown(model, 45);
                AgentLog.Write("VISION", $"HTTP_ERR {model} ({sw.ElapsedMilliseconds}ms): {ex.Message}");
                last = ex;
            }
        }
        throw last ?? new InvalidOperationException("No vision model available.");
    }

    private static string Trunc(string s, int n) => s.Length <= n ? s : s[..n];

    private static JsonObject Img(string b64, string mime = "image/jpeg") =>
        new() { ["inlineData"] = new JsonObject { ["mimeType"] = mime, ["data"] = b64 } };

    private static string StripFences(string s)
    {
        s = s.Trim();
        if (s.StartsWith("```"))
        {
            var lines = s.Split('\n').ToList();
            lines.RemoveAt(0);
            if (lines.Count > 0 && lines[^1].TrimStart().StartsWith("```")) lines.RemoveAt(lines.Count - 1);
            s = string.Join("\n", lines).Trim();
        }
        return s;
    }

    public sealed record Located(bool Found, int X, int Y, double Confidence, string Label, string Kind, string Reason, string Model, int ElapsedMs);

    public async Task<Located> LocateAsync(string imageB64, string target, string activeWindow = "", CancellationToken ct = default)
    {
        const string sys = "You are a precision Windows desktop UI visual grounder, including dark OpenGL/Vulkan apps like Blender, Telegram, popups, floating menus, and context submenus. " +
            "Match semantically (e.g. 'Mesh menu' matches 'Mesh'; 'Hamburger menu' matches three horizontal lines icon top-left; 'Delete confirmation' matches 'Delete'/'OK'). " +
            "Coordinates are normalized integers: x=0 left edge, x=1000 right edge, y=0 top edge, y=1000 bottom edge. " +
            "Return ONLY JSON: {\"found\":bool,\"x\":int,\"y\":int,\"confidence\":0..1,\"label\":\"short\",\"kind\":\"button|menu|submenu|input|icon\",\"reason\":\"brief reason if not found\"}";
        var prompt = string.IsNullOrWhiteSpace(activeWindow)
            ? $"Find this UI element: {target}"
            : $"Active window: {activeWindow}\nFind this UI element: {target}";
        var r = await GenerateAsync(sys, new[] { new JsonObject { ["text"] = prompt }, Img(imageB64) }, true, ct).ConfigureAwait(false);
        var j = JsonNode.Parse(StripFences(r.Text));
        bool found = j?["found"]?.GetValue<bool>() ?? false;
        int x = SafeInt(j?["x"]), y = SafeInt(j?["y"]);
        double conf = SafeDbl(j?["confidence"]);
        return new Located(
            found,
            Math.Clamp(x, 0, 1000),
            Math.Clamp(y, 0, 1000),
            conf,
            j?["label"]?.GetValue<string>() ?? "",
            j?["kind"]?.GetValue<string>() ?? "button",
            j?["reason"]?.GetValue<string>() ?? "",
            r.Model,
            r.ElapsedMs);
    }

    private static double SafeDbl(JsonNode? n)
    {
        if (n == null) return 0;
        if (n is JsonValue v)
        {
            if (v.TryGetValue<double>(out var d)) return d;
            if (v.TryGetValue<string>(out var s) && double.TryParse(s, System.Globalization.NumberStyles.Any, System.Globalization.CultureInfo.InvariantCulture, out var sd)) return sd;
        }
        return 0;
    }

    private static int SafeInt(JsonNode? n) => (int)Math.Round(SafeDbl(n));

    public async Task<Result> InspectAsync(string imageB64, string question, CancellationToken ct = default)
    {
        const string sys = "You inspect a live Windows desktop screenshot. Be concise and factual; mention visible apps, tabs, dialogs, errors.";
        return await GenerateAsync(sys, new[] { new JsonObject { ["text"] = question }, Img(imageB64) }, false, ct).ConfigureAwait(false);
    }

    public async Task<(Result R, string[] Modalities)> AnalyzeAsync(string prompt, string? imageB64, string imageMime, string? audioB64, string audioMime, CancellationToken ct = default)
    {
        var parts = new List<JsonObject>();
        var mods = new List<string>();
        if (!string.IsNullOrWhiteSpace(prompt)) { parts.Add(new JsonObject { ["text"] = prompt }); mods.Add("text"); }
        else parts.Add(new JsonObject { ["text"] = "Analyze the attached image and audio together. Reply in the user's language." });
        if (!string.IsNullOrEmpty(imageB64)) { parts.Add(Img(imageB64, imageMime)); mods.Add("image"); }
        if (!string.IsNullOrEmpty(audioB64)) { parts.Add(new JsonObject { ["inlineData"] = new JsonObject { ["mimeType"] = audioMime, ["data"] = audioB64 } }); mods.Add("audio"); }
        if (mods.Count == 0) throw new ArgumentException("Provide text, an image, or audio.");
        const string sys = "You are a multimodal Windows assistant. Analyze text, images and audio together; connect what you hear with what you see. Mirror the user's language; be concise.";
        var r = await GenerateAsync(sys, parts, false, ct).ConfigureAwait(false);
        return (r, mods.ToArray());
    }
}
