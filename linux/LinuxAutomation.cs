using System.Diagnostics;
using System.Text.Json;

namespace Paries.Linux;

public sealed record LinuxEnvInfo(string SessionType, string Desktop, string AvailableTools);

public sealed class LinuxVault
{
    public string GeminiKey { get; set; } = "";
    public string OpenAiKey { get; set; } = "";
    public string ClaudeKey { get; set; } = "";
    public string RelayUrl { get; set; } = "";
    public string RelayToken { get; set; } = "";
    public bool UseRelay { get; set; } = false;
    public string VoiceEngine { get; set; } = "dual"; // dual | gemini | openai
    public string AiProvider { get; set; } = "auto";  // auto | gemini | claude | openai
    public string Voice { get; set; } = "Puck";

    private static string FilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".config", "paries", "vault.json");

    public static LinuxVault Load()
    {
        try
        {
            if (File.Exists(FilePath))
                return JsonSerializer.Deserialize<LinuxVault>(File.ReadAllText(FilePath)) ?? new();
        }
        catch { }
        return new()
        {
            GeminiKey = Environment.GetEnvironmentVariable("GEMINI_API_KEY") ?? "",
            OpenAiKey = Environment.GetEnvironmentVariable("OPENAI_API_KEY") ?? "",
            ClaudeKey = Environment.GetEnvironmentVariable("ANTHROPIC_API_KEY") ?? "",
            RelayToken = Environment.GetEnvironmentVariable("PARIES_RELAY_TOKEN") ?? "",
        };
    }

    public void Save()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(FilePath)!);
        File.WriteAllText(FilePath, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
        try
        {
            if (OperatingSystem.IsLinux()) File.SetUnixFileMode(FilePath, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        }
        catch { }
    }
}

public static class LinuxAutomation
{
    public static bool HasCmd(string cmd)
    {
        var r = Run("which", new[] { cmd }, 3);
        return r.Ok && !string.IsNullOrWhiteSpace(r.Stdout);
    }

    public static LinuxEnvInfo DetectEnvironment()
    {
        var st = Environment.GetEnvironmentVariable("XDG_SESSION_TYPE") ?? "unknown";
        var de = Environment.GetEnvironmentVariable("XDG_CURRENT_DESKTOP") ?? "unknown";
        var tools = new[] { "xdotool", "ydotool", "wmctrl", "scrot", "grim", "ffmpeg", "xclip", "wl-paste", "notify-send", "xdg-open" }
            .Where(HasCmd);
        return new LinuxEnvInfo(st, de, string.Join(", ", tools));
    }

    public static string BuildHardwareProfile()
    {
        var env = DetectEnvironment();
        var cams = Directory.Exists("/dev")
            ? Directory.GetFiles("/dev", "video*").Select(Path.GetFileName).ToArray()
            : Array.Empty<string>();
        var mem = File.Exists("/proc/meminfo")
            ? File.ReadLines("/proc/meminfo").FirstOrDefault(l => l.StartsWith("MemAvailable:"))?.Trim() ?? ""
            : "";
        var uid = Run("id", new[] { "-u" }, 2);
        bool isRoot = uid.Ok && uid.Stdout.Trim() == "0";
        return $"[LINUX HARDWARE] session={env.SessionType} desktop={env.Desktop} cpus={Environment.ProcessorCount} {mem} cameras=[{string.Join(",", cams)}] isRoot={isRoot} tools=[{env.AvailableTools}]";
    }

    public static (bool Ok, int Code, string Stdout, string Stderr) Run(string file, IEnumerable<string> args, int timeoutSec = 15)
    {
        try
        {
            var psi = new ProcessStartInfo(file)
            {
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
            };
            foreach (var a in args) psi.ArgumentList.Add(a);
            using var p = Process.Start(psi)!;
            var so = p.StandardOutput.ReadToEndAsync();
            var se = p.StandardError.ReadToEndAsync();
            if (!p.WaitForExit(timeoutSec * 1000)) { try { p.Kill(true); } catch { } return (false, -1, "", "timeout"); }
            Task.WaitAll(new Task[] { so, se }, 1500);
            return (p.ExitCode == 0, p.ExitCode, so.Result.Trim(), se.Result.Trim());
        }
        catch (Exception ex) { return (false, -1, "", ex.Message); }
    }

    public static (bool Ok, string Info) OpenOrFocusApp(string name)
    {
        if (HasCmd("wmctrl"))
        {
            var f = Run("wmctrl", new[] { "-a", name }, 4);
            if (f.Ok) return (true, $"Focused existing window: {name}");
        }
        var r = Run("xdg-open", new[] { name }, 5);
        if (!r.Ok && HasCmd("sh")) r = Run("sh", new[] { "-c", $"nohup {name} >/dev/null 2>&1 &" }, 5);
        return (r.Ok, r.Ok ? $"Launched {name}" : r.Stderr);
    }

    public static (bool Ok, string Info) HoldMouse(int x, int y, int durationMs)
    {
        if (HasCmd("xdotool"))
        {
            Run("xdotool", new[] { "mousemove", x.ToString(), y.ToString(), "mousedown", "1" }, 4);
            Thread.Sleep(Math.Clamp(durationMs, 100, 30000));
            var up = Run("xdotool", new[] { "mouseup", "1" }, 4);
            return (up.Ok, $"Held ({x},{y}) for {durationMs}ms via xdotool");
        }
        return (false, "Install xdotool (X11) or ydotool (Wayland) for mouse hold automation.");
    }

    public static (bool Ok, string PathOrErr) TakeScreenshot()
    {
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Videos", "Paries");
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, $"shot_{DateTime.Now:yyyyMMdd_HHmmss}.png");
        if (HasCmd("grim")) { var r = Run("grim", new[] { path }, 8); return (r.Ok, r.Ok ? path : r.Stderr); }
        if (HasCmd("scrot")) { var r = Run("scrot", new[] { path }, 8); return (r.Ok, r.Ok ? path : r.Stderr); }
        if (HasCmd("gnome-screenshot")) { var r = Run("gnome-screenshot", new[] { "-f", path }, 8); return (r.Ok, r.Ok ? path : r.Stderr); }
        return (false, "Install scrot (X11) or grim (Wayland).");
    }

    public static (bool Ok, string PathOrErr) CaptureWebcam()
    {
        if (!HasCmd("ffmpeg") || !File.Exists("/dev/video0"))
            return (false, "Requires ffmpeg + /dev/video0 webcam.");
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Videos", "Paries");
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, $"cam_{DateTime.Now:yyyyMMdd_HHmmss}.jpg");
        var r = Run("ffmpeg", new[] { "-y", "-f", "v4l2", "-i", "/dev/video0", "-frames:v", "1", "-q:v", "5", path }, 10);
        return (r.Ok && File.Exists(path), r.Ok ? path : r.Stderr);
    }

    public static string SaveGeneratedFile(string filename, string content)
    {
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Documents", "Paries");
        Directory.CreateDirectory(dir);
        var safe = Path.GetFileName(filename);
        if (string.IsNullOrWhiteSpace(safe)) safe = "paries_output.txt";
        var path = Path.Combine(dir, safe);
        File.WriteAllText(path, content);
        return path;
    }
}
