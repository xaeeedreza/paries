using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace GeminiLive.Core;

/// <summary>
/// Full-spectrum autonomous robot toolkit: web search, HTTP fetch/download, UTF-8 file I/O,
/// silent Python execution, and native Blender bpy scripting/launching.
/// </summary>
public static class AgentTools
{
    private static readonly HttpClient Http = CreateHttp();

    private static HttpClient CreateHttp()
    {
        var handler = new HttpClientHandler
        {
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate,
            AllowAutoRedirect = true,
        };
        var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(30) };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("Mozilla/5.0 (Windows NT 10.0; Win64; x64) PariesAgent/3.0");
        return client;
    }

    public static async Task<(bool Ok, string Text, int Status)> HttpFetchAsync(string url, int maxChars = 6000)
    {
        if (!url.Contains("://")) url = "https://" + url;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https"))
            return (false, "Only http/https URLs are supported.", 0);
        using var resp = await Http.GetAsync(u).ConfigureAwait(false);
        var raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        var ctype = resp.Content.Headers.ContentType?.MediaType ?? "";
        string text = ctype.Contains("html", StringComparison.OrdinalIgnoreCase) ? StripHtml(raw) : raw;
        if (text.Length > maxChars) text = text[..maxChars] + "\n...[truncated]";
        return (resp.IsSuccessStatusCode, text, (int)resp.StatusCode);
    }

    public static async Task<(bool Ok, string Path, long Bytes, string? Error)> DownloadFileAsync(string url, string destPath)
    {
        if (!url.Contains("://")) url = "https://" + url;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https"))
            return (false, destPath, 0, "Only http/https URLs are supported.");
        var expanded = Environment.ExpandEnvironmentVariables(destPath.Trim());
        var dir = Path.GetDirectoryName(expanded);
        if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
        using var resp = await Http.GetAsync(u, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            return (false, expanded, 0, $"HTTP {(int)resp.StatusCode} {resp.ReasonPhrase}");
        await using var src = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false);
        await using var dst = File.Create(expanded);
        await src.CopyToAsync(dst).ConfigureAwait(false);
        long bytes = new FileInfo(expanded).Length;
        return (true, expanded, bytes, null);
    }

    public static async Task<(bool Ok, List<(string Title, string Url, string Snippet)> Results, string? Error)> WebSearchAsync(string query, int maxResults = 6)
    {
        var results = new List<(string Title, string Url, string Snippet)>();
        try
        {
            var url = $"https://lite.duckduckgo.com/lite/?q={Uri.EscapeDataString(query)}";
            using var resp = await Http.GetAsync(url).ConfigureAwait(false);
            var html = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            var matches = Regex.Matches(html, @"<a[^>]+href=""([^""]+)""[^>]*class=['""]result-link['""][^>]*>(.*?)</a>", RegexOptions.IgnoreCase | RegexOptions.Singleline);
            if (matches.Count == 0)
                matches = Regex.Matches(html, @"<a[^>]+class=['""]result-link['""][^>]*href=""([^""]+)""[^>]*>(.*?)</a>", RegexOptions.IgnoreCase | RegexOptions.Singleline);
            var snips = Regex.Matches(html, @"<td[^>]*class=['""]result-snippet['""][^>]*>(.*?)</td>", RegexOptions.IgnoreCase | RegexOptions.Singleline);

            for (int i = 0; i < matches.Count && results.Count < maxResults; i++)
            {
                var href = WebUtility.HtmlDecode(matches[i].Groups[1].Value);
                if (href.StartsWith("//")) href = "https:" + href;
                var uddg = Regex.Match(href, @"uddg=([^&]+)");
                if (uddg.Success) href = Uri.UnescapeDataString(uddg.Groups[1].Value);
                var title = StripHtml(matches[i].Groups[2].Value);
                var snippet = i < snips.Count ? StripHtml(snips[i].Groups[1].Value) : "";
                if (!string.IsNullOrWhiteSpace(title))
                    results.Add((title, href, snippet));
            }
            return (results.Count > 0, results, results.Count > 0 ? null : "No results parsed.");
        }
        catch (Exception ex)
        {
            return (false, results, ex.Message);
        }
    }

    public static string ReadTextFile(string path, int maxChars = 12000)
    {
        var full = Environment.ExpandEnvironmentVariables(path.Trim());
        var txt = File.ReadAllText(full, Encoding.UTF8);
        return txt.Length > maxChars ? txt[..maxChars] + "\n...[truncated]" : txt;
    }

    public static (bool Ok, string Path, int Bytes) WriteTextFile(string path, string content, bool append = false)
    {
        var full = Environment.ExpandEnvironmentVariables(path.Trim());
        var dir = Path.GetDirectoryName(full);
        if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
        if (append) File.AppendAllText(full, content, Encoding.UTF8);
        else File.WriteAllText(full, content, Encoding.UTF8);
        return (true, full, Encoding.UTF8.GetByteCount(content));
    }

    public static List<string> ListDirectory(string path, int maxItems = 80)
    {
        var full = Environment.ExpandEnvironmentVariables(path.Trim());
        var items = new List<string>();
        foreach (var d in Directory.GetDirectories(full).Take(maxItems / 2)) items.Add("[DIR] " + Path.GetFileName(d));
        foreach (var f in Directory.GetFiles(full).Take(maxItems - items.Count))
        {
            var fi = new FileInfo(f);
            items.Add($"{fi.Name} ({fi.Length} B)");
        }
        return items;
    }

    public static Desktop.ShellResult RunPython(string code, int timeoutSec = 30)
    {
        var tmp = Path.Combine(Path.GetTempPath(), $"paries_py_{Guid.NewGuid():N}.py");
        try
        {
            File.WriteAllText(tmp, code, Encoding.UTF8);
            var py = Desktop.WhichOnPath("python.exe") ?? Desktop.WhichOnPath("python") ?? "python";
            return Desktop.RunProcess(py, new[] { tmp }, timeoutSec);
        }
        finally
        {
            try { File.Delete(tmp); } catch { }
        }
    }

    public const int BlenderBridgePort = 9879;

    public sealed record BlenderResult(bool Ok, string Via, string Info, string Stdout, string Stderr, string Error, string[] Objects, string? BlendPath, bool AlreadyRunningNoBridge = false);

    public static async Task<JsonObject?> SendBlenderBridgeAsync(JsonObject payload, int timeoutMs = 90000, int port = BlenderBridgePort)
    {
        try
        {
            using var client = new TcpClient();
            using var cts = new CancellationTokenSource(timeoutMs);
            var connectTask = client.ConnectAsync(IPAddress.Loopback, port, cts.Token).AsTask();
            var done = await Task.WhenAny(connectTask, Task.Delay(700)).ConfigureAwait(false);
            if (done != connectTask || !client.Connected) return null;

            await using var stream = client.GetStream();
            var reqBytes = Encoding.UTF8.GetBytes(payload.ToJsonString() + "\n");
            await stream.WriteAsync(reqBytes, cts.Token).ConfigureAwait(false);
            await stream.FlushAsync(cts.Token).ConfigureAwait(false);

            using var reader = new StreamReader(stream, Encoding.UTF8);
            var line = await reader.ReadLineAsync(cts.Token).ConfigureAwait(false);
            return string.IsNullOrWhiteSpace(line) ? null : JsonNode.Parse(line) as JsonObject;
        }
        catch { return null; }
    }

    public static async Task<JsonObject?> BlenderBridgeOpAsync(string op, JsonObject? extra = null, int timeoutMs = 15000)
    {
        var req = new JsonObject { ["op"] = op };
        if (extra != null)
            foreach (var kv in extra) req[kv.Key] = kv.Value?.DeepClone();
        return await SendBlenderBridgeAsync(req, timeoutMs).ConfigureAwait(false);
    }

    public static Desktop.ShellResult SystemTelemetry() =>
        Desktop.RunPowerShell(
            "$os=Get-CimInstance Win32_OperatingSystem; " +
            "$cpu=(Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average; " +
            "$bat=Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1; " +
            "$d=Get-PSDrive C; " +
            "$b=if($bat){$bat.EstimatedChargeRemaining.ToString()+'%'}else{'AC'}; " +
            "Write-Output (\"CPU=$cpu% | RAM_Free=\"+[math]::Round($os.FreePhysicalMemory/1MB,2)+'/'+" +
            "[math]::Round($os.TotalVisibleMemorySize/1MB,2)+\"GB | DiskC_Free=\"+[math]::Round($d.Free/1GB,1)+\"GB | Power=$b\")",
            8);

    private static string EnsureBlenderBridgeScript()
    {
        var startupDir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            @"Blender Foundation\Blender\3.6\scripts\startup");
        var p = Path.Combine(startupDir, "paries_bridge_autostart.py");
        return File.Exists(p) ? p : "";
    }

    /// <summary>
    /// Live single-window Blender execution:
    /// 1) PREFERRED: executes directly inside the ALREADY-OPEN Blender viewport via 127.0.0.1:9879 (~15-80ms, zero new windows, real objects/traceback!).
    /// 2) GUARD: if Blender is already open WITHOUT bridge listening, refuses to spawn duplicates (focuses existing window instead unless forceNewInstance=true).
    /// 3) Launches ONE bridged Blender window only when zero Blender instances are open (or background headless with --python-exit-code 1!).
    /// </summary>
    public static BlenderResult RunBlenderScript(
        string bpyCode, string? outputBlendPath = null, bool launchGui = true, bool background = false, bool forceNewInstance = false, int timeoutSec = 90)
    {
        var expandedBlend = string.IsNullOrWhiteSpace(outputBlendPath) ? "" : Environment.ExpandEnvironmentVariables(outputBlendPath.Trim());

        // TIER 1: Live bridge (always preferred unless background=true explicitly without GUI!)
        if (!forceNewInstance && !(background && !launchGui))
        {
            var bridgeReq = new JsonObject { ["op"] = "exec", ["code"] = bpyCode, ["save_path"] = expandedBlend };
            var liveResp = SendBlenderBridgeAsync(bridgeReq, timeoutSec * 1000).GetAwaiter().GetResult();
            if (liveResp != null)
            {
                bool ok = liveResp["ok"]?.GetValue<bool>() ?? false;
                var objs = liveResp["objects"] is JsonArray arr ? arr.Select(x => x?.GetValue<string>() ?? "").Where(x => x.Length > 0).ToArray() : Array.Empty<string>();
                string stdout = liveResp["stdout"]?.GetValue<string>() ?? "";
                string stderr = liveResp["stderr"]?.GetValue<string>() ?? "";
                string err = liveResp["error"]?.GetValue<string>() ?? "";
                string fp = liveResp["blend_file"]?.GetValue<string>() ?? "";
                AgentLog.Write("BLENDER_LIVE", $"ok={ok} objs={objs.Length} err={(err.Length > 0 ? err[..Math.Min(120, err.Length)] : "")}");
                return new BlenderResult(ok, "live_bridge", ok ? "Executed LIVE inside open Blender window (no new window)" : "Python error inside live Blender window", stdout, stderr, err, objs, fp.Length > 0 ? fp : null);
            }
        }

        var blender = Desktop.FindBlenderExe();
        if (blender == null)
            return new BlenderResult(false, "missing", "Blender executable not found on system.", "", "", "blender.exe missing", Array.Empty<string>(), null);

        // TIER 2: Single-instance guard — NEVER spawn duplicate Blender GUI windows silently!
        int running = Desktop.RunningCount("blender");
        if (!background && running > 0 && !forceNewInstance)
        {
            var existing = Desktop.FindExistingWindow("blender", blender);
            if (existing != null) Desktop.ForceForeground(new IntPtr(existing.Hwnd));
            return new BlenderResult(
                false,
                "already_running_no_bridge",
                $"Blender is already open ({running} instance(s)) without Paries Live Bridge on port {BlenderBridgePort}. Focused existing window instead of opening a duplicate! Restart Blender once (autostart bridge is now installed) so commands run live inside ONE window.",
                "", "", "BRIDGE_NOT_LISTENING", Array.Empty<string>(), null, AlreadyRunningNoBridge: true);
        }

        var workDir = Path.Combine(ConfigStore.DataDir, "blender_scripts");
        Directory.CreateDirectory(workDir);
        var scriptPath = Path.Combine(workDir, $"scene_{DateTime.Now:yyyyMMdd_HHmmss}.py");
        var blendPath = expandedBlend.Length > 0 ? expandedBlend : Path.Combine(workDir, $"scene_{DateTime.Now:yyyyMMdd_HHmmss}.blend");

        var sb = new StringBuilder();
        sb.AppendLine("import bpy, os, traceback");
        sb.AppendLine(bpyCode);
        if (background)
        {
            var escaped = blendPath.Replace("\\", "\\\\");
            sb.AppendLine($"os.makedirs(os.path.dirname(r\"{escaped}\"), exist_ok=True)");
            sb.AppendLine($"bpy.ops.wm.save_as_mainfile(filepath=r\"{escaped}\")");
            sb.AppendLine($"print('SAVED_BLEND=' + r\"{escaped}\")");
            sb.AppendLine("print('SCENE_OBJECTS=' + ','.join([o.name for o in bpy.data.objects]))");
        }
        File.WriteAllText(scriptPath, sb.ToString(), Encoding.UTF8);

        if (background)
        {
            // CRITICAL: --python-exit-code 1 ensures Blender returns non-zero when bpy raises an exception!
            var res = Desktop.RunProcess(blender, new[] { "--background", "--python-exit-code", "1", "--python", scriptPath }, timeoutSec);
            string[] objs = Array.Empty<string>();
            var om = Regex.Match(res.Stdout ?? "", @"SCENE_OBJECTS=([^\r\n]*)");
            if (om.Success) objs = om.Groups[1].Value.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

            if (res.Ok && launchGui && File.Exists(blendPath) && (running == 0 || forceNewInstance))
            {
                try { Process.Start(new ProcessStartInfo(blender, $"\"{blendPath}\"") { UseShellExecute = true }); }
                catch { }
            }
            return new BlenderResult(
                res.Ok, "headless", res.Ok ? $"Headless Blender OK ({blendPath})" : $"Blender Python error (exit={res.ExitCode})",
                res.Stdout ?? "", res.Stderr ?? "", res.Ok ? "" : (!string.IsNullOrEmpty(res.Stderr) ? res.Stderr : (res.Stdout ?? "")),
                objs, File.Exists(blendPath) ? blendPath : null);
        }
        else
        {
            var bridgePy = EnsureBlenderBridgeScript();
            var psi = new ProcessStartInfo(blender) { UseShellExecute = false };
            psi.ArgumentList.Add("--python");
            psi.ArgumentList.Add(scriptPath);
            Process.Start(psi);
            return new BlenderResult(true, "launched_single_gui", $"Launched single Blender window with {scriptPath} (bridge auto-start: {(bridgePy.Length > 0 ? "installed" : "missing")})", "", "", "", Array.Empty<string>(), null);
        }
    }

    private static string StripHtml(string html)
    {
        if (string.IsNullOrEmpty(html)) return "";
        var s = Regex.Replace(html, @"<(script|style)[^>]*>.*?</\1>", " ", RegexOptions.IgnoreCase | RegexOptions.Singleline);
        s = Regex.Replace(s, @"<[^>]+>", " ");
        s = WebUtility.HtmlDecode(s);
        s = Regex.Replace(s, @"\s+", " ");
        return s.Trim();
    }
}
