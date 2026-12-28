using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;

namespace GeminiLive.Core;

/// <summary>
/// Pro screen recording & screenshot capture utility for Paries v4.0.
/// Uses ffmpeg (gdigrab -> H.264 MP4) when available; otherwise captures timestamped PNG/MJPEG frames to a session folder cleanly!
/// </summary>
public sealed class ScreenRecorder : IDisposable
{
    private Process? _ffmpeg;
    private CancellationTokenSource? _fallbackCts;
    private string? _activeOutput;
    private DateTime _startedUtc;
    private int _fallbackFrames;

    public bool IsRecording => _ffmpeg != null || _fallbackCts != null;
    public string? ActivePath => _activeOutput;
    public TimeSpan Elapsed => IsRecording ? DateTime.UtcNow - _startedUtc : TimeSpan.Zero;

    public static string RecordingsDir
    {
        get
        {
            var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyVideos), "Paries");
            Directory.CreateDirectory(dir);
            return dir;
        }
    }

    public (bool Ok, string Mode, string OutputPath, string? Error) Start(int fps = 15)
    {
        if (IsRecording) return (false, "busy", _activeOutput ?? "", "Recording already active.");
        _startedUtc = DateTime.UtcNow;
        var stamp = DateTime.Now.ToString("yyyyMMdd_HHmmss");
        var ff = Desktop.WhichOnPath("ffmpeg.exe") ?? Desktop.WhichOnPath("ffmpeg");
        if (ff != null)
        {
            var mp4 = Path.Combine(RecordingsDir, $"paries_{stamp}.mp4");
            try
            {
                var psi = new ProcessStartInfo(ff)
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardInput = true,
                    RedirectStandardError = true,
                };
                foreach (var a in new[] { "-y", "-f", "gdigrab", "-framerate", Math.Clamp(fps, 5, 30).ToString(), "-i", "desktop", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", mp4 })
                    psi.ArgumentList.Add(a);
                _ffmpeg = Process.Start(psi);
                _activeOutput = mp4;
                AgentLog.Write("REC", $"Started ffmpeg MP4 -> {mp4}");
                return (true, "ffmpeg_mp4", mp4, null);
            }
            catch (Exception ex)
            {
                _ffmpeg = null;
                AgentLog.Write("REC", $"ffmpeg failed, falling back: {ex.Message}");
            }
        }

        // Zero-dependency fallback: capture crisp JPG sequence folder at 2 FPS
        var folder = Path.Combine(RecordingsDir, $"paries_frames_{stamp}");
        Directory.CreateDirectory(folder);
        _activeOutput = folder;
        _fallbackFrames = 0;
        _fallbackCts = new CancellationTokenSource();
        var ct = _fallbackCts.Token;
        _ = Task.Run(async () =>
        {
            while (!ct.IsCancellationRequested)
            {
                try
                {
                    var shot = Desktop.CaptureJpeg(1280, 72);
                    var n = Interlocked.Increment(ref _fallbackFrames);
                    File.WriteAllBytes(Path.Combine(folder, $"frame_{n:D5}.jpg"), shot.Jpeg);
                }
                catch { }
                try { await Task.Delay(500, ct).ConfigureAwait(false); } catch { break; }
            }
        });
        AgentLog.Write("REC", $"Started JPG fallback sequence -> {folder}");
        return (true, "jpg_sequence", folder, null);
    }

    public (bool Ok, string OutputPath, string Summary) Stop()
    {
        if (!IsRecording) return (false, "", "Not recording.");
        var outPath = _activeOutput ?? "";
        var secs = (int)Math.Max(1, Elapsed.TotalSeconds);
        if (_ffmpeg != null)
        {
            var p = _ffmpeg;
            _ffmpeg = null;
            try
            {
                p.StandardInput.WriteLine("q");
                p.StandardInput.Flush();
                if (!p.WaitForExit(4000)) p.Kill(true);
            }
            catch { try { p.Kill(true); } catch { } }
            finally { p.Dispose(); }
            _activeOutput = null;
            long bytes = File.Exists(outPath) ? new FileInfo(outPath).Length : 0;
            AgentLog.Write("REC", $"Stopped MP4 ({secs}s, {bytes} bytes): {outPath}");
            return (File.Exists(outPath), outPath, $"MP4 saved ({secs}s, {bytes / 1024} KB)");
        }

        _fallbackCts?.Cancel();
        _fallbackCts?.Dispose();
        _fallbackCts = null;
        _activeOutput = null;
        AgentLog.Write("REC", $"Stopped JPG sequence ({secs}s, {_fallbackFrames} frames): {outPath}");
        return (true, outPath, $"Frames saved ({_fallbackFrames} frames, {secs}s)");
    }

    public static string SaveScreenshot()
    {
        var path = Path.Combine(RecordingsDir, $"shot_{DateTime.Now:yyyyMMdd_HHmmss}.jpg");
        var shot = Desktop.CaptureJpeg(0, 88);
        File.WriteAllBytes(path, shot.Jpeg);
        return path;
    }

    public void Dispose()
    {
        if (IsRecording) Stop();
    }
}
