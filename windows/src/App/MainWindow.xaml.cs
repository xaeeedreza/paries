using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using GeminiLive.Core;
using Microsoft.Win32;
using MediaColor = System.Windows.Media.Color;
using MediaBrushes = System.Windows.Media.Brushes;
using WpfButton = System.Windows.Controls.Button;
using WpfTextBox = System.Windows.Controls.TextBox;
using WpfMessageBox = System.Windows.MessageBox;
using WpfOrientation = System.Windows.Controls.Orientation;

namespace GeminiLive.App;

public partial class MainWindow : Window
{
    private const int HOTKEY_ID = 0x5741;
    private const int WM_HOTKEY = 0x0312;

    private readonly AppSettings _settings;
    private readonly AgentEngine _engine;
    private readonly DispatcherTimer _ambientTimer;
    private readonly string? _autoCapturePath;

    private ConfirmRequest? _activeConfirm;
    private TextBlock? _lastUserBubble;
    private TextBlock? _lastModelBubble;
    private (string B64, string Mime, string Name)? _attachImg;
    private (string B64, string Mime, string Name)? _attachAud;
    private string? _attachFilePath;
    private System.Windows.Forms.NotifyIcon? _tray;
    private FloatingOrbWindow? _orb;
    private bool _reallyClosing;

    public MainWindow(string? autoCapturePath = null)
    {
        InitializeComponent();
        _autoCapturePath = autoCapturePath;
        _settings = ConfigStore.LoadSettings();
        _engine = new AgentEngine(_settings);

        // Fit height nicely on 768p laptops
        var wa = SystemParameters.WorkArea;
        Height = Math.Min(736, Math.Max(610, wa.Height - 24));
        Top = wa.Top + 10;
        Left = wa.Left + 16;
        Topmost = _settings.PinTopmost;

        ApplyTheme(_settings.Theme);
        SyncToggleVisuals();
        BuildQuickTiles();
        RefreshKeyStatus();
        RefreshVoiceStatus();
        RefreshSyncStatus();
        RefreshAmbient();
        RenderTasks();
        HighlightDock("home");

        _engine.StatusChanged += (mode, label) => Dispatcher.Invoke(() => UpdateStatus(mode, label));
        _engine.Transcript += (role, text, append) => Dispatcher.Invoke(() => AddChat(role, text, append));
        _engine.TurnEnded += () => Dispatcher.Invoke(() => { _lastModelBubble = null; });
        _engine.EnergyChanged += lvl => Dispatcher.Invoke(() =>
        {
            double s = 1.0 + Math.Min(0.24, lvl * 2.2);
            OrbScale.ScaleX = s; OrbScale.ScaleY = s;
        });
        _engine.ScreenPreview += jpg => Dispatcher.Invoke(() => ShowPreview(jpg));
        _engine.LatencyNote += note => Dispatcher.Invoke(() => LatencyText.Text = note);
        _engine.ConfirmNeeded += req => Dispatcher.Invoke(() => ShowConfirm(req));
        _engine.SettingsChanged += () => Dispatcher.Invoke(SyncToggleVisuals);
        _engine.Store.Changed += () => Dispatcher.Invoke(() => { RenderTasks(); });

        _ambientTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(4) };
        _ambientTimer.Tick += (_, _) => RefreshAmbient();

        Loaded += MainWindow_Loaded;
        Closing += MainWindow_Closing;
    }

    private void MainWindow_Loaded(object sender, RoutedEventArgs e)
    {
        var hwnd = new WindowInteropHelper(this).Handle;
        Desktop.OwnWindow = hwnd;
        Desktop.StartForegroundTracking();

        var src = HwndSource.FromHwnd(hwnd);
        src?.AddHook(WndProc);
        Native.RegisterHotKey(hwnd, HOTKEY_ID, 0x0002 | 0x0001 | 0x0004 | 0x4000, 'Q'); // Ctrl+Alt+Shift+Q

        SetupTray();
        if (_autoCapturePath.IsNullOrEmpty() && _settings.ShowFloatingOrb)
            EnsureOrb(true);
        if (Desktop.IsAdmin())
        {
            AdminChip.Content = "🛡️ Admin";
            ElevateBtn.Visibility = Visibility.Collapsed;
        }
        else
        {
            AdminChip.Content = "🛡️ عادی";
        }
        RefreshAmbient();
        if (!_autoCapturePath.IsNullOrEmpty())
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(1400) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                CaptureSelf(_autoCapturePath!);
                System.Windows.Application.Current.Shutdown(0);
            };
            t.Start();
        }
    }

    private void CaptureSelf(string outPath)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(outPath)!);
        UpdateLayout();
        int pw = Math.Max(1, (int)Math.Ceiling(RootFrame.ActualWidth + 12));
        int ph = Math.Max(1, (int)Math.Ceiling(RootFrame.ActualHeight + 12));
        var rtb = new RenderTargetBitmap(pw, ph, 96, 96, PixelFormats.Pbgra32);
        rtb.Render(this);
        var enc = new PngBitmapEncoder();
        enc.Frames.Add(BitmapFrame.Create(rtb));
        using var fs = File.Create(outPath);
        enc.Save(fs);
    }

    private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WM_HOTKEY && wParam.ToInt32() == HOTKEY_ID)
        {
            _engine.Stop.Trigger("hotkey_ctrl_alt_shift_q");
            ResetStopBtn.Visibility = Visibility.Visible;
            handled = true;
        }
        return IntPtr.Zero;
    }

    private void SetupTray()
    {
        try
        {
            _tray = new System.Windows.Forms.NotifyIcon
            {
                Text = "Paries · پریس — دستیار صوتی لایو",
                Visible = true,
                Icon = System.Drawing.Icon.ExtractAssociatedIcon(Environment.ProcessPath!) ?? System.Drawing.SystemIcons.Application,
            };
            var menu = new System.Windows.Forms.ContextMenuStrip();
            menu.Items.Add("نمایش پنجره", null, (_, _) => Dispatcher.Invoke(() => { Show(); WindowState = WindowState.Normal; Activate(); }));
            menu.Items.Add("نمایش/مخفی کردن دکمه شناور", null, (_, _) => Dispatcher.Invoke(() => { _settings.ShowFloatingOrb = !_settings.ShowFloatingOrb; ConfigStore.SaveSettings(_settings); EnsureOrb(_settings.ShowFloatingOrb); SyncToggleVisuals(); }));
            menu.Items.Add("توقف اضطراری", null, (_, _) => Dispatcher.Invoke(() => _engine.Stop.Trigger("tray_stop")));
            menu.Items.Add("خروج کامل", null, (_, _) => Dispatcher.Invoke(() => { _reallyClosing = true; Close(); }));
            _tray.ContextMenuStrip = menu;
            _tray.DoubleClick += (_, _) => Dispatcher.Invoke(() => { Show(); WindowState = WindowState.Normal; Activate(); });
        }
        catch { }
    }

    private void EnsureOrb(bool show)
    {
        if (show)
        {
            if (_orb == null)
                _orb = new FloatingOrbWindow(_engine, () => { Show(); WindowState = WindowState.Normal; Activate(); });
            if (!_orb.IsVisible) _orb.Show();
        }
        else
        {
            try { _orb?.Hide(); } catch { }
        }
    }

    private async void MainWindow_Closing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        if (!_reallyClosing && _autoCapturePath.IsNullOrEmpty() && _settings.KeepAliveInBackground)
        {
            e.Cancel = true;
            Hide();
            if (_settings.ShowFloatingOrb) EnsureOrb(true);
            return;
        }
        _ambientTimer.Stop();
        try { _orb?.Close(); _orb = null; } catch { }
        try { Native.UnregisterHotKey(new WindowInteropHelper(this).Handle, HOTKEY_ID); } catch { }
        try { _tray?.Dispose(); } catch { }
        ConfigStore.SaveSettings(_settings);
        await _engine.DisposeAsync();
    }

    // -------------------------------------------------------------- Themes

    private void ApplyTheme(string name)
    {
        _settings.Theme = name;
        ConfigStore.SaveSettings(_settings);
        var r = System.Windows.Application.Current.Resources;
        void Set(string k, string hex) => r[k] = new SolidColorBrush((MediaColor)System.Windows.Media.ColorConverter.ConvertFromString(hex));

        switch (name)
        {
            case "obsidian":
                Set("BgCanvas", "#070C16"); Set("Surface", "#CC0E1626"); Set("SurfaceElev", "#EB152238");
                Set("Stroke", "#305EEAD4"); Set("StrokeStrong", "#7022D3EE"); Set("Accent", "#22D3EE"); Set("Accent2", "#34D399");
                break;
            case "aurora":
                Set("BgCanvas", "#0F223A"); Set("Surface", "#C8162C47"); Set("SurfaceElev", "#EA1E395A");
                Set("Stroke", "#3C7DD3FC"); Set("StrokeStrong", "#882DD4BF"); Set("Accent", "#38BDF8"); Set("Accent2", "#2DD4BF");
                break;
            case "nothing":
                Set("BgCanvas", "#09090B"); Set("Surface", "#E6141418"); Set("SurfaceElev", "#F51E1E24");
                Set("Stroke", "#2EFFFFFF"); Set("StrokeStrong", "#AAEF4444"); Set("Accent", "#EF4444"); Set("Accent2", "#FAFAFA");
                break;
            case "solar":
                Set("BgCanvas", "#16110D"); Set("Surface", "#D41F1914"); Set("SurfaceElev", "#EC2B221A");
                Set("Stroke", "#38FBBF24"); Set("StrokeStrong", "#99F59E0B"); Set("Accent", "#F59E0B"); Set("Accent2", "#34D399");
                break;
            default: // "harmony" — luminous Huawei azure/cyan/emerald glass matching Paries Liquid Glass icon
                Set("BgCanvas", "#073168"); Set("Surface", "#480A4485"); Set("SurfaceElev", "#BD0C57A3");
                Set("Stroke", "#70A5F3FC"); Set("StrokeStrong", "#DD00F0FF"); Set("Accent", "#00E5FF"); Set("Accent2", "#22E58B");
                break;
        }
    }

    private void Theme_Click(object sender, RoutedEventArgs e)
    {
        if (sender is WpfButton b && b.Tag is string t) { ApplyTheme(t); SyncToggleVisuals(); }
    }

    private void RefreshVoiceStatus()
    {
        if (VoiceStatusText != null)
            VoiceStatusText.Text = $"صدای فعال: {_settings.Voice} (در اتصال بعدی اعمال می‌شود)";
    }

    private void Voice_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not WpfButton b || b.Tag is not string v) return;
        _settings.Voice = v;
        ConfigStore.SaveSettings(_settings);
        RefreshVoiceStatus();
        AddChat("sys", $"🎙️ صدای پریس روی «{v}» تنظیم شد." + (_engine.IsConnected ? " برای اعمال، تماس را قطع و دوباره وصل کنید." : ""), false);
    }

    // -------------------------------------------------------------- Visual status & chat

    private void UpdateStatus(string mode, string label)
    {
        IslandText.Text = label;
        HeroSub.Text = label;
        var res = System.Windows.Application.Current.Resources;
        LiveDot.Fill = mode switch
        {
            "connected" => (System.Windows.Media.Brush)res["Accent2"],
            "acting" => (System.Windows.Media.Brush)res["Accent"],
            "stopped" => (System.Windows.Media.Brush)res["Danger"],
            _ => (System.Windows.Media.Brush)res["Muted"],
        };
        if (_engine.IsConnected)
        {
            ConnectBtn.Content = "قطع تماس";
            ConnectBtn.Background = new SolidColorBrush(MediaColor.FromRgb(0xE1, 0x1D, 0x48));
            ConnectBtn.Foreground = MediaBrushes.White;
        }
        else
        {
            ConnectBtn.Content = "شروع تماس";
            ConnectBtn.SetResourceReference(BackgroundProperty, "Accent");
            ConnectBtn.Foreground = new SolidColorBrush(MediaColor.FromRgb(0x04, 0x10, 0x19));
        }
        if (mode == "stopped") ResetStopBtn.Visibility = Visibility.Visible;
    }

    private void SyncToggleVisuals()
    {
        var accent = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Accent"];
        var accent2 = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Accent2"];
        var warn = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Warn"];
        var clear = new SolidColorBrush(MediaColor.FromArgb(0x14, 0xFF, 0xFF, 0xFF));

        ExplainBtn.Content = _settings.ExplainMode ? "💬 با توضیح" : "🤫 فقط اجرا";
        ExplainBtn.Background = _settings.ExplainMode ? accent : clear;
        ExplainBtn.Foreground = _settings.ExplainMode ? MediaBrushes.Black : MediaBrushes.White;

        InstantBtn.Background = _settings.InstantMode ? accent2 : clear;
        InstantBtn.Foreground = _settings.InstantMode ? MediaBrushes.Black : MediaBrushes.White;

        DictateBtn.Background = _settings.LiveDictation ? warn : clear;
        DictateBtn.Foreground = _settings.LiveDictation ? MediaBrushes.Black : MediaBrushes.White;

        SpeakerBtn.Content = _settings.SpeakerMuted ? "🔇" : "🔊";
        SpeakerBtn.Background = _settings.SpeakerMuted ? warn : clear;

        MicBtn.Content = _engine.Mic.Muted ? "🔇" : "🎙️";
        ScreenBtn.BorderBrush = _settings.ShareScreen ? accent2 : (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Stroke"];
        SafeLabel.Text = _settings.SafeMode ? "🛡️ ایمن: روشن" : "⚡ خودکار (بی‌وقفه)";
        SafeLabel.Foreground = _settings.SafeMode
            ? (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Accent2"]
            : (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Warn"];
        FastVadCheck.IsChecked = _settings.FastVad;
        SafeModeCheck.IsChecked = _settings.SafeMode;
        FloatingOrbCheck.IsChecked = _settings.ShowFloatingOrb;
        KeepAliveCheck.IsChecked = _settings.KeepAliveInBackground;
    }

    private void AddChat(string role, string text, bool append)
    {
        if (append && role == "user" && _lastUserBubble != null) { _lastUserBubble.Text += text; ChatScroll.ScrollToEnd(); return; }
        if (append && role == "model" && _lastModelBubble != null) { _lastModelBubble.Text += text; ChatScroll.ScrollToEnd(); return; }

        var bg = role switch
        {
            "user" => new SolidColorBrush(MediaColor.FromArgb(0x30, 0x22, 0xD3, 0xEE)),
            "model" => new SolidColorBrush(MediaColor.FromArgb(0x2A, 0xA7, 0x8B, 0xFA)),
            "instant" => new SolidColorBrush(MediaColor.FromArgb(0x30, 0x34, 0xD3, 0x99)),
            _ => MediaBrushes.Transparent,
        };
        var align = role switch
        {
            "user" => System.Windows.HorizontalAlignment.Left,
            "model" => System.Windows.HorizontalAlignment.Right,
            _ => System.Windows.HorizontalAlignment.Center,
        };

        var tb = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, FontSize = role == "sys" ? 10 : 11.4, Foreground = role == "sys" ? (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Muted"] : MediaBrushes.White };
        var b = new Border { Background = bg, CornerRadius = new CornerRadius(10), Padding = new Thickness(8, 4, 8, 4), Margin = new Thickness(0, 2, 0, 2), MaxWidth = 370, HorizontalAlignment = align, Child = tb };
        ChatPanel.Children.Add(b);
        if (ChatPanel.Children.Count > 120) ChatPanel.Children.RemoveAt(0);
        if (role == "user") { _lastUserBubble = tb; _lastModelBubble = null; }
        else if (role == "model") { _lastModelBubble = tb; _lastUserBubble = null; }
        else { _lastModelBubble = null; _lastUserBubble = null; }
        ChatScroll.ScrollToEnd();
    }

    private void ShowPreview(byte[] jpg)
    {
        try
        {
            var bi = new BitmapImage();
            bi.BeginInit();
            bi.StreamSource = new MemoryStream(jpg);
            bi.CacheOption = BitmapCacheOption.OnLoad;
            bi.EndInit();
            bi.Freeze();
            AmbImg.Source = bi;
            AmbImg.Visibility = Visibility.Visible;
            AmbPlaceholder.Visibility = Visibility.Collapsed;
        }
        catch { }
    }

    private void BuildQuickTiles()
    {
        QuickGrid.Children.Clear();
        var items = new (string Icon, string Label, string Target, bool IsUrl)[]
        {
            ("📝", "نوت‌پد", "notepad", false), ("🌐", "کروم", "chrome", false),
            ("💻", "ترمینال", "terminal", false), ("🧮", "ماشین‌حساب", "calc", false),
            ("📁", "فایل‌ها", "explorer", false), ("⚙️", "تنظیمات", "settings", false),
            ("📊", "تسک‌منیجر", "taskmgr", false), ("🔍", "گوگل", "https://www.google.com", true),
        };
        foreach (var it in items)
        {
            var b = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PillBtn"], Content = $"{it.Icon}\n{it.Label}", Margin = new Thickness(2), Padding = new Thickness(2, 5, 2, 5), FontSize = 10 };
            b.Click += (_, _) =>
            {
                if (it.IsUrl) Desktop.OpenUrl(it.Target);
                else Desktop.OpenApp(it.Target);
                AddChat("instant", $"⚡ {it.Label}", false);
            };
            var ctx = new System.Windows.Controls.ContextMenu();
            var mOpen = new System.Windows.Controls.MenuItem { Header = "اجرای فوری" };
            mOpen.Click += (_, _) => { if (it.IsUrl) Desktop.OpenUrl(it.Target); else Desktop.OpenApp(it.Target); };
            var mFocus = new System.Windows.Controls.MenuItem { Header = "فوکوس پنجره" };
            mFocus.Click += (_, _) => Desktop.FocusWindow(it.Target);
            ctx.Items.Add(mOpen); ctx.Items.Add(mFocus);
            b.ContextMenu = ctx;
            QuickGrid.Children.Add(b);
        }
    }

    // -------------------------------------------------------------- Confirmation

    private void ShowConfirm(ConfirmRequest req)
    {
        _activeConfirm = req;
        ConfirmTitle.Text = $"تأیید لازم: {req.Title}";
        ConfirmDetail.Text = req.Detail;
        ConfirmSheet.Visibility = Visibility.Visible;
        UpdateStatus("acting", "منتظر تأیید شما...");
    }

    private void Approve_Click(object sender, RoutedEventArgs e)
    {
        _activeConfirm?.Tcs.TrySetResult(true);
        _activeConfirm = null;
        ConfirmSheet.Visibility = Visibility.Collapsed;
    }

    private void Deny_Click(object sender, RoutedEventArgs e)
    {
        _activeConfirm?.Tcs.TrySetResult(false);
        _activeConfirm = null;
        ConfirmSheet.Visibility = Visibility.Collapsed;
    }

    // -------------------------------------------------------------- Controls

    private void Header_Drag(object sender, MouseButtonEventArgs e)
    {
        if (e.LeftButton == MouseButtonState.Pressed) DragMove();
    }
    private void MinBtn_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;
    private void CloseBtn_Click(object sender, RoutedEventArgs e) => Close();
    private void PinBtn_Click(object sender, RoutedEventArgs e)
    {
        Topmost = !Topmost;
        _settings.PinTopmost = Topmost;
        ConfigStore.SaveSettings(_settings);
        PinBtn.Content = Topmost ? "📍" : "📌";
    }

    private async void ConnectBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (_engine.IsConnected) await _engine.DisconnectAsync();
            else await _engine.ConnectAsync();
        }
        catch (Exception ex) { UpdateStatus("", "خطای اتصال"); AddChat("sys", ex.Message, false); }
    }

    private void MicBtn_Click(object sender, RoutedEventArgs e) { _engine.Mic.Muted = !_engine.Mic.Muted; SyncToggleVisuals(); }
    private void SpeakerBtn_Click(object sender, RoutedEventArgs e)
    {
        _settings.SpeakerMuted = !_settings.SpeakerMuted;
        _engine.Speaker.Muted = _settings.SpeakerMuted;
        if (_settings.SpeakerMuted) _engine.Speaker.Flush();
        ConfigStore.SaveSettings(_settings);
        SyncToggleVisuals();
    }
    private void ScreenBtn_Click(object sender, RoutedEventArgs e)
    {
        _settings.ShareScreen = !_settings.ShareScreen;
        ConfigStore.SaveSettings(_settings);
        SyncToggleVisuals();
    }
    private void ExplainBtn_Click(object sender, RoutedEventArgs e) { _engine.ApplyExplainMode(!_settings.ExplainMode); SyncToggleVisuals(); }
    private void InstantBtn_Click(object sender, RoutedEventArgs e)
    {
        _settings.InstantMode = !_settings.InstantMode;
        ConfigStore.SaveSettings(_settings);
        SyncToggleVisuals();
    }
    private void DictateBtn_Click(object sender, RoutedEventArgs e)
    {
        _settings.LiveDictation = !_settings.LiveDictation;
        ConfigStore.SaveSettings(_settings);
        AgentLog.Write("DICTATE", $"User toggled LiveDictation={_settings.LiveDictation}");
        SyncToggleVisuals();
        AddChat("sys", _settings.LiveDictation
            ? "✍️ املای آنی روشن شد — دستورات آنی موقتاً متوقف است و هر کلمه در برنامه‌های متنی تایپ می‌شود (روی بلندر/بازی خودکار متوقف است)."
            : "✍️ املای آنی خاموش شد — دستورات آنی فعال است.", false);
    }
    private void SafeToggle_Click(object sender, MouseButtonEventArgs e)
    {
        _settings.SafeMode = !_settings.SafeMode;
        ConfigStore.SaveSettings(_settings);
        SyncToggleVisuals();
    }
    private void SpeedCheck_Click(object sender, RoutedEventArgs e)
    {
        _settings.FastVad = FastVadCheck.IsChecked == true;
        _settings.SafeMode = SafeModeCheck.IsChecked == true;
        _settings.ShowFloatingOrb = FloatingOrbCheck.IsChecked == true;
        _settings.KeepAliveInBackground = KeepAliveCheck.IsChecked == true;
        EnsureOrb(_settings.ShowFloatingOrb);
        ConfigStore.SaveSettings(_settings);
        SyncToggleVisuals();
    }
    private void StopBtn_Click(object sender, RoutedEventArgs e) => _engine.Stop.Trigger("ui_stop_button");
    private void ResetStop_Click(object sender, RoutedEventArgs e) { _engine.Stop.Reset(); ResetStopBtn.Visibility = Visibility.Collapsed; UpdateStatus(_engine.IsConnected ? "connected" : "", _engine.IsConnected ? "متصل" : "آماده اتصال"); }
    private void ClearChat_Click(object sender, RoutedEventArgs e) { ChatPanel.Children.Clear(); _lastUserBubble = null; _lastModelBubble = null; }

    private void AdminChip_Click(object sender, RoutedEventArgs e)
    {
        if (Desktop.IsAdmin()) { WpfMessageBox.Show("اپلیکیشن با دسترسی Administrator در حال اجراست.", "Admin"); return; }
        try
        {
            var psi = new ProcessStartInfo(Environment.ProcessPath!) { UseShellExecute = true, Verb = "runas" };
            Process.Start(psi);
        }
        catch (Exception ex) { AddChat("sys", "UAC لغو شد: " + ex.Message, false); }
    }

    // -------------------------------------------------------------- Ambient & Attachments & Composer

    private void RefreshAmbient()
    {
        var aw = Desktop.ActiveWindow();
        var (w, h) = Desktop.ScreenSize();
        var (cx, cy) = Desktop.CursorPos();
        AmbWinText.Text = aw != null && !string.IsNullOrWhiteSpace(aw.Title) ? $"{aw.Process}: {aw.Title}" : "پنجره فعال: —";
        AmbMetaText.Text = $"{w}×{h} | ({cx},{cy}) | Mem: {_engine.Store.ListMemories().Count}";
        if (_settings.AmbientOn) ShowPreview(Desktop.CaptureJpeg(480, 48).Jpeg);
    }
    private void RefreshAmbient_Click(object sender, MouseButtonEventArgs e) { ShowPreview(Desktop.CaptureJpeg(480, 52).Jpeg); RefreshAmbient(); }
    private void AmbToggle_Click(object sender, RoutedEventArgs e)
    {
        _settings.AmbientOn = !_settings.AmbientOn;
        AmbToggleBtn.Content = _settings.AmbientOn ? "پایش: روشن" : "پایش: خاموش";
        if (_settings.AmbientOn) { _ambientTimer.Start(); RefreshAmbient(); } else _ambientTimer.Stop();
    }

    private void AttachImg_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog { Filter = "Images|*.png;*.jpg;*.jpeg;*.webp" };
        if (dlg.ShowDialog() == true)
        {
            var b = File.ReadAllBytes(dlg.FileName);
            string mime = Path.GetExtension(dlg.FileName).ToLowerInvariant() == ".png" ? "image/png" : "image/jpeg";
            _attachImg = (Convert.ToBase64String(b), mime, Path.GetFileName(dlg.FileName));
            UpdateAttachInfo();
        }
    }
    private void AttachAud_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog { Filter = "Audio|*.wav;*.mp3;*.ogg;*.m4a;*.webm" };
        if (dlg.ShowDialog() == true)
        {
            var b = File.ReadAllBytes(dlg.FileName);
            string ext = Path.GetExtension(dlg.FileName).TrimStart('.').ToLowerInvariant();
            string mime = ext == "mp3" ? "audio/mpeg" : $"audio/{ext}";
            _attachAud = (Convert.ToBase64String(b), mime, Path.GetFileName(dlg.FileName));
            UpdateAttachInfo();
        }
    }
    private void AttachFile_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog { Filter = "All Media & Files|*.mp4;*.mov;*.webm;*.mkv;*.pdf;*.txt;*.md;*.py;*.cs;*.js;*.ts;*.json;*.html;*.css;*.png;*.jpg|All|*.*" };
        if (dlg.ShowDialog() == true)
        {
            _attachFilePath = dlg.FileName;
            UpdateAttachInfo();
        }
    }
    private async void GenImageBtn_Click(object sender, RoutedEventArgs e)
    {
        var prompt = CmdBox.Text.Trim();
        if (prompt.Length == 0) { AddChat("sys", "ابتدا توضیح تصویر مورد نظر را داخل کادر بنویسید و بعد 🎨 را بزنید.", false); return; }
        CmdBox.Text = "";
        AddChat("user", $"🎨 ساخت عکس: {prompt}", false);
        var r = await MediaAiService.GenerateImageAsync(prompt, _settings.AiProvider);
        AddChat(r.Ok ? "model" : "sys", r.Ok ? $"🎨 [{r.Provider}] {r.Text}" : $"⚠️ {r.Error}", false);
    }
    private void UpdateAttachInfo()
    {
        var parts = new List<string>();
        if (_attachImg != null) parts.Add("🖼️ " + _attachImg.Value.Name);
        if (_attachAud != null) parts.Add("🎧 " + _attachAud.Value.Name);
        if (_attachFilePath != null) parts.Add("📎 " + Path.GetFileName(_attachFilePath));
        AttachInfo.Text = string.Join("  +  ", parts);
        AttachInfo.Visibility = parts.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private async void SendBtn_Click(object sender, RoutedEventArgs e) => await SubmitComposerAsync();
    private async void CmdBox_KeyDown(object sender, System.Windows.Input.KeyEventArgs e) { if (e.Key == Key.Enter) await SubmitComposerAsync(); }

    private async Task SubmitComposerAsync()
    {
        var txt = CmdBox.Text.Trim();
        CmdBox.Text = "";
        if (_attachFilePath != null)
        {
            var fp = _attachFilePath; _attachFilePath = null; UpdateAttachInfo();
            AddChat("user", $"📎 {Path.GetFileName(fp)}\n{txt}", false);
            var t = _engine.Store.AddTask("تحلیل فایل/ویدیو", "multimodal");
            var mr = await MediaAiService.AnalyzeMediaAsync(txt, fp, _settings.AiProvider);
            _engine.Store.UpdateTask(t, mr.Ok ? "completed" : "failed", 100, mr.Ok ? mr.Provider : (mr.Error ?? "error"));
            AddChat(mr.Ok ? "model" : "sys", mr.Ok ? $"[{mr.Provider}]\n{mr.Text}" : $"⚠️ {mr.Error}", false);
            return;
        }
        if (_attachImg != null || _attachAud != null)
        {
            var img = _attachImg; var aud = _attachAud;
            _attachImg = null; _attachAud = null; UpdateAttachInfo();
            AddChat("user", string.IsNullOrEmpty(txt) ? "تحلیل همزمان تصویر و صدا" : txt, false);
            var t = _engine.Store.AddTask("تحلیل چندوجهی", "multimodal");
            try
            {
                if (_settings.AiProvider == "openai" && img != null && aud == null)
                {
                    var cr = await MediaAiService.AskOpenAiAsync(txt, img.Value.B64, img.Value.Mime);
                    _engine.Store.UpdateTask(t, cr.Ok ? "completed" : "failed", 100, cr.Ok ? cr.Provider : (cr.Error ?? ""));
                    AddChat(cr.Ok ? "model" : "sys", cr.Ok ? $"[{cr.Provider}]\n{cr.Text}" : $"⚠️ {cr.Error}", false);
                    return;
                }
                var (r, _) = await _engine.Vision.AnalyzeAsync(txt, img?.B64, img?.Mime ?? "image/jpeg", aud?.B64, aud?.Mime ?? "audio/wav");
                _engine.Store.UpdateTask(t, "completed", 100, r.Model, r.ElapsedMs);
                AddChat("model", r.Text, false);
            }
            catch (Exception ex) { _engine.Store.UpdateTask(t, "failed", 100, ex.Message); AddChat("sys", ex.Message, false); }
            return;
        }
        if (txt.Length == 0) return;
        if (_settings.AiProvider == "openai")
        {
            AddChat("user", txt, false);
            var cr = await MediaAiService.AskOpenAiAsync(txt);
            AddChat(cr.Ok ? "model" : "sys", cr.Ok ? $"[{cr.Provider}]\n{cr.Text}" : $"⚠️ {cr.Error}", false);
            return;
        }
        await _engine.SendTextAsync(txt);
    }

    // -------------------------------------------------------------- Dock / Tabs

    private void Dock_Click(object sender, RoutedEventArgs e)
    {
        if (sender is WpfButton b && b.Tag is string tab) HighlightDock(tab);
    }

    private void HighlightDock(string tab)
    {
        ViewHome.Visibility = tab == "home" ? Visibility.Visible : Visibility.Collapsed;
        ViewTasks.Visibility = tab == "tasks" ? Visibility.Visible : Visibility.Collapsed;
        ViewWorkflows.Visibility = tab == "workflows" ? Visibility.Visible : Visibility.Collapsed;
        ViewMemory.Visibility = tab == "memory" ? Visibility.Visible : Visibility.Collapsed;
        ViewSettings.Visibility = tab == "settings" ? Visibility.Visible : Visibility.Collapsed;

        var elev = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["SurfaceElev"];
        var clear = MediaBrushes.Transparent;
        DockHome.Background = tab == "home" ? elev : clear;
        DockTasks.Background = tab == "tasks" ? elev : clear;
        DockWf.Background = tab == "workflows" ? elev : clear;
        DockMem.Background = tab == "memory" ? elev : clear;
        DockSet.Background = tab == "settings" ? elev : clear;

        if (tab == "tasks") RenderTasks();
        if (tab == "workflows") RenderWorkflows();
        if (tab == "memory") RenderMemory();
        if (tab == "settings") { RefreshKeyStatus(); RefreshVoiceStatus(); RefreshSyncStatus(); }
    }

    // -------------------------------------------------------------- Tasks / Workflows / Memory

    private void RenderTasks()
    {
        var snap = _engine.Store.Snapshot().Tasks;
        StatRun.Text = snap.Count(t => t.Status == "running").ToString();
        StatOk.Text = snap.Count(t => t.Status == "completed").ToString();
        StatErr.Text = snap.Count(t => t.Status is "failed" or "stopped").ToString();
        TasksPanel.Children.Clear();
        foreach (var t in snap.Take(25))
        {
            var sp = new StackPanel();
            sp.Children.Add(new TextBlock { Text = $"{t.Title}  [{t.Status}]  {(t.ElapsedMs > 0 ? t.ElapsedMs + "ms" : "")}", FontWeight = FontWeights.Bold, FontSize = 11 });
            sp.Children.Add(new System.Windows.Controls.ProgressBar { Value = t.Progress, Maximum = 100, Height = 5, Margin = new Thickness(0, 4, 0, 3) });
            sp.Children.Add(new TextBlock { Text = t.Detail, FontSize = 9.8, Foreground = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Muted"], TextWrapping = TextWrapping.Wrap, MaxHeight = 36 });
            var fb = new StackPanel { Orientation = WpfOrientation.Horizontal, Margin = new Thickness(0, 3, 0, 0) };
            var up = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PillBtn"], Content = "👍", Padding = new Thickness(7, 2, 7, 2), FontSize = 10, Margin = new Thickness(0, 0, 4, 0) };
            var dn = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PillBtn"], Content = "👎", Padding = new Thickness(7, 2, 7, 2), FontSize = 10 };
            up.Click += (_, _) => _engine.Store.RecordFeedback(1, t.Id, t.Title);
            dn.Click += (_, _) => _engine.Store.RecordFeedback(-1, t.Id, t.Title);
            fb.Children.Add(up); fb.Children.Add(dn); sp.Children.Add(fb);
            TasksPanel.Children.Add(new Border { Style = (Style)System.Windows.Application.Current.Resources["GlassCard"], Child = sp });
        }
    }

    private void RenderWorkflows()
    {
        WfPanel.Children.Clear();
        foreach (var wf in _engine.Store.ListWorkflows())
        {
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var sp = new StackPanel();
            sp.Children.Add(new TextBlock { Text = $"⌘ {wf.Name} ({wf.Steps.Count})", FontWeight = FontWeights.Bold, FontSize = 11.5 });
            sp.Children.Add(new TextBlock { Text = wf.Description.Length > 0 ? wf.Description : string.Join(" · ", wf.Triggers), FontSize = 10, Foreground = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Muted"] });
            Grid.SetColumn(sp, 0);
            var run = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PrimaryBtn"], Content = "اجرا", Padding = new Thickness(10, 4, 10, 4), Margin = new Thickness(4, 0, 0, 0) };
            run.Click += async (_, _) => { HighlightDock("tasks"); await _engine.RunWorkflowAsync(wf); };
            Grid.SetColumn(run, 1);
            var del = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PillBtn"], Content = "✕", Padding = new Thickness(7, 4, 7, 4), Margin = new Thickness(4, 0, 0, 0) };
            del.Click += (_, _) => { _engine.Store.DeleteWorkflow(wf.Id); RenderWorkflows(); };
            Grid.SetColumn(del, 2);
            g.Children.Add(sp); g.Children.Add(run); g.Children.Add(del);
            WfPanel.Children.Add(new Border { Style = (Style)System.Windows.Application.Current.Resources["GlassCard"], Child = g });
        }
    }

    private void SaveWf_Click(object sender, RoutedEventArgs e)
    {
        var name = WfNameBox.Text.Trim();
        var app = WfStepAppBox.Text.Trim();
        if (name.Length == 0 || app.Length == 0) return;
        var args = System.Text.Json.JsonSerializer.Deserialize<Dictionary<string, System.Text.Json.JsonElement>>(System.Text.Json.JsonSerializer.Serialize(new { target = app }))!;
        _engine.Store.SaveWorkflow(new WorkflowDef
        {
            Name = name,
            Triggers = WfTriggerBox.Text.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList(),
            Steps = new() { new() { Tool = "open_app", Label = app, Args = args } },
        });
        WfNameBox.Text = ""; WfTriggerBox.Text = "";
        RenderWorkflows();
    }

    private void RenderMemory()
    {
        var snap = _engine.Store.Snapshot();
        var peak = _engine.Store.PeakHour();
        PeakText.Text = peak.HasValue ? $"اوج: {peak}:00" : "—";
        SparkGrid.Children.Clear();
        int max = Math.Max(1, snap.HourHistogram.Max());
        for (int h = 0; h < 24; h++)
        {
            double pct = snap.HourHistogram[h] / (double)max;
            SparkGrid.Children.Add(new Border
            {
                Background = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Accent"],
                CornerRadius = new CornerRadius(2), Margin = new Thickness(1, 0, 1, 0),
                Height = Math.Max(3, pct * 36), VerticalAlignment = VerticalAlignment.Bottom,
                ToolTip = $"{h}:00 — {snap.HourHistogram[h]}",
            });
        }

        WeightsPanel.Children.Clear();
        foreach (var (k, w) in snap.Weights)
        {
            var row = new StackPanel { Margin = new Thickness(0, 0, 0, 4) };
            row.Children.Add(new TextBlock { Text = $"{k}: {w.Value:F2} (👍{w.Pos} 👎{w.Neg})", FontSize = 10, Foreground = (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Muted"] });
            var sl = new Slider { Minimum = 0.05, Maximum = 1.0, Value = w.Value };
            string key = k;
            sl.ValueChanged += (_, ev) => { if (Math.Abs(ev.NewValue - ev.OldValue) >= 0.04) _engine.Store.SetWeight(key, ev.NewValue); };
            row.Children.Add(sl);
            WeightsPanel.Children.Add(row);
        }

        MemPanel.Children.Clear();
        foreach (var m in snap.Memories)
        {
            var g = new Grid { Margin = new Thickness(0, 2, 0, 2) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new TextBlock { Text = $"{m.Key}: {m.Value}", FontSize = 11, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center });
            var del = new WpfButton { Style = (Style)System.Windows.Application.Current.Resources["PillBtn"], Content = "✕", Padding = new Thickness(6, 2, 6, 2), FontSize = 10 };
            del.Click += (_, _) => { _engine.Store.DeleteMemory(m.Id); RenderMemory(); };
            Grid.SetColumn(del, 1); g.Children.Add(del);
            MemPanel.Children.Add(g);
        }
    }

    private void AddMem_Click(object sender, RoutedEventArgs e)
    {
        if (MemKeyBox.Text.Trim().Length == 0 || MemValBox.Text.Trim().Length == 0) return;
        _engine.Store.UpsertMemory(MemKeyBox.Text, MemValBox.Text);
        MemKeyBox.Text = ""; MemValBox.Text = "";
        RenderMemory();
    }

    // -------------------------------------------------------------- Settings: API Key & Sync

    private void RefreshKeyStatus()
    {
        var (ok, src, masked) = ConfigStore.GetKeyStatus();
        KeyStatusText.Text = ok ? $"✓ وضعیت Gemini: {src} · {masked}" : "کلید Gemini تنظیم نشده است.";
        KeyStatusText.Foreground = ok ? new SolidColorBrush(MediaColor.FromRgb(0x22, 0xE5, 0x8B)) : new SolidColorBrush(MediaColor.FromRgb(0xFB, 0xBF, 0x24));

        var (ook, osrc, omasked) = ConfigStore.GetOpenAiKeyStatus();
        if (OaiStatusText != null)
        {
            OaiStatusText.Text = ook ? $"✓ وضعیت ChatGPT: {osrc} · {omasked}" : "کلید OpenAI وارد نشده (اختیاری).";
            OaiStatusText.Foreground = ook ? new SolidColorBrush(MediaColor.FromRgb(0x22, 0xE5, 0x8B)) : (System.Windows.Media.Brush)System.Windows.Application.Current.Resources["Muted"];
        }
        if (ProviderStatusText != null)
            ProviderStatusText.Text = $"موتور فعال: {(_settings.AiProvider == "openai" ? "ChatGPT (OpenAI)" : _settings.AiProvider == "gemini" ? "Gemini" : "خودکار (Gemini + ChatGPT)")}";
        if (VoiceEngineStatusText != null)
            VoiceEngineStatusText.Text = $"تماس صوتی: {(_settings.VoiceEngine == "openai" ? "فقط OpenAI Realtime" : _settings.VoiceEngine == "gemini" ? "فقط Gemini Live" : "دوکاناله خودکار")}";
        if (UseRelayCheck != null) UseRelayCheck.IsChecked = _settings.UseRelay;
        if (RelayUrlBox != null && string.IsNullOrEmpty(RelayUrlBox.Text)) RelayUrlBox.Text = _settings.RelayUrl;
    }

    private void VoiceEngine_Click(object sender, RoutedEventArgs e)
    {
        if (sender is WpfButton b && b.Tag is string ve)
        {
            _settings.VoiceEngine = ve;
            ConfigStore.SaveSettings(_settings);
            RefreshKeyStatus();
        }
    }
    private void RelayCheck_Click(object sender, RoutedEventArgs e)
    {
        _settings.UseRelay = UseRelayCheck.IsChecked == true;
        ConfigStore.SaveSettings(_settings);
        RelayStatusText.Text = _settings.UseRelay ? $"وضعیت: Relay فعال ({_settings.RelayUrl})" : "وضعیت: مستقیم";
    }
    private async void SaveRelay_Click(object sender, RoutedEventArgs e)
    {
        _settings.RelayUrl = RelayUrlBox.Text.Trim().TrimEnd('/');
        _settings.UseRelay = UseRelayCheck.IsChecked == true;
        if (!string.IsNullOrWhiteSpace(RelayTokenBox.Password)) { ConfigStore.SaveRelayToken(RelayTokenBox.Password); RelayTokenBox.Password = ""; }
        ConfigStore.SaveSettings(_settings);
        var (ok, msg) = await ConfigStore.TestRelayAsync(_settings.RelayUrl);
        RelayStatusText.Text = (ok ? "✓ " : "✗ ") + msg;
        RelayStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
    }
    private async void TestRelay_Click(object sender, RoutedEventArgs e)
    {
        var url = string.IsNullOrWhiteSpace(RelayUrlBox.Text) ? _settings.RelayUrl : RelayUrlBox.Text;
        RelayStatusText.Text = "در حال تست Relay...";
        var (ok, msg) = await ConfigStore.TestRelayAsync(url);
        RelayStatusText.Text = (ok ? "✓ " : "✗ ") + msg;
        RelayStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
    }
    private async void SaveKey_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var candidate = ApiPassBox.Password;
            ConfigStore.SaveApiKey(candidate);
            ApiPassBox.Password = "";
            RefreshKeyStatus();
            var (ok, msg) = await ConfigStore.TestApiKeyAsync();
            KeyStatusText.Text = (ok ? "✓ ذخیره و تأیید شد · " : "✗ ذخیره شد اما خطا: ") + msg;
            KeyStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
        }
        catch (Exception ex)
        {
            KeyStatusText.Text = "✗ خطا: " + ex.Message;
            KeyStatusText.Foreground = new SolidColorBrush(MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
        }
    }
    private async void TestKey_Click(object sender, RoutedEventArgs e)
    {
        KeyStatusText.Text = "در حال تست...";
        var (ok, msg) = await ConfigStore.TestApiKeyAsync(ApiPassBox.Password);
        KeyStatusText.Text = (ok ? "✓ " : "✗ ") + msg;
        KeyStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
    }
    private void ClearKey_Click(object sender, RoutedEventArgs e) { ConfigStore.ClearApiKey(); RefreshKeyStatus(); }

    private async void SaveOai_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            ConfigStore.SaveOpenAiKey(OaiPassBox.Password);
            OaiPassBox.Password = "";
            RefreshKeyStatus();
            var (ok, msg) = await ConfigStore.TestOpenAiKeyAsync();
            OaiStatusText.Text = (ok ? "✓ ذخیره و تأیید شد · " : "✗ ذخیره شد اما خطا: ") + msg;
            OaiStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
        }
        catch (Exception ex)
        {
            OaiStatusText.Text = "✗ خطا: " + ex.Message;
            OaiStatusText.Foreground = new SolidColorBrush(MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
        }
    }
    private async void TestOai_Click(object sender, RoutedEventArgs e)
    {
        OaiStatusText.Text = "در حال تست OpenAI...";
        var (ok, msg) = await ConfigStore.TestOpenAiKeyAsync(OaiPassBox.Password);
        OaiStatusText.Text = (ok ? "✓ " : "✗ ") + msg;
        OaiStatusText.Foreground = new SolidColorBrush(ok ? MediaColor.FromRgb(0x22, 0xE5, 0x8B) : MediaColor.FromRgb(0xFF, 0x6B, 0x8A));
    }
    private void ClearOai_Click(object sender, RoutedEventArgs e) { ConfigStore.ClearOpenAiKey(); RefreshKeyStatus(); }
    private void Provider_Click(object sender, RoutedEventArgs e)
    {
        if (sender is WpfButton b && b.Tag is string p)
        {
            _settings.AiProvider = p;
            ConfigStore.SaveSettings(_settings);
            RefreshKeyStatus();
        }
    }

    private void RefreshSyncStatus()
    {
        var cs = StateStore.DetectCloudFolders();
        SyncStatusText.Text = cs.Count > 0 ? $"ابر شناسایی‌شده: {cs[0].Provider} ({cs[0].BundlePath})" : "پوشه ابری محلی یافت نشد.";
    }
    private void SyncPush_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var cs = StateStore.DetectCloudFolders();
            if (cs.Count == 0) { SyncStatusText.Text = "پوشه ابری یافت نشد."; return; }
            var blob = _engine.Store.ExportEncrypted(SyncPassBox.Password);
            Directory.CreateDirectory(Path.GetDirectoryName(cs[0].BundlePath)!);
            File.WriteAllBytes(cs[0].BundlePath, blob);
            SyncStatusText.Text = $"✓ ارسال رمزنگاری‌شده انجام شد ({blob.Length} بایت)";
        }
        catch (Exception ex) { SyncStatusText.Text = "✗ " + ex.Message; }
    }
    private void SyncPull_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var cs = StateStore.DetectCloudFolders();
            if (cs.Count == 0 || !File.Exists(cs[0].BundlePath)) { SyncStatusText.Text = "فایل همگام‌سازی یافت نشد."; return; }
            var (m, w) = _engine.Store.ImportEncrypted(File.ReadAllBytes(cs[0].BundlePath), SyncPassBox.Password);
            SyncStatusText.Text = $"✓ بازیابی شد: {m} حافظه، {w} زنجیره";
        }
        catch (Exception ex) { SyncStatusText.Text = "✗ " + ex.Message; }
    }
}

internal static class StringExt { public static bool IsNullOrEmpty(this string? s) => string.IsNullOrEmpty(s); }
