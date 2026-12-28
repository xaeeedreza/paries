using System.Text.RegularExpressions;

namespace GeminiLive.Core;

public sealed record InstantMatch(string Action, string Arg, string Summary);

/// <summary>
/// Live mid-sentence streaming engine fed by gemini-transcribe-live-1 interim hypotheses:
/// 1) LiveDictation: types differential character deltas directly into the active Windows app AS YOU SPEAK.
/// 2) InstantRouter: fires obvious commands the millisecond their clause finishes, BEFORE the user ends the sentence.
/// </summary>
public sealed class InstantRouter
{
    private readonly HashSet<string> _firedInTurn = new(StringComparer.OrdinalIgnoreCase);
    private string _typedSoFar = "";
    private bool _dictationLatchedInTurn;

    public void ResetTurn()
    {
        _firedInTurn.Clear();
        _typedSoFar = "";
        _dictationLatchedInTurn = false;
    }

    // --------------------------------------------------------- Live dictation delta typer

    /// <summary>Updates active app text to match cumulative transcript using minimal backspace+append delta.</summary>
    public (int Backspaces, string Append) ComputeDelta(string cumulative)
    {
        var target = cumulative ?? "";
        int lcp = 0, max = Math.Min(_typedSoFar.Length, target.Length);
        while (lcp < max && _typedSoFar[lcp] == target[lcp]) lcp++;
        int bs = _typedSoFar.Length - lcp;
        var append = target[lcp..];
        _typedSoFar = target;
        return (bs, append);
    }

    public bool ApplyDictation(string cumulative, StopGate? stop)
    {
        var (bs, append) = ComputeDelta(cumulative);
        if (bs == 0 && append.Length == 0) return false;
        Desktop.EnsureExternalForeground();
        if (bs > 0) Desktop.Backspace(bs, stop);
        if (append.Length > 0) Desktop.TypeUnicode(append, stop);
        return true;
    }

    // --------------------------------------------------------- Mid-sentence clause dispatcher

    private static readonly (string[] Phrases, string Action, string Arg, string Label)[] SimpleRules =
    {
        // Apps (Persian + English)
        (new[] { "نوت‌پد رو باز کن", "نوت پد رو باز کن", "نوت‌پد باز کن", "نوت پد باز کن", "open notepad" }, "open_app", "notepad", "نوت‌پد"),
        (new[] { "کروم رو باز کن", "کروم باز کن", "open chrome" }, "open_app", "chrome", "کروم"),
        (new[] { "اج رو باز کن", "open edge" }, "open_app", "edge", "اج"),
        (new[] { "ماشین حساب رو باز کن", "ماشین حساب باز کن", "open calculator", "open calc" }, "open_app", "calc", "ماشین‌حساب"),
        (new[] { "فایل منیجر رو باز کن", "اکسپلورر رو باز کن", "open explorer", "open files" }, "open_app", "explorer", "اکسپلورر"),
        (new[] { "ترمینال رو باز کن", "پاورشل رو باز کن", "open terminal", "open powershell" }, "open_app", "terminal", "ترمینال"),
        (new[] { "سی ام دی رو باز کن", "سی‌ام‌دی رو باز کن", "open cmd" }, "open_app", "cmd", "CMD"),
        (new[] { "تنظیمات رو باز کن", "open settings" }, "open_app", "settings", "تنظیمات"),
        (new[] { "تسک منیجر رو باز کن", "open task manager" }, "open_app", "taskmgr", "تسک‌منیجر"),
        (new[] { "وی اس کد رو باز کن", "open vscode", "open vs code" }, "open_app", "vscode", "VS Code"),
        (new[] { "پینت رو باز کن", "open paint" }, "open_app", "paint", "پینت"),
        // Sites
        (new[] { "گوگل رو باز کن", "وارد گوگل شو", "برو گوگل", "open google", "go to google" }, "open_url", "https://www.google.com", "گوگل"),
        (new[] { "یوتیوب رو باز کن", "وارد یوتیوب شو", "برو یوتیوب", "open youtube", "go to youtube" }, "open_url", "https://www.youtube.com", "یوتیوب"),
        (new[] { "گیت‌هاب رو باز کن", "گیت هاب رو باز کن", "open github" }, "open_url", "https://github.com", "گیت‌هاب"),
        (new[] { "تلگرام رو باز کن", "open telegram" }, "open_url", "https://web.telegram.org", "تلگرام"),
        (new[] { "اینستاگرام رو باز کن", "open instagram" }, "open_url", "https://www.instagram.com", "اینستاگرام"),
        // Instant hotkeys & media
        (new[] { "تب جدید باز کن", "تب جدید", "new tab" }, "hotkey", "ctrl+t", "تب جدید"),
        (new[] { "دسکتاپ رو نشون بده", "برو دسکتاپ", "show desktop" }, "hotkey", "win+d", "دسکتاپ"),
        (new[] { "پنجره بعدی", "آلت تب", "switch window" }, "hotkey", "alt+tab", "تغییر پنجره"),
        (new[] { "اسکرول پایین", "برو پایین", "scroll down" }, "scroll", "-6", "اسکرول پایین"),
        (new[] { "اسکرول بالا", "برو بالا", "scroll up" }, "scroll", "6", "اسکرول بالا"),
        (new[] { "صدا رو زیاد کن", "صدا زیاد", "volume up" }, "hotkey", "volumeup", "افزایش صدا"),
        (new[] { "صدا رو کم کن", "صدا کم", "volume down" }, "hotkey", "volumedown", "کاهش صدا"),
        (new[] { "سایلنت کن", "بی‌صدا کن", "mute volume" }, "hotkey", "volumemute", "میوت سیستم"),
        (new[] { "اینتر بزن", "press enter" }, "hotkey", "enter", "Enter"),
        (new[] { "کپی کن", "copy that" }, "hotkey", "ctrl+c", "Ctrl+C"),
        (new[] { "پیست کن", "جایگذاری کن", "paste it" }, "hotkey", "ctrl+v", "Ctrl+V"),
        (new[] { "رفرش کن", "refresh page" }, "hotkey", "f5", "F5"),
    };

    /// <summary>Scans the cumulative interim phrase and returns newly completed mid-sentence commands (deduplicated per turn).</summary>
    public List<InstantMatch> ScanInterim(string cumulative, StateStore store, out string? inlineDictationTail)
    {
        inlineDictationTail = null;
        var hits = new List<InstantMatch>();
        if (string.IsNullOrWhiteSpace(cumulative)) return hits;
        var low = cumulative.ToLowerInvariant();

        foreach (var (phrases, action, arg, label) in SimpleRules)
        {
            string key = $"{action}:{arg}";
            if (_firedInTurn.Contains(key)) continue;
            if (phrases.Any(p => low.Contains(p)))
            {
                _firedInTurn.Add(key);
                hits.Add(new InstantMatch(action, arg, label));
            }
        }

        // URL match mid-sentence when user says "وارد <domain> شو" / "open <domain>"
        var urlM = Regex.Match(low, @"(?:وارد|برو به|open|go to)\s+([a-z0-9-]+\.(?:com|org|net|ir|io|ai|dev))\b");
        if (urlM.Success)
        {
            string url = "https://" + urlM.Groups[1].Value;
            string key = $"open_url:{url}";
            if (_firedInTurn.Add(key)) hits.Add(new InstantMatch("open_url", url, urlM.Groups[1].Value));
        }

        // Saved workflow triggers
        foreach (var wf in store.ListWorkflows())
        {
            string key = $"wf:{wf.Id}";
            if (_firedInTurn.Contains(key)) continue;
            if (wf.Triggers.Any(t => t.Length >= 3 && low.Contains(t.ToLowerInvariant())))
            {
                _firedInTurn.Add(key);
                hits.Add(new InstantMatch("workflow", wf.Id, wf.Name));
            }
        }

        // Inline dictation trigger: "بنویس ..." / "تایپ کن ..." / "type ..."
        var dM = Regex.Match(cumulative, @"(?:بنویس|تایپ کن|type)\s+(.+)$", RegexOptions.IgnoreCase);
        if (dM.Success)
        {
            _dictationLatchedInTurn = true;
            inlineDictationTail = dM.Groups[1].Value;
        }
        else if (_dictationLatchedInTurn)
        {
            var tailM = Regex.Match(cumulative, @"(?:بنویس|تایپ کن|type)\s*(.*)$", RegexOptions.IgnoreCase);
            if (tailM.Success) inlineDictationTail = tailM.Groups[1].Value;
        }

        return hits;
    }

    public static (bool Ok, string Reply) ExecuteMatch(InstantMatch m, StopGate? stop)
    {
        switch (m.Action)
        {
            case "open_app":
                var r = Desktop.OpenApp(m.Arg);
                return (r.Ok, r.Ok ? $"باز شد: {m.Summary}" : r.Info);
            case "open_url":
                Desktop.OpenUrl(m.Arg);
                return (true, $"سایت باز شد: {m.Summary}");
            case "hotkey":
                Desktop.EnsureExternalForeground();
                if (m.Arg is "volumeup" or "volumedown") { for (int i = 0; i < 3; i++) Desktop.Hotkey(m.Arg, stop); }
                else Desktop.Hotkey(m.Arg, stop);
                return (true, $"کلید: {m.Summary}");
            case "scroll":
                Desktop.Scroll(int.Parse(m.Arg), 0, null, null, true, stop);
                return (true, m.Summary);
            default:
                return (false, "");
        }
    }

    /// <summary>Full offline command parser (works with zero internet / API).</summary>
    public static (bool Matched, bool Ok, string Reply, string? WorkflowId) ExecuteOffline(string text, StateStore store, StopGate? stop)
    {
        var raw = (text ?? "").Trim();
        if (raw.Length == 0) return (false, false, "فرمان خالی است.", null);
        store.ExtractPreferences(raw);
        var low = raw.ToLowerInvariant();

        var wf = store.FindWorkflow(raw);
        if (wf != null) return (true, true, $"اجرای زنجیرهٔ «{wf.Name}»...", wf.Id);

        if (low.Contains("ساعت چنده") || low.Contains("what time"))
            return (true, true, $"ساعت {DateTime.Now:HH:mm} است.", null);
        if (low.Contains("تاریخ امروز") || low.Contains("what date"))
            return (true, true, $"تاریخ امروز {DateTime.Now:yyyy-MM-dd} است.", null);
        if (low.Contains("لیست پنجره") || low.Contains("list windows"))
        {
            var ws = Desktop.ListWindows(10).Select(w => w.Title).ToArray();
            return (true, true, ws.Length > 0 ? "پنجره‌ها: " + string.Join("، ", ws.Take(5)) : "پنجره‌ای نیست.", null);
        }
        if (low.Contains("کلیپ‌بورد") || low.Contains("clipboard"))
        {
            var c = Desktop.ReadClipboard();
            return (true, true, c.Length > 0 ? "کلیپ‌بورد: " + (c.Length > 140 ? c[..140] : c) : "کلیپ‌بورد خالی است.", null);
        }
        if (low.Contains("وضعیت رم") || low.Contains("ram status"))
        {
            var sr = Desktop.RunPowerShell("$os=Get-CimInstance Win32_OperatingSystem; $d=Get-PSDrive C; Write-Output ('RAM Free: '+[math]::Round($os.FreePhysicalMemory/1MB,2)+'/'+[math]::Round($os.TotalVisibleMemorySize/1MB,2)+' GB | C: '+[math]::Round($d.Free/1GB,1)+' GB')", 10);
            return (true, sr.Ok, sr.Stdout.Trim(), null);
        }

        // Reuse instant rules
        var router = new InstantRouter();
        var hits = router.ScanInterim(raw, store, out var tail);
        if (hits.Count > 0)
        {
            var notes = new List<string>();
            foreach (var h in hits)
            {
                if (h.Action == "workflow") return (true, true, $"اجرای زنجیرهٔ «{h.Summary}»...", h.Arg);
                var (_, rep) = ExecuteMatch(h, stop);
                notes.Add(rep);
            }
            if (!string.IsNullOrEmpty(tail)) { Desktop.EnsureExternalForeground(); Desktop.TypeUnicode(tail, stop); notes.Add($"تایپ شد: {tail}"); }
            return (true, true, string.Join(" · ", notes), null);
        }
        if (!string.IsNullOrEmpty(tail))
        {
            Desktop.EnsureExternalForeground(); Desktop.TypeUnicode(tail, stop);
            return (true, true, $"تایپ شد: {tail}", null);
        }
        var mFocus = Regex.Match(raw, @"(?:فوکوس روی|برو روی|focus)\s+(.+)", RegexOptions.IgnoreCase);
        if (mFocus.Success)
        {
            var res = Desktop.FocusWindow(mFocus.Groups[1].Value.Trim());
            return (true, true, $"فوکوس: {mFocus.Groups[1].Value.Trim()}", null);
        }
        return (false, false, "در حالت آفلاین پشتیبانی نمی‌شود.", null);
    }
}
