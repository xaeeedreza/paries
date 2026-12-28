using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Text;
using System.Text.Json.Nodes;
using System.Windows.Automation;
using Microsoft.Win32;

namespace GeminiLive.Core;

public sealed class EmergencyStopException : Exception
{
    public EmergencyStopException(string msg) : base(msg) { }
}

/// <summary>Thread-safe emergency stop flag with top-left-corner failsafe.</summary>
public sealed class StopGate
{
    private volatile bool _stopped;
    private string _reason = "";
    public event Action<string>? Triggered;

    public bool IsStopped => _stopped;
    public string Reason => _reason;

    public void Trigger(string reason)
    {
        if (_stopped) return;
        _reason = reason;
        _stopped = true;
        try { Triggered?.Invoke(reason); } catch { }
    }

    public void Reset() { _stopped = false; _reason = ""; }

    public void Check(bool corner = true)
    {
        if (_stopped) throw new EmergencyStopException($"Emergency stop active ({_reason}).");
        if (corner)
        {
            Native.GetCursorPos(out var p);
            if (p.X <= 2 && p.Y <= 2)
            {
                Trigger("top_left_corner_failsafe");
                throw new EmergencyStopException("Emergency stop: cursor in top-left corner.");
            }
        }
    }
}

public sealed record WindowInfo(long Hwnd, string Title, string Process, int Pid, bool Minimized, int Left, int Top, int Width, int Height);

/// <summary>Native Windows desktop control: mouse, keyboard, windows, clipboard, capture, shells, UI Automation.</summary>
public static class Desktop
{
    private static readonly Dictionary<string, ushort> Vk = BuildVk();
    private static readonly HashSet<ushort> Extended = new() { 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x5C, 0x5D, 0xA3, 0xA5 };

    public static IntPtr OwnWindow { get; set; } = IntPtr.Zero;
    private static IntPtr _lastExternal = IntPtr.Zero;
    private static Native.WinEventProc? _hookProc;
    private static IntPtr _hook = IntPtr.Zero;

    public static bool EnableDpiAwareness()
    {
        try { return Native.SetProcessDpiAwarenessContext(new IntPtr(-4)); } catch { return false; }
    }

    private static Dictionary<string, ushort> BuildVk()
    {
        var d = new Dictionary<string, ushort>(StringComparer.OrdinalIgnoreCase)
        {
            ["backspace"] = 0x08, ["tab"] = 0x09, ["enter"] = 0x0D, ["return"] = 0x0D, ["shift"] = 0x10,
            ["ctrl"] = 0x11, ["control"] = 0x11, ["alt"] = 0x12, ["pause"] = 0x13, ["capslock"] = 0x14,
            ["esc"] = 0x1B, ["escape"] = 0x1B, ["space"] = 0x20, ["pageup"] = 0x21, ["pgup"] = 0x21,
            ["pagedown"] = 0x22, ["pgdn"] = 0x22, ["end"] = 0x23, ["home"] = 0x24, ["left"] = 0x25,
            ["up"] = 0x26, ["right"] = 0x27, ["down"] = 0x28, ["printscreen"] = 0x2C, ["insert"] = 0x2D,
            ["delete"] = 0x2E, ["del"] = 0x2E, ["win"] = 0x5B, ["windows"] = 0x5B, ["meta"] = 0x5B,
            ["super"] = 0x5B, ["apps"] = 0x5D, ["menu"] = 0x5D, ["volumemute"] = 0xAD, ["volumedown"] = 0xAE,
            ["volumeup"] = 0xAF, ["playpause"] = 0xB3, ["play"] = 0xB3, ["pause_media"] = 0xB3, ["stop"] = 0xB2,
            ["nexttrack"] = 0xB0, ["next"] = 0xB0, ["prevtrack"] = 0xB1, ["prev"] = 0xB1, ["previous"] = 0xB1,
            ["lctrl"] = 0xA2, ["rctrl"] = 0xA3, ["lshift"] = 0xA0, ["rshift"] = 0xA1, ["lalt"] = 0xA4, ["ralt"] = 0xA5,
            ["numpad."] = 0x6E, ["numpad+"] = 0x6B, ["numpad-"] = 0x6D, ["numpad*"] = 0x6A, ["numpad/"] = 0x6F, ["numpadenter"] = 0x0D,
            ["plus"] = 0xBB, ["="] = 0xBB, ["equal"] = 0xBB, ["equals"] = 0xBB,
            ["minus"] = 0xBD, ["-"] = 0xBD, ["dash"] = 0xBD, ["underscore"] = 0xBD,
            [","] = 0xBC, ["comma"] = 0xBC, ["."] = 0xBE, ["period"] = 0xBE, ["dot"] = 0xBE,
            ["/"] = 0xBF, ["slash"] = 0xBF, [";"] = 0xBA, ["semicolon"] = 0xBA,
            ["'"] = 0xDE, ["quote"] = 0xDE, ["["] = 0xDB, ["bracketleft"] = 0xDB,
            ["]"] = 0xDD, ["bracketright"] = 0xDD, ["\\"] = 0xDC, ["backslash"] = 0xDC,
            ["`"] = 0xC0, ["grave"] = 0xC0, ["tilde"] = 0xC0,
        };
        for (int i = 1; i <= 24; i++) d[$"f{i}"] = (ushort)(0x6F + i);
        for (int i = 0; i <= 9; i++) d[$"numpad{i}"] = (ushort)(0x60 + i);
        for (char c = 'a'; c <= 'z'; c++) d[c.ToString()] = (ushort)char.ToUpperInvariant(c);
        for (char c = '0'; c <= '9'; c++) d[c.ToString()] = (ushort)c;
        return d;
    }

    // ------------------------------------------------------------------ screen

    public static (int W, int H) ScreenSize() => (Native.GetSystemMetrics(Native.SM_CXSCREEN), Native.GetSystemMetrics(Native.SM_CYSCREEN));
    public static (int X, int Y) CursorPos() { Native.GetCursorPos(out var p); return (p.X, p.Y); }
    public static bool IsAdmin() { try { return Native.IsUserAnAdmin(); } catch { return false; } }

    /// <summary>Normalized 0..1000 (or raw pixel) -> clamped screen pixel; avoids self-tripping the corner failsafe.</summary>
    public static (int X, int Y) ResolveCoords(double x, double y, bool normalized = true)
    {
        var (w, h) = ScreenSize();
        int px, py;
        if (normalized)
        {
            px = (int)Math.Round(Math.Clamp(x, 0, 1000) / 1000.0 * (w - 1));
            py = (int)Math.Round(Math.Clamp(y, 0, 1000) / 1000.0 * (h - 1));
        }
        else { px = (int)Math.Round(x); py = (int)Math.Round(y); }
        px = Math.Clamp(px, 0, w - 1);
        py = Math.Clamp(py, 0, h - 1);
        if (px <= 2 && py <= 2) { px = 3; py = 3; }
        return (px, py);
    }

    public sealed record Shot(byte[] Jpeg, string Base64, int Width, int Height, int EncW, int EncH);

    /// <summary>Ultra-fast 64x36 grayscale frame signature (&lt;15ms, zero network) for instant step verification and static-frame gating.</summary>
    public static byte[] CaptureGraySignature()
    {
        var (w, h) = ScreenSize();
        const int gw = 64, gh = 36;
        using var full = new Bitmap(w, h, PixelFormat.Format24bppRgb);
        using (var g = Graphics.FromImage(full))
            g.CopyFromScreen(0, 0, 0, 0, new Size(w, h), CopyPixelOperation.SourceCopy);
        using var tiny = new Bitmap(gw, gh, PixelFormat.Format24bppRgb);
        using (var g2 = Graphics.FromImage(tiny))
        {
            g2.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.Low;
            g2.DrawImage(full, 0, 0, gw, gh);
        }
        var data = new byte[gw * gh];
        var bd = tiny.LockBits(new Rectangle(0, 0, gw, gh), ImageLockMode.ReadOnly, PixelFormat.Format24bppRgb);
        try
        {
            var row = new byte[Math.Abs(bd.Stride)];
            for (int y = 0; y < gh; y++)
            {
                System.Runtime.InteropServices.Marshal.Copy(bd.Scan0 + y * bd.Stride, row, 0, row.Length);
                for (int x = 0; x < gw; x++)
                    data[y * gw + x] = (byte)((row[x * 3] + row[x * 3 + 1] * 2 + row[x * 3 + 2]) >> 2);
            }
        }
        finally { tiny.UnlockBits(bd); }
        return data;
    }

    /// <summary>Mean absolute pixel difference percentage (0..100%) between two grayscale signatures.</summary>
    public static double DiffPercent(byte[]? a, byte[]? b)
    {
        if (a == null || b == null || a.Length != b.Length || a.Length == 0) return 100.0;
        long sum = 0;
        for (int i = 0; i < a.Length; i++) sum += Math.Abs(a[i] - b[i]);
        return Math.Round((sum / (double)(a.Length * 255)) * 100.0, 2);
    }

    public static string? FindBlenderExe()
    {
        var list = FindInstalledExe(@"C:\Program Files\Blender Foundation", "blender.exe");
        var hit = list.FirstOrDefault(p => Path.IsPathRooted(p) && File.Exists(p));
        return hit ?? WhichOnPath("blender.exe");
    }

    public static Shot CaptureJpeg(int maxWidth = 1024, long quality = 65, (int X, int Y)? marker = null)
    {
        var (w, h) = ScreenSize();
        using var bmp = new Bitmap(w, h, PixelFormat.Format24bppRgb);
        using (var g = Graphics.FromImage(bmp))
            g.CopyFromScreen(0, 0, 0, 0, new Size(w, h), CopyPixelOperation.SourceCopy);
        if (marker is { } m)
        {
            using var g = Graphics.FromImage(bmp);
            using var pen = new Pen(Color.FromArgb(0, 240, 255), 4);
            int r = Math.Max(12, w / 90);
            g.DrawEllipse(pen, m.X - r, m.Y - r, r * 2, r * 2);
            g.FillEllipse(Brushes.Red, m.X - 4, m.Y - 4, 8, 8);
        }
        Bitmap send = bmp;
        Bitmap? scaled = null;
        if (maxWidth > 0 && w > maxWidth)
        {
            int nh = Math.Max(1, (int)(h * (maxWidth / (double)w)));
            scaled = new Bitmap(maxWidth, nh, PixelFormat.Format24bppRgb);
            using var g = Graphics.FromImage(scaled);
            g.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.HighQualityBilinear;
            g.DrawImage(bmp, 0, 0, maxWidth, nh);
            send = scaled;
        }
        using var ms = new MemoryStream();
        var enc = ImageCodecInfo.GetImageEncoders().First(e => e.MimeType == "image/jpeg");
        using var ep = new EncoderParameters(1);
        ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, quality);
        send.Save(ms, enc, ep);
        var bytes = ms.ToArray();
        var shot = new Shot(bytes, Convert.ToBase64String(bytes), w, h, send.Width, send.Height);
        scaled?.Dispose();
        return shot;
    }

    // ------------------------------------------------------------------ input

    private static void Send(params Native.INPUT[] inputs)
    {
        if (inputs.Length == 0) return;
        uint sent = Native.SendInput((uint)inputs.Length, inputs, System.Runtime.InteropServices.Marshal.SizeOf<Native.INPUT>());
        if (sent != inputs.Length) throw new InvalidOperationException($"SendInput sent {sent}/{inputs.Length} (blocked by UIPI? target may be elevated).");
    }

    private static Native.INPUT MouseEv(uint flags, uint data = 0) => new()
    {
        type = Native.INPUT_MOUSE,
        u = new Native.InputUnion { mi = new Native.MOUSEINPUT { dwFlags = flags, mouseData = data } }
    };

    private static Native.INPUT KeyVk(ushort vk, bool up)
    {
        uint f = up ? Native.KEYEVENTF_KEYUP : 0;
        if (Extended.Contains(vk)) f |= Native.KEYEVENTF_EXTENDEDKEY;
        return new Native.INPUT { type = Native.INPUT_KEYBOARD, u = new Native.InputUnion { ki = new Native.KEYBDINPUT { wVk = vk, dwFlags = f } } };
    }

    private static Native.INPUT KeyUni(ushort ch, bool up) => new()
    {
        type = Native.INPUT_KEYBOARD,
        u = new Native.InputUnion { ki = new Native.KEYBDINPUT { wScan = ch, dwFlags = Native.KEYEVENTF_UNICODE | (up ? Native.KEYEVENTF_KEYUP : 0) } }
    };

    public static void MoveMouse(double x, double y, bool normalized = true, int durationMs = 90, StopGate? stop = null)
    {
        stop?.Check();
        var (tx, ty) = ResolveCoords(x, y, normalized);
        var (sx, sy) = CursorPos();
        if (durationMs <= 0 || (Math.Abs(tx - sx) <= 2 && Math.Abs(ty - sy) <= 2)) { Native.SetCursorPos(tx, ty); return; }
        int steps = Math.Clamp(durationMs / 10, 4, 24);
        for (int i = 1; i <= steps; i++)
        {
            stop?.Check();
            double t = i / (double)steps, e = 1 - Math.Pow(1 - t, 3);
            Native.SetCursorPos((int)Math.Round(sx + (tx - sx) * e), (int)Math.Round(sy + (ty - sy) * e));
            Thread.Sleep(Math.Max(1, durationMs / steps));
        }
        Native.SetCursorPos(tx, ty);
    }

    public static void Click(double? x = null, double? y = null, string button = "left", int clicks = 1, bool normalized = true, StopGate? stop = null)
    {
        stop?.Check();
        if (x.HasValue && y.HasValue) MoveMouse(x.Value, y.Value, normalized, normalized ? 0 : 0, stop);
        uint down, up;
        switch (button.ToLowerInvariant())
        {
            case "right": down = Native.MOUSEEVENTF_RIGHTDOWN; up = Native.MOUSEEVENTF_RIGHTUP; break;
            case "middle": down = Native.MOUSEEVENTF_MIDDLEDOWN; up = Native.MOUSEEVENTF_MIDDLEUP; break;
            default: down = Native.MOUSEEVENTF_LEFTDOWN; up = Native.MOUSEEVENTF_LEFTUP; break;
        }
        int n = Math.Clamp(clicks, 1, 3);
        for (int i = 0; i < n; i++)
        {
            stop?.Check();
            Send(MouseEv(down), MouseEv(up));
            if (i + 1 < n) Thread.Sleep(45);
        }
    }

    public static void Hover(double x, double y, bool normalized = true, int durationMs = 0, StopGate? stop = null)
    {
        stop?.Check();
        MoveMouse(x, y, normalized, durationMs, stop);
    }

    public static void MouseDown(string button = "left", StopGate? stop = null)
    {
        stop?.Check();
        uint down = button.ToLowerInvariant() switch
        {
            "right" => Native.MOUSEEVENTF_RIGHTDOWN,
            "middle" => Native.MOUSEEVENTF_MIDDLEDOWN,
            _ => Native.MOUSEEVENTF_LEFTDOWN,
        };
        Send(MouseEv(down));
    }

    public static void MouseUp(string button = "left")
    {
        uint up = button.ToLowerInvariant() switch
        {
            "right" => Native.MOUSEEVENTF_RIGHTUP,
            "middle" => Native.MOUSEEVENTF_MIDDLEUP,
            _ => Native.MOUSEEVENTF_LEFTUP,
        };
        Send(MouseEv(up));
    }

    /// <summary>Continuous press-and-hold (e.g. Telegram/WhatsApp voice recording, long-press menus, drag-to-lock).</summary>
    public static void MouseHold(double? x, double? y, string button = "left", int durationMs = 2000, bool normalized = true,
        double dragOffsetX = 0, double dragOffsetY = 0, bool release = true, StopGate? stop = null)
    {
        stop?.Check();
        int tx, ty;
        if (x.HasValue && y.HasValue)
        {
            (tx, ty) = ResolveCoords(x.Value, y.Value, normalized);
            MoveMouse(tx, ty, false, 70, stop);
        }
        else
        {
            (tx, ty) = CursorPos();
        }
        MouseDown(button, stop);
        try
        {
            int hold = Math.Clamp(durationMs, 100, 30000);
            int elapsed = 0;
            while (elapsed < hold)
            {
                stop?.Check();
                int step = Math.Min(60, hold - elapsed);
                Thread.Sleep(step);
                elapsed += step;
            }
            if (Math.Abs(dragOffsetX) >= 2 || Math.Abs(dragOffsetY) >= 2)
            {
                MoveMouse(tx + dragOffsetX, ty + dragOffsetY, false, 240, stop);
                Thread.Sleep(120);
            }
        }
        finally
        {
            if (release) { try { MouseUp(button); } catch { } }
        }
    }

    public static void Drag(double x1, double y1, double x2, double y2, string button = "left", int durationMs = 260, bool normalized = true, StopGate? stop = null, int holdBeforeMs = 40, int holdAfterMs = 30)
    {
        MoveMouse(x1, y1, normalized, 70, stop);
        MouseDown(button, stop);
        try
        {
            if (holdBeforeMs > 0) Thread.Sleep(Math.Clamp(holdBeforeMs, 0, 15000));
            MoveMouse(x2, y2, normalized, durationMs, stop);
            if (holdAfterMs > 0) Thread.Sleep(Math.Clamp(holdAfterMs, 0, 15000));
        }
        finally { MouseUp(button); }
    }

    public static void Scroll(int deltaY, int deltaX = 0, double? x = null, double? y = null, bool normalized = true, StopGate? stop = null)
    {
        stop?.Check();
        if (x.HasValue && y.HasValue) MoveMouse(x.Value, y.Value, normalized, 60, stop);
        if (deltaY != 0) Send(MouseEv(Native.MOUSEEVENTF_WHEEL, unchecked((uint)(Math.Clamp(deltaY, -30, 30) * 120))));
        if (deltaX != 0) Send(MouseEv(Native.MOUSEEVENTF_HWHEEL, unchecked((uint)(Math.Clamp(deltaX, -30, 30) * 120))));
    }

    /// <summary>Types Unicode text (Persian/English/emoji) directly via SendInput; no clipboard touch.</summary>
    public static void TypeUnicode(string text, StopGate? stop = null)
    {
        if (string.IsNullOrEmpty(text)) return;
        var batch = new List<Native.INPUT>(64);
        foreach (char c in text)
        {
            stop?.Check(false);
            if (c == '\r') continue;
            if (c == '\n')
            {
                if (batch.Count > 0) { Send(batch.ToArray()); batch.Clear(); }
                Send(KeyVk(0x0D, false), KeyVk(0x0D, true));
                continue;
            }
            batch.Add(KeyUni(c, false));
            batch.Add(KeyUni(c, true));
            if (batch.Count >= 64) { Send(batch.ToArray()); batch.Clear(); }
        }
        if (batch.Count > 0) Send(batch.ToArray());
    }

    public static void Backspace(int count, StopGate? stop = null)
    {
        if (count <= 0) return;
        var arr = new List<Native.INPUT>(Math.Min(count, 256) * 2);
        for (int i = 0; i < count; i++)
        {
            arr.Add(KeyVk(0x08, false)); arr.Add(KeyVk(0x08, true));
            if (arr.Count >= 128) { Send(arr.ToArray()); arr.Clear(); }
        }
        if (arr.Count > 0) Send(arr.ToArray());
        stop?.Check(false);
    }

    public static void TypeText(string text, bool pressEnter = false, bool useClipboard = false, StopGate? stop = null)
    {
        stop?.Check();
        if (useClipboard || text.Length > 400)
        {
            string? old = null;
            try { old = ReadClipboard(); } catch { }
            WriteClipboard(text);
            Thread.Sleep(30);
            Hotkey("ctrl+v", stop);
            Thread.Sleep(60);
            if (old != null) { try { WriteClipboard(old); } catch { } }
        }
        else TypeUnicode(text, stop);
        if (pressEnter) { Thread.Sleep(20); Send(KeyVk(0x0D, false), KeyVk(0x0D, true)); }
    }

    public static ushort[] ParseHotkey(string keys)
    {
        var parts = keys.Replace('-', '+').Split('+', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (parts.Length == 0) throw new ArgumentException("Empty hotkey.");
        return parts.Select(p => Vk.TryGetValue(p, out var v) ? v : throw new ArgumentException($"Unknown key: '{p}'")).ToArray();
    }

    public static void Hotkey(string keys, StopGate? stop = null)
    {
        stop?.Check(false);
        var vks = ParseHotkey(keys);
        var pressed = new List<ushort>();
        try
        {
            foreach (var vk in vks) { Send(KeyVk(vk, false)); pressed.Add(vk); Thread.Sleep(8); }
            Thread.Sleep(15);
        }
        finally
        {
            for (int i = pressed.Count - 1; i >= 0; i--) { try { Send(KeyVk(pressed[i], true)); } catch { } Thread.Sleep(5); }
        }
    }

    public static void KeyHold(string key, int durationMs = 1500, StopGate? stop = null)
    {
        stop?.Check(false);
        var vks = ParseHotkey(key);
        var pressed = new List<ushort>();
        try
        {
            foreach (var vk in vks) { Send(KeyVk(vk, false)); pressed.Add(vk); Thread.Sleep(8); }
            int hold = Math.Clamp(durationMs, 80, 30000);
            int elapsed = 0;
            while (elapsed < hold)
            {
                stop?.Check(false);
                int step = Math.Min(60, hold - elapsed);
                Thread.Sleep(step);
                elapsed += step;
            }
        }
        finally
        {
            for (int i = pressed.Count - 1; i >= 0; i--) { try { Send(KeyVk(pressed[i], true)); } catch { } Thread.Sleep(5); }
        }
    }

    // ------------------------------------------------------------------ clipboard

    public static string ReadClipboard()
    {
        for (int i = 0; i < 6; i++)
        {
            if (Native.OpenClipboard(IntPtr.Zero))
            {
                try
                {
                    var h = Native.GetClipboardData(Native.CF_UNICODETEXT);
                    if (h == IntPtr.Zero) return "";
                    var p = Native.GlobalLock(h);
                    if (p == IntPtr.Zero) return "";
                    try { return System.Runtime.InteropServices.Marshal.PtrToStringUni(p) ?? ""; }
                    finally { Native.GlobalUnlock(h); }
                }
                finally { Native.CloseClipboard(); }
            }
            Thread.Sleep(25);
        }
        throw new InvalidOperationException("Clipboard is locked by another app.");
    }

    public static void WriteClipboard(string text)
    {
        var bytes = Encoding.Unicode.GetBytes(text + "\0");
        for (int i = 0; i < 6; i++)
        {
            if (Native.OpenClipboard(IntPtr.Zero))
            {
                try
                {
                    Native.EmptyClipboard();
                    var h = Native.GlobalAlloc(Native.GMEM_MOVEABLE, (nuint)bytes.Length);
                    if (h == IntPtr.Zero) throw new OutOfMemoryException("GlobalAlloc failed.");
                    var p = Native.GlobalLock(h);
                    System.Runtime.InteropServices.Marshal.Copy(bytes, 0, p, bytes.Length);
                    Native.GlobalUnlock(h);
                    if (Native.SetClipboardData(Native.CF_UNICODETEXT, h) == IntPtr.Zero) { Native.GlobalFree(h); throw new InvalidOperationException("SetClipboardData failed."); }
                    return;
                }
                finally { Native.CloseClipboard(); }
            }
            Thread.Sleep(25);
        }
        throw new InvalidOperationException("Clipboard is locked by another app.");
    }

    // ------------------------------------------------------------------ windows

    private static string ProcessNameOf(uint pid)
    {
        if (pid == 0) return "";
        var h = Native.OpenProcess(Native.PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (h == IntPtr.Zero) return "";
        try
        {
            var sb = new StringBuilder(512); uint size = 512;
            return Native.QueryFullProcessImageNameW(h, 0, sb, ref size) ? Path.GetFileName(sb.ToString()) : "";
        }
        finally { Native.CloseHandle(h); }
    }

    public static WindowInfo? Describe(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero) return null;
        int len = Native.GetWindowTextLengthW(hwnd);
        var sb = new StringBuilder(Math.Max(len + 1, 2));
        Native.GetWindowTextW(hwnd, sb, sb.Capacity);
        Native.GetWindowRect(hwnd, out var r);
        Native.GetWindowThreadProcessId(hwnd, out var pid);
        return new WindowInfo(hwnd.ToInt64(), sb.ToString(), ProcessNameOf(pid), (int)pid, Native.IsIconic(hwnd), r.Left, r.Top, r.Right - r.Left, r.Bottom - r.Top);
    }

    public static bool IsOwnProcessWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero) return false;
        if (hwnd == OwnWindow) return true;
        Native.GetWindowThreadProcessId(hwnd, out var pid);
        return pid == (uint)Environment.ProcessId;
    }

    public static WindowInfo? ActiveWindow()
    {
        var fg = Native.GetForegroundWindow();
        if (IsOwnProcessWindow(fg) && _lastExternal != IntPtr.Zero) fg = _lastExternal;
        return Describe(fg);
    }

    public static List<WindowInfo> ListWindows(int max = 40)
    {
        var list = new List<WindowInfo>();
        Native.EnumWindows((h, _) =>
        {
            if (!Native.IsWindowVisible(h)) return true;
            var w = Describe(h);
            if (w == null || string.IsNullOrWhiteSpace(w.Title)) return true;
            if (!w.Minimized && w.Width < 40 && w.Height < 40) return true;
            list.Add(w);
            return list.Count < max;
        }, IntPtr.Zero);
        return list;
    }

    public static void ForceForeground(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !Native.IsWindow(hwnd)) return;
        if (Native.IsIconic(hwnd)) { Native.ShowWindow(hwnd, Native.SW_RESTORE); Thread.Sleep(40); }
        var fg = Native.GetForegroundWindow();
        uint curTid = Native.GetCurrentThreadId();
        Native.GetWindowThreadProcessId(fg, out _);
        uint fgTid = Native.GetWindowThreadProcessId(fg, out _);
        bool attached = false;
        if (fgTid != 0 && fgTid != curTid) attached = Native.AttachThreadInput(curTid, fgTid, true);
        try { Native.BringWindowToTop(hwnd); Native.SetForegroundWindow(hwnd); }
        finally { if (attached) Native.AttachThreadInput(curTid, fgTid, false); }
    }

    public static object FocusWindow(string query)
    {
        var q = query.Trim().ToLowerInvariant();
        if (q.Length == 0) throw new ArgumentException("title_query is empty.");
        var hit = ListWindows(80).FirstOrDefault(w => w.Title.ToLowerInvariant().Contains(q) || w.Process.ToLowerInvariant().Contains(q));
        if (hit == null) return new { ok = false, error = $"No visible window matching '{query}'." };
        ForceForeground(new IntPtr(hit.Hwnd));
        return new { ok = true, window = hit.Title, process = hit.Process };
    }

    /// <summary>Starts tracking the last non-own foreground window so typing never lands in our own UI or Floating Orb.</summary>
    public static void StartForegroundTracking()
    {
        if (_hook != IntPtr.Zero) return;
        _hookProc = (hk, ev, hwnd, idObj, idChild, tid, t) =>
        {
            if (hwnd != IntPtr.Zero && !IsOwnProcessWindow(hwnd) && Native.IsWindowVisible(hwnd)) _lastExternal = hwnd;
        };
        _hook = Native.SetWinEventHook(Native.EVENT_SYSTEM_FOREGROUND, Native.EVENT_SYSTEM_FOREGROUND, IntPtr.Zero, _hookProc, 0, 0, Native.WINEVENT_OUTOFCONTEXT);
        var fg = Native.GetForegroundWindow();
        if (fg != IntPtr.Zero && !IsOwnProcessWindow(fg)) _lastExternal = fg;
    }

    /// <summary>If any Paries window or Floating Orb is foreground, hand focus back to the last external app.</summary>
    public static void EnsureExternalForeground()
    {
        var fg = Native.GetForegroundWindow();
        if (IsOwnProcessWindow(fg) && _lastExternal != IntPtr.Zero)
        {
            ForceForeground(_lastExternal);
            Thread.Sleep(60);
        }
    }

    // ------------------------------------------------------------------ launch / shells

    private static readonly Dictionary<string, string[]> Aliases = new(StringComparer.OrdinalIgnoreCase)
    {
        ["notepad"] = new[] { "notepad.exe" }, ["نوت‌پد"] = new[] { "notepad.exe" }, ["نوت پد"] = new[] { "notepad.exe" },
        ["calc"] = new[] { "calc.exe" }, ["calculator"] = new[] { "calc.exe" }, ["ماشین حساب"] = new[] { "calc.exe" },
        ["explorer"] = new[] { "explorer.exe" }, ["files"] = new[] { "explorer.exe" },
        ["chrome"] = new[] { @"C:\Program Files\Google\Chrome\Application\chrome.exe", @"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe" },
        ["کروم"] = new[] { @"C:\Program Files\Google\Chrome\Application\chrome.exe", @"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe" },
        ["edge"] = new[] { @"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe", @"C:\Program Files\Microsoft\Edge\Application\msedge.exe" },
        ["vscode"] = new[] { "code.cmd" }, ["code"] = new[] { "code.cmd" },
        ["terminal"] = new[] { "wt.exe", "powershell.exe" }, ["powershell"] = new[] { "powershell.exe" }, ["cmd"] = new[] { "cmd.exe" },
        ["paint"] = new[] { "mspaint.exe" }, ["taskmgr"] = new[] { "taskmgr.exe" }, ["task manager"] = new[] { "taskmgr.exe" },
        ["settings"] = new[] { "ms-settings:" }, ["تنظیمات"] = new[] { "ms-settings:" },
        ["blender"] = FindInstalledExe(@"C:\Program Files\Blender Foundation", "blender.exe"),
        ["بلندر"] = FindInstalledExe(@"C:\Program Files\Blender Foundation", "blender.exe"),
        ["telegram"] = new[] { Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), @"Telegram Desktop\Telegram.exe") },
        ["تلگرام"] = new[] { Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), @"Telegram Desktop\Telegram.exe") },
        ["obs"] = new[] { @"C:\Program Files\obs-studio\bin\64bit\obs64.exe" },
        ["vlc"] = new[] { @"C:\Program Files\VideoLAN\VLC\vlc.exe", @"C:\Program Files (x86)\VideoLAN\VLC\vlc.exe" },
        ["word"] = new[] { "winword.exe" }, ["excel"] = new[] { "excel.exe" }, ["powerpoint"] = new[] { "powerpnt.exe" },
        ["spotify"] = new[] { Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), @"Spotify\Spotify.exe") },
        ["discord"] = new[] { Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Discord\Update.exe") },
        ["steam"] = new[] { @"C:\Program Files (x86)\Steam\steam.exe" },
    };

    private static string[] FindInstalledExe(string rootDir, string exeName)
    {
        try
        {
            if (Directory.Exists(rootDir))
            {
                var found = Directory.GetFiles(rootDir, exeName, SearchOption.AllDirectories)
                    .OrderByDescending(p => p, StringComparer.OrdinalIgnoreCase).ToArray();
                if (found.Length > 0) return found;
            }
        }
        catch { }
        return new[] { exeName };
    }

    private static readonly string[] CanvasApps =
    {
        "blender", "unity", "unreal", "ue4editor", "unrealeditor", "godot", "maya", "houdini", "zbrush", "cinema 4d", "obs64", "obs32", "krita", "photoshop"
    };

    /// <summary>True for OpenGL/Vulkan/DirectX canvas apps (like Blender) where Win32 UI Automation finds nothing and rogue dictation triggers destructive hotkeys.</summary>
    public static bool IsCanvasApp(WindowInfo? win)
    {
        if (win == null) return false;
        var p = (win.Process ?? "").ToLowerInvariant();
        var t = (win.Title ?? "").ToLowerInvariant();
        return CanvasApps.Any(c => p.Contains(c) || (c == "blender" && t.Contains("blender")));
    }

    public static bool IsCanvasApp(string processOrTitle)
    {
        var s = (processOrTitle ?? "").ToLowerInvariant();
        return CanvasApps.Any(c => s.Contains(c));
    }

    public static string? WhichOnPath(string exe)
    {
        if (Path.IsPathRooted(exe)) return File.Exists(exe) ? exe : null;
        var pathExt = (Environment.GetEnvironmentVariable("PATHEXT") ?? ".EXE;.CMD;.BAT").Split(';');
        foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                var full = Path.Combine(dir.Trim(), exe);
                if (File.Exists(full)) return full;
                if (Path.GetExtension(exe).Length == 0)
                    foreach (var ext in pathExt) { var f2 = full + ext; if (File.Exists(f2)) return f2; }
            }
            catch { }
        }
        return null;
    }

    private static string? AppPathsRegistry(string name)
    {
        var exe = name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ? name : name + ".exe";
        foreach (var hive in new[] { Registry.CurrentUser, Registry.LocalMachine })
        {
            try
            {
                using var k = hive.OpenSubKey($@"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\{exe}");
                var v = (k?.GetValue(null) as string)?.Trim().Trim('"');
                if (!string.IsNullOrEmpty(v)) { v = Environment.ExpandEnvironmentVariables(v); if (File.Exists(v)) return v; }
            }
            catch { }
        }
        return null;
    }

    private static void StartDetached(string file, string args = "")
    {
        var psi = new ProcessStartInfo(file, args) { UseShellExecute = true };
        Process.Start(psi);
    }

    public static int RunningCount(string processNameWithoutExe)
    {
        try { return Process.GetProcessesByName(processNameWithoutExe).Length; }
        catch { return 0; }
    }

    public static WindowInfo? FindExistingWindow(string target, string? resolvedPath = null)
    {
        var q = target.Trim().ToLowerInvariant();
        if (q.Length == 0) return null;
        string? exeStem = null;
        if (!string.IsNullOrEmpty(resolvedPath) && !resolvedPath.EndsWith(':'))
            exeStem = Path.GetFileNameWithoutExtension(resolvedPath).ToLowerInvariant();

        var aliasHints = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { q };
        if (exeStem is { Length: > 0 }) aliasHints.Add(exeStem);
        if (q is "settings" or "تنظیمات") { aliasHints.Add("applicationframehost"); aliasHints.Add("systemsettings"); }
        if (q is "calc" or "calculator" or "ماشین حساب") aliasHints.Add("calculator");
        if (q is "terminal") { aliasHints.Add("windowsterminal"); aliasHints.Add("wt"); aliasHints.Add("powershell"); }
        if (q is "vscode" or "code") aliasHints.Add("code");
        if (q is "explorer" or "files") aliasHints.Add("explorer");
        if (q is "بلندر") aliasHints.Add("blender");
        if (q is "نوت‌پد" or "نوت پد") aliasHints.Add("notepad");
        if (q is "کروم") aliasHints.Add("chrome");
        if (q is "تلگرام") aliasHints.Add("telegram");
        if (q is "taskmgr" or "task manager") aliasHints.Add("taskmgr");

        var wins = ListWindows(100);
        foreach (var w in wins)
        {
            if (OwnWindow != IntPtr.Zero && w.Hwnd == OwnWindow.ToInt64()) continue;
            var proc = (w.Process ?? "").ToLowerInvariant();
            var procStem = Path.GetFileNameWithoutExtension(proc);
            var title = (w.Title ?? "").ToLowerInvariant();

            // Skip desktop shell window when checking explorer
            if (procStem == "explorer" && (title == "program manager" || title == "windows input experience")) continue;
            // Skip ApplicationFrameHost unless title matches Settings/Calculator
            if (procStem == "applicationframehost")
            {
                if ((q is "settings" or "تنظیمات") && title.Contains("settings")) return w;
                if ((q is "calc" or "calculator" or "ماشین حساب") && title.Contains("calculator")) return w;
                continue;
            }
            if (aliasHints.Any(h => h.Length >= 2 && (procStem == h || proc == h + ".exe"))) return w;
        }
        return null;
    }

    public static (bool Ok, string Info) OpenApp(string target, bool forceNewInstance = false)
    {
        var name = target.Trim();
        if (name.Length == 0) throw new ArgumentException("App target is empty.");

        // Pre-resolve candidate path so single-instance matching covers aliases, Persian names, and exe stems
        string? resolved = null;
        if (Aliases.TryGetValue(name, out var cands))
        {
            foreach (var c in cands)
            {
                if (c.EndsWith(':')) { resolved = c; break; }
                var p = WhichOnPath(c);
                if (p != null) { resolved = p; break; }
            }
        }
        resolved ??= AppPathsRegistry(name);

        // CROSS-APP SINGLE-INSTANCE GUARD: focus already-open window instead of spawning duplicate instances!
        if (!forceNewInstance)
        {
            var existing = FindExistingWindow(name, resolved);
            if (existing != null)
            {
                ForceForeground(new IntPtr(existing.Hwnd));
                return (true, $"Focused existing window (no duplicate opened): {existing.Process} — {existing.Title}");
            }
        }

        if (resolved != null) { StartDetached(resolved); return (true, resolved); }
        var expanded = Environment.ExpandEnvironmentVariables(name);
        if (File.Exists(expanded) || Directory.Exists(expanded)) { StartDetached(expanded); return (true, expanded); }
        var onPath = WhichOnPath(name) ?? WhichOnPath(name + ".exe");
        if (onPath != null) { StartDetached(onPath); return (true, onPath); }
        if (name.StartsWith("ms-", StringComparison.OrdinalIgnoreCase)) { StartDetached(name); return (true, name); }
        // Start-menu / Store apps (silent)
        var safe = name.Replace("'", "''");
        var res = RunPowerShell($"$a = Get-StartApps | Where-Object {{ $_.Name -like '*{safe}*' }} | Select-Object -First 1; if ($a) {{ Start-Process ('shell:AppsFolder\\' + $a.AppID); $a.Name }} else {{ exit 2 }}", 8);
        if (res.ExitCode == 0 && res.Stdout.Trim().Length > 0) return (true, res.Stdout.Trim());
        return (false, $"Application not found: '{target}'.");
    }

    public static string OpenUrl(string url)
    {
        var raw = url.Trim();
        if (raw.Length == 0) throw new ArgumentException("URL is empty.");
        if (!raw.Contains("://")) raw = "https://" + raw;
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https"))
            throw new ArgumentException($"Blocked non-HTTP(S) URL: {raw}");
        StartDetached(u.AbsoluteUri);
        return u.AbsoluteUri;
    }

    public sealed record ShellResult(bool Ok, int ExitCode, string Stdout, string Stderr);

    public static ShellResult RunProcess(string file, IEnumerable<string> args, int timeoutSec = 30)
    {
        var psi = new ProcessStartInfo(file)
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        using var p = Process.Start(psi)!;
        var so = p.StandardOutput.ReadToEndAsync();
        var se = p.StandardError.ReadToEndAsync();
        if (!p.WaitForExit(Math.Clamp(timeoutSec, 1, 120) * 1000))
        {
            try { p.Kill(true); } catch { }
            return new ShellResult(false, -1, "", "timeout");
        }
        Task.WaitAll(new Task[] { so, se }, 2000);
        string Tail(string s) => s.Length > 4000 ? s[^4000..] : s;
        return new ShellResult(p.ExitCode == 0, p.ExitCode, Tail(so.Result), Tail(se.Result));
    }

    /// <summary>Silent PowerShell (no console window).</summary>
    public static ShellResult RunPowerShell(string command, int timeoutSec = 30) =>
        RunProcess("powershell.exe", new[] { "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", command }, timeoutSec);

    /// <summary>Silent CMD (no console window).</summary>
    public static ShellResult RunCmd(string command, int timeoutSec = 30) =>
        RunProcess("cmd.exe", new[] { "/d", "/s", "/c", command }, timeoutSec);

    // ------------------------------------------------------------------ UI Automation fast click

    private static readonly ControlType[] Clickable =
    {
        ControlType.Button, ControlType.Hyperlink, ControlType.MenuItem, ControlType.TabItem, ControlType.ListItem,
        ControlType.CheckBox, ControlType.RadioButton, ControlType.TreeItem, ControlType.SplitButton, ControlType.Edit,
        ControlType.ComboBox, ControlType.DataItem, ControlType.Image, ControlType.Text,
    };

    public sealed record UiaHit(string Name, string Type, int CenterX, int CenterY, bool Invoked);

    /// <summary>Instant element lookup by visible label inside the foreground window (no vision call). Skips OpenGL/canvas apps and enforces a real hard timeout.</summary>
    public sealed record UiaControlInfo(string Name, string Type, int X, int Y, int NormX, int NormY, int W, int H, bool Invokable);

    /// <summary>Returns structured clickable/editable controls from the active external window via native Windows UI Automation (&lt;50ms, zero vision call).</summary>
    public static List<UiaControlInfo> InspectUiaControls(int maxItems = 70, int budgetMs = 950)
    {
        IntPtr fg = Native.GetForegroundWindow();
        if (IsOwnProcessWindow(fg) && _lastExternal != IntPtr.Zero) fg = _lastExternal;
        if (fg == IntPtr.Zero || IsCanvasApp(Describe(fg))) return new();
        var (swW, swH) = ScreenSize();
        var work = Task.Run(() =>
        {
            var list = new List<UiaControlInfo>();
            var sw = Stopwatch.StartNew();
            try
            {
                var root = AutomationElement.FromHandle(fg);
                var req = new CacheRequest { TreeScope = TreeScope.Element };
                req.Add(AutomationElement.NameProperty);
                req.Add(AutomationElement.BoundingRectangleProperty);
                req.Add(AutomationElement.ControlTypeProperty);
                req.Add(AutomationElement.IsOffscreenProperty);
                req.Add(AutomationElement.IsEnabledProperty);
                using (req.Activate())
                {
                    var all = root.FindAll(TreeScope.Descendants, new PropertyCondition(AutomationElement.IsOffscreenProperty, false));
                    foreach (AutomationElement el in all)
                    {
                        if (sw.ElapsedMilliseconds > budgetMs || list.Count >= maxItems) break;
                        try
                        {
                            var name = (el.Cached.Name ?? "").Trim();
                            if (name.Length == 0 || !el.Cached.IsEnabled) continue;
                            var ct = el.Cached.ControlType;
                            if (!Clickable.Contains(ct)) continue;
                            var r = el.Cached.BoundingRectangle;
                            if (r.IsEmpty || r.Width < 6 || r.Height < 6) continue;
                            int cx = (int)(r.Left + r.Width / 2), cy = (int)(r.Top + r.Height / 2);
                            int nx = (int)Math.Round(Math.Clamp(cx / (double)Math.Max(1, swW - 1) * 1000, 0, 1000));
                            int ny = (int)Math.Round(Math.Clamp(cy / (double)Math.Max(1, swH - 1) * 1000, 0, 1000));
                            bool inv = ct == ControlType.Button || ct == ControlType.MenuItem || ct == ControlType.Hyperlink;
                            list.Add(new UiaControlInfo(name.Length > 70 ? name[..70] : name, ct.ProgrammaticName.Replace("ControlType.", ""), cx, cy, nx, ny, (int)r.Width, (int)r.Height, inv));
                        }
                        catch { }
                    }
                }
            }
            catch { }
            return list;
        });
        return work.Wait(Math.Max(400, budgetMs + 200)) ? work.Result : new();
    }

    public static UiaHit? ClickByLabel(string label, string button = "left", int clicks = 1, int budgetMs = 650, StopGate? stop = null, int holdMs = 0)
    {
        var q = label.Trim();
        if (q.Length == 0) return null;
        IntPtr fg = Native.GetForegroundWindow();
        if (IsOwnProcessWindow(fg) && _lastExternal != IntPtr.Zero) fg = _lastExternal;
        var winInfo = Describe(fg);
        if (IsCanvasApp(winInfo)) return null; // Skip UIA on Blender/OpenGL/canvas windows immediately (saves 1.2s+ and prevents AppHang)

        var work = Task.Run<UiaHit?>(() =>
        {
            var sw = Stopwatch.StartNew();
            AutomationElement? root;
            try { root = fg != IntPtr.Zero ? AutomationElement.FromHandle(fg) : AutomationElement.RootElement; }
            catch { return null; }
            if (root == null) return null;

            var req = new CacheRequest { TreeScope = TreeScope.Element };
            req.Add(AutomationElement.NameProperty);
            req.Add(AutomationElement.BoundingRectangleProperty);
            req.Add(AutomationElement.ControlTypeProperty);
            req.Add(AutomationElement.IsOffscreenProperty);
            req.Add(AutomationElement.IsEnabledProperty);

            AutomationElementCollection all;
            try
            {
                using (req.Activate())
                    all = root.FindAll(TreeScope.Descendants, new PropertyCondition(AutomationElement.IsOffscreenProperty, false));
            }
            catch { return null; }

            AutomationElement? best = null; int bestScore = int.MaxValue; string bestName = ""; string bestType = "";
            foreach (AutomationElement el in all)
            {
                if (sw.ElapsedMilliseconds > budgetMs) break;
                try
                {
                    var name = el.Cached.Name;
                    if (string.IsNullOrWhiteSpace(name)) continue;
                    int idx = name.IndexOf(q, StringComparison.OrdinalIgnoreCase);
                    if (idx < 0 || !el.Cached.IsEnabled) continue;
                    var ct = el.Cached.ControlType;
                    if (!Clickable.Contains(ct)) continue;
                    var r = el.Cached.BoundingRectangle;
                    if (r.IsEmpty || r.Width < 4 || r.Height < 4) continue;
                    int score = Math.Abs(name.Length - q.Length) * 2 + (idx == 0 ? 0 : 5) + (ct == ControlType.Text ? 20 : 0);
                    if (score < bestScore) { bestScore = score; best = el; bestName = name; bestType = ct.ProgrammaticName.Replace("ControlType.", ""); }
                }
                catch { }
            }
            if (best == null) return null;
            var rect = best.Cached.BoundingRectangle;
            int cx = (int)(rect.Left + rect.Width / 2), cy = (int)(rect.Top + rect.Height / 2);
            if (holdMs > 0)
            {
                MouseHold(cx, cy, button, holdMs, false, 0, 0, true, stop);
                return new UiaHit(bestName, bestType, cx, cy, false);
            }
            if (button == "left" && clicks == 1)
            {
                try
                {
                    if (best.TryGetCurrentPattern(InvokePattern.Pattern, out var pat)) { ((InvokePattern)pat).Invoke(); return new UiaHit(bestName, bestType, cx, cy, true); }
                }
                catch { }
            }
            Click(cx, cy, button, clicks, false, stop);
            return new UiaHit(bestName, bestType, cx, cy, false);
        });
        return work.Wait(Math.Max(300, budgetMs + 150)) ? work.Result : null;
    }
}
