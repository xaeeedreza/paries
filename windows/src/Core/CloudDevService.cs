using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace GeminiLive.Core;

public sealed record FleetDeviceDto(string DeviceId, string Name, string Platform, string Edition, string Version, string Status, string ActiveAction, long RttMs, long LastSeenMs, string CfColo);

/// <summary>
/// Windows Dev Studio bridge (v5.1.1): Multi-model code generation (Gemini / Claude / OpenAI),
/// direct GitHub REST API (repos, push, release, Actions dispatch), Cloudflare Workers API & KV Fleet Monitor.
/// </summary>
public static class CloudDevService
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(50) };

    private static string StripFence(string src)
    {
        var m = Regex.Match(src, @"```[a-zA-Z0-9#+_-]*\s*\n([\s\S]*?)```");
        return (m.Success ? m.Groups[1].Value : src).Trim();
    }

    private static string StripFenceLive(string src)
    {
        var m = Regex.Match(src, @"```[a-zA-Z0-9#+_-]*\s*\n");
        return m.Success ? src[(m.Index + m.Length)..].Replace("```", "").TrimStart() : src;
    }

    public static async Task<(bool Ok, string CodeOrError, string UsedModel)> GenerateCodeStreamAsync(
        AppSettings s, string language, string model, string prompt, Action<string> onChunk)
    {
        var sys = $"You are an elite software architect (Gemini Code / Claude Code speed). Output COMPLETE, runnable, production-grade {language} code inside ONE clean fenced code block. Zero ellipses or placeholders.{SkillsPluginsStore.BuildActiveSkillsPrompt()}";
        bool useRelay = s.UseRelay && !string.IsNullOrWhiteSpace(s.RelayUrl);
        var relay = s.RelayUrl.Trim().TrimEnd('/');
        string chosen = model;
        if (chosen.StartsWith("claude-", StringComparison.OrdinalIgnoreCase) && !useRelay && string.IsNullOrWhiteSpace(ConfigStore.GetClaudeKey()))
            chosen = string.IsNullOrWhiteSpace(s.GeminiModel) ? "gemini-4-neon" : s.GeminiModel;

        // 1) Claude SSE Stream
        if (chosen.StartsWith("claude-", StringComparison.OrdinalIgnoreCase))
        {
            var key = ConfigStore.GetClaudeKey();
            var url = useRelay ? $"{relay}/claude/v1/messages" : "https://api.anthropic.com/v1/messages";
            var payload = new JsonObject
            {
                ["model"] = chosen,
                ["max_tokens"] = 8192,
                ["stream"] = true,
                ["system"] = sys,
                ["messages"] = new JsonArray { new JsonObject { ["role"] = "user", ["content"] = prompt } }
            };
            using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json") };
            req.Headers.Add("anthropic-version", "2023-06-01");
            if (useRelay) req.Headers.Add("X-Paries-Token", ConfigStore.GetRelayToken());
            if (!string.IsNullOrWhiteSpace(key)) req.Headers.Add("x-api-key", key);
            try
            {
                using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
                if (resp.IsSuccessStatusCode)
                {
                    var acc = new StringBuilder();
                    await using var st = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false);
                    using var sr = new StreamReader(st);
                    while (!sr.EndOfStream)
                    {
                        var line = await sr.ReadLineAsync().ConfigureAwait(false);
                        if (string.IsNullOrEmpty(line) || !line.StartsWith("data:", StringComparison.Ordinal)) continue;
                        var data = line[5..].Trim();
                        if (data == "[DONE]") break;
                        try
                        {
                            var j = JsonNode.Parse(data);
                            if (j?["type"]?.GetValue<string>() == "content_block_delta")
                            {
                                var dt = j["delta"]?["text"]?.GetValue<string>();
                                if (!string.IsNullOrEmpty(dt)) { acc.Append(dt); onChunk(StripFenceLive(acc.ToString())); }
                            }
                        }
                        catch { }
                    }
                    if (acc.Length > 0) return (true, StripFence(acc.ToString()), chosen);
                }
            }
            catch { }
        }

        // 2) OpenAI SSE Stream
        if (chosen.StartsWith("gpt-", StringComparison.OrdinalIgnoreCase))
        {
            var key = ConfigStore.GetOpenAiKey();
            if (useRelay || !string.IsNullOrWhiteSpace(key))
            {
                var url = useRelay ? $"{relay}/openai/v1/chat/completions" : "https://api.openai.com/v1/chat/completions";
                var payload = new JsonObject
                {
                    ["model"] = chosen,
                    ["stream"] = true,
                    ["messages"] = new JsonArray
                    {
                        new JsonObject { ["role"] = "system", ["content"] = sys },
                        new JsonObject { ["role"] = "user", ["content"] = prompt }
                    }
                };
                using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json") };
                if (useRelay) req.Headers.Add("X-Paries-Token", ConfigStore.GetRelayToken());
                else req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", key);
                try
                {
                    using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
                    if (resp.IsSuccessStatusCode)
                    {
                        var acc = new StringBuilder();
                        await using var st = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false);
                        using var sr = new StreamReader(st);
                        while (!sr.EndOfStream)
                        {
                            var line = await sr.ReadLineAsync().ConfigureAwait(false);
                            if (string.IsNullOrEmpty(line) || !line.StartsWith("data:", StringComparison.Ordinal)) continue;
                            var data = line[5..].Trim();
                            if (data == "[DONE]") break;
                            try
                            {
                                var dt = JsonNode.Parse(data)?["choices"]?[0]?["delta"]?["content"]?.GetValue<string>();
                                if (!string.IsNullOrEmpty(dt)) { acc.Append(dt); onChunk(StripFenceLive(acc.ToString())); }
                            }
                            catch { }
                        }
                        if (acc.Length > 0) return (true, StripFence(acc.ToString()), chosen);
                    }
                }
                catch { }
            }
        }

        // 3) Gemini SSE Stream (Helium / Neon / Carbon / Hydrogen / 3.8 Flash / 3.1 Pro!)
        var gKey = ConfigStore.GetApiKey();
        if (!useRelay && string.IsNullOrWhiteSpace(gKey))
            return (false, "کلید Gemini یا Cloudflare Relay تنظیم نشده است.", model);
        var cands = new[] { chosen.StartsWith("gemini-", StringComparison.OrdinalIgnoreCase) ? chosen : "gemini-4-neon",
            "gemini-4-helium", "gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.5-flash" }.Distinct();
        string lastErr = "تولید کد ناموفق بود.";
        foreach (var cand in cands)
        {
            var url = useRelay
                ? $"{relay}/gemini/v1beta/models/{cand}:streamGenerateContent?alt=sse"
                : $"https://generativelanguage.googleapis.com/v1beta/models/{cand}:streamGenerateContent?alt=sse";
            var payload = new JsonObject
            {
                ["system_instruction"] = new JsonObject { ["parts"] = new JsonArray { new JsonObject { ["text"] = sys } } },
                ["contents"] = new JsonArray { new JsonObject { ["parts"] = new JsonArray { new JsonObject { ["text"] = prompt } } } }
            };
            using var req = new HttpRequestMessage(HttpMethod.Post, url) { Content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json") };
            req.Headers.Add(useRelay ? "X-Paries-Token" : "x-goog-api-key", useRelay ? ConfigStore.GetRelayToken() : gKey);
            try
            {
                using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode)
                {
                    var errBody = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                    lastErr = $"HTTP {(int)resp.StatusCode} ({cand}): {(errBody.Length > 140 ? errBody[..140] : errBody)}";
                    continue;
                }
                var acc = new StringBuilder();
                await using var st = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false);
                using var sr = new StreamReader(st);
                while (!sr.EndOfStream)
                {
                    var line = await sr.ReadLineAsync().ConfigureAwait(false);
                    if (string.IsNullOrEmpty(line) || !line.StartsWith("data:", StringComparison.Ordinal)) continue;
                    var data = line[5..].Trim();
                    if (data == "[DONE]" || data.Length == 0) continue;
                    try
                    {
                        var parts = JsonNode.Parse(data)?["candidates"]?[0]?["content"]?["parts"]?.AsArray();
                        if (parts == null) continue;
                        foreach (var p in parts)
                        {
                            var t = p?["text"]?.GetValue<string>();
                            if (!string.IsNullOrEmpty(t)) { acc.Append(t); onChunk(StripFenceLive(acc.ToString())); }
                        }
                    }
                    catch { }
                }
                if (acc.Length > 0) return (true, StripFence(acc.ToString()), cand);
            }
            catch (Exception ex) { lastErr = $"{cand}: {ex.Message}"; }
        }
        return (false, lastErr, model);
    }

    public static Task<(bool Ok, string CodeOrError, string UsedModel)> GenerateCodeAsync(AppSettings s, string language, string model, string prompt) =>
        GenerateCodeStreamAsync(s, language, model, prompt, _ => { });

    private static HttpRequestMessage GhReq(HttpMethod m, string url, string token)
    {
        var req = new HttpRequestMessage(m, url);
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token.Trim());
        req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));
        req.Headers.UserAgent.Add(new ProductInfoHeaderValue("PariesStudio", "5.1.1"));
        req.Headers.Add("X-GitHub-Api-Version", "2022-11-28");
        return req;
    }

    public static async Task<(bool Ok, string Text)> ListGitHubReposAsync(string token)
    {
        if (string.IsNullOrWhiteSpace(token)) return (false, "توکن GitHub خالی است.");
        try
        {
            using var req = GhReq(HttpMethod.Get, "https://api.github.com/user/repos?sort=updated&per_page=20", token);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}: {(raw.Length > 150 ? raw[..150] : raw)}");
            var arr = JsonNode.Parse(raw)?.AsArray() ?? new JsonArray();
            return (true, string.Join("\n", arr.Select(o => $"{o?["full_name"]} ({o?["default_branch"]})")));
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task<(bool Ok, string Text)> PushGitHubFileAsync(string token, string owner, string repo, string path, string content, string message, string branch = "main")
    {
        if (string.IsNullOrWhiteSpace(token) || string.IsNullOrWhiteSpace(owner) || string.IsNullOrWhiteSpace(repo))
            return (false, "توکن، owner و repo لازم است.");
        var cleanPath = path.Trim().Trim('/');
        var apiUrl = $"https://api.github.com/repos/{owner.Trim()}/{repo.Trim()}/contents/{cleanPath}";
        try
        {
            string? sha = null;
            using (var getReq = GhReq(HttpMethod.Get, $"{apiUrl}?ref={branch}", token))
            using (var gr = await Http.SendAsync(getReq).ConfigureAwait(false))
            {
                if (gr.IsSuccessStatusCode) sha = JsonNode.Parse(await gr.Content.ReadAsStringAsync().ConfigureAwait(false))?["sha"]?.GetValue<string>();
            }
            var body = new JsonObject
            {
                ["message"] = string.IsNullOrWhiteSpace(message) ? $"feat: update {cleanPath} from Paries Windows Studio" : message,
                ["content"] = Convert.ToBase64String(Encoding.UTF8.GetBytes(content)),
                ["branch"] = branch
            };
            if (!string.IsNullOrEmpty(sha)) body["sha"] = sha;
            using var putReq = GhReq(HttpMethod.Put, apiUrl, token);
            putReq.Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json");
            using var pr = await Http.SendAsync(putReq).ConfigureAwait(false);
            var raw = await pr.Content.ReadAsStringAsync().ConfigureAwait(false);
            if (!pr.IsSuccessStatusCode) return (false, $"Push HTTP {(int)pr.StatusCode}: {(raw.Length > 180 ? raw[..180] : raw)}");
            var url = JsonNode.Parse(raw)?["content"]?["html_url"]?.GetValue<string>() ?? "";
            return (true, $"✓ فایل روی GitHub پوش شد:\n{url}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task<(bool Ok, string Text)> TriggerWorkflowAsync(string token, string owner, string repo, string wf = "ci-release.yml", string refName = "main")
    {
        try
        {
            using var req = GhReq(HttpMethod.Post, $"https://api.github.com/repos/{owner.Trim()}/{repo.Trim()}/actions/workflows/{wf}/dispatches", token);
            req.Content = new StringContent(JsonSerializer.Serialize(new { @ref = refName }), Encoding.UTF8, "application/json");
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            return (resp.IsSuccessStatusCode, resp.IsSuccessStatusCode ? $"✓ ورکفلو {wf} اجرا شد!" : $"HTTP {(int)resp.StatusCode}");
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task<(bool Ok, string Text)> ListCloudflareWorkersAsync(string token, string accountId)
    {
        if (string.IsNullOrWhiteSpace(token) || string.IsNullOrWhiteSpace(accountId)) return (false, "توکن و Account ID کلودفلر لازم است.");
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, $"https://api.cloudflare.com/client/v4/accounts/{accountId.Trim()}/workers/scripts");
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token.Trim());
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (false, $"CF HTTP {(int)resp.StatusCode}");
            var arr = JsonNode.Parse(raw)?["result"]?.AsArray() ?? new JsonArray();
            return (true, $"ورکرهای فعال ({arr.Count}): " + string.Join(", ", arr.Select(o => o?["id"]?.GetValue<string>())));
        }
        catch (Exception ex) { return (false, ex.Message); }
    }

    public static async Task SendFleetHeartbeatAsync(AppSettings s, bool isOwner, string status, string action)
    {
        var tok = ConfigStore.GetRelayToken();
        if (!s.UseRelay || string.IsNullOrWhiteSpace(s.RelayUrl) || string.IsNullOrWhiteSpace(tok)) return;
        try
        {
            var body = JsonSerializer.Serialize(new
            {
                deviceId = PariesLicenseClient.GetDeviceId(),
                name = Environment.MachineName,
                platform = $"Windows {Environment.OSVersion.Version.Major}",
                edition = isOwner ? "owner" : "user",
                version = "5.1.1",
                status,
                activeAction = action.Length > 100 ? action[..100] : action,
                batteryPct = -1,
                rttMs = 0
            });
            using var req = new HttpRequestMessage(HttpMethod.Post, $"{PariesLicenseClient.ServerBase(s)}/fleet/heartbeat") { Content = new StringContent(body, Encoding.UTF8, "application/json") };
            req.Headers.Add("X-Paries-Token", tok);
            using var _ = await Http.SendAsync(req).ConfigureAwait(false);
        }
        catch { }
    }

    public static async Task<(bool Ok, string Message, List<FleetDeviceDto> List)> FetchFleetAsync(AppSettings s)
    {
        var tok = ConfigStore.GetRelayToken();
        if (string.IsNullOrWhiteSpace(tok)) return (false, "RELAY_TOKEN در تنظیمات لازم است.", new());
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, $"{PariesLicenseClient.ServerBase(s)}/fleet/devices");
            req.Headers.Add("X-Paries-Token", tok);
            using var resp = await Http.SendAsync(req).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (false, $"HTTP {(int)resp.StatusCode}", new());
            var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            var arr = JsonNode.Parse(raw)?["devices"]?.AsArray() ?? new JsonArray();
            var list = arr.Select(o => new FleetDeviceDto(
                o?["deviceId"]?.GetValue<string>() ?? "",
                o?["name"]?.GetValue<string>() ?? "",
                o?["platform"]?.GetValue<string>() ?? "",
                o?["edition"]?.GetValue<string>() ?? "user",
                o?["version"]?.GetValue<string>() ?? "",
                o?["status"]?.GetValue<string>() ?? "",
                o?["activeAction"]?.GetValue<string>() ?? "",
                o?["rttMs"]?.GetValue<long>() ?? 0,
                o?["lastSeenMs"]?.GetValue<long>() ?? 0,
                o?["cfColo"]?.GetValue<string>() ?? "?"
            )).ToList();
            return (true, $"{list.Count} دستگاه ثبت شده", list);
        }
        catch (Exception ex) { return (false, ex.Message, new()); }
    }
}
