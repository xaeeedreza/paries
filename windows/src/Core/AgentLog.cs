using System.Text;

namespace GeminiLive.Core;

/// <summary>Thread-safe rotating diagnostic log at %LOCALAPPDATA%\GeminiVoiceAgent\native_agent.log (never logs API keys).</summary>
public static class AgentLog
{
    private static readonly object Lock = new();
    private const long MaxBytes = 2 * 1024 * 1024;
    public static string LogPath => Path.Combine(ConfigStore.DataDir, "native_agent.log");

    public static void Write(string tag, string message)
    {
        try
        {
            var clean = (message ?? "").Replace('\r', ' ').Replace('\n', ' ');
            if (clean.Length > 1200) clean = clean[..1200] + "...";
            var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{tag}] {clean}{Environment.NewLine}";
            lock (Lock)
            {
                var p = LogPath;
                if (File.Exists(p) && new FileInfo(p).Length > MaxBytes)
                {
                    var bak = p + ".bak";
                    File.Move(p, bak, true);
                }
                File.AppendAllText(p, line, Encoding.UTF8);
            }
        }
        catch { }
    }
}
