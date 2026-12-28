using System.IO;
using System.Windows;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using GeminiLive.Core;
using WpfPoint = System.Windows.Point;
using MediaColor = System.Windows.Media.Color;

namespace GeminiLive.App;

public partial class FloatingOrbWindow : Window
{
    private readonly AgentEngine _engine;
    private readonly Action _showMain;
    private readonly DispatcherTimer _timer;
    private WpfPoint _dragStart;
    private bool _dragging;
    private bool _moved;
    private bool _expanded;
    private bool _pipOn;

    public FloatingOrbWindow(AgentEngine engine, Action showMain)
    {
        InitializeComponent();
        _engine = engine;
        _showMain = showMain;

        var wa = SystemParameters.WorkArea;
        Left = wa.Right - 82;
        Top = wa.Top + 120;
        Opacity = Math.Clamp(_engine.Settings.OrbOpacity, 0.55, 1.0);

        _engine.EnergyChanged += lvl => Dispatcher.Invoke(() =>
        {
            double s = 1.0 + Math.Min(0.22, lvl * 2.0);
            OrbPulse.ScaleX = s; OrbPulse.ScaleY = s;
        });
        _engine.StatusChanged += (mode, label) => Dispatcher.Invoke(() =>
        {
            OrbStatusText.Text = label;
            OrbDot.Fill = mode switch
            {
                "connected" => new SolidColorBrush(MediaColor.FromRgb(0x22, 0xE5, 0x8B)),
                "acting" => new SolidColorBrush(MediaColor.FromRgb(0x00, 0xE5, 0xFF)),
                "stopped" => new SolidColorBrush(MediaColor.FromRgb(0xFF, 0x4D, 0x7E)),
                _ => new SolidColorBrush(MediaColor.FromRgb(0x94, 0xA3, 0xB8)),
            };
            RefreshButtons();
        });
        _engine.SettingsChanged += () => Dispatcher.Invoke(RefreshButtons);

        _timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(750) };
        _timer.Tick += (_, _) =>
        {
            if (_engine.Recorder.IsRecording)
                RecTimerText.Text = $"● {_engine.Recorder.Elapsed:mm\\:ss}";
            else
                RecTimerText.Text = "";
            if (_pipOn && _expanded)
            {
                try
                {
                    var shot = Desktop.CaptureJpeg(420, 42);
                    var bi = new BitmapImage();
                    bi.BeginInit(); bi.StreamSource = new MemoryStream(shot.Jpeg); bi.CacheOption = BitmapCacheOption.OnLoad; bi.EndInit(); bi.Freeze();
                    PipImage.Source = bi;
                }
                catch { }
            }
        };
        _timer.Start();
        RefreshButtons();
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        // Prevent Floating Orb from EVER stealing focus from Telegram, Blender, Chrome, etc.!
        var hwnd = new WindowInteropHelper(this).Handle;
        int ex = Native.GetWindowLongW(hwnd, Native.GWL_EXSTYLE);
        Native.SetWindowLongW(hwnd, Native.GWL_EXSTYLE, ex | Native.WS_EX_NOACTIVATE);
    }

    private void RefreshButtons()
    {
        OrbCallBtn.Content = _engine.IsConnected ? "⏹ قطع" : "📞 تماس";
        OrbMicBtn.Content = _engine.Mic.Muted ? "🔇 میک" : "🎙️ میک";
        OrbSpkBtn.Content = _engine.Settings.SpeakerMuted ? "🔇 صدا" : "🔊 صدا";
        OrbVoiceBtn.Content = $"🗣 {(_engine.Settings.Voice.Length > 7 ? _engine.Settings.Voice[..7] : _engine.Settings.Voice)}";
        OrbRecBtn.Content = _engine.Recorder.IsRecording ? "⏹ توقف" : "⏺ فیلم";
        OrbPipBtn.Content = _pipOn ? "📺 بستن" : "📺 PiP";
        OrbExplainBtn.Content = _engine.Settings.ExplainMode ? "💬 توضیح" : "🤫 فقط‌اجرا";
    }

    private void Orb_MouseDown(object sender, MouseButtonEventArgs e)
    {
        _dragging = true;
        _moved = false;
        _dragStart = e.GetPosition(this);
        OrbButton.CaptureMouse();
    }

    private void Orb_MouseMove(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (!_dragging) return;
        var cur = e.GetPosition(this);
        if (Math.Abs(cur.X - _dragStart.X) > 4 || Math.Abs(cur.Y - _dragStart.Y) > 4)
        {
            _moved = true;
            Left += cur.X - _dragStart.X;
            Top += cur.Y - _dragStart.Y;
        }
    }

    private void Orb_MouseUp(object sender, MouseButtonEventArgs e)
    {
        if (!_dragging) return;
        _dragging = false;
        OrbButton.ReleaseMouseCapture();
        if (_moved)
        {
            // Magnetic snap to nearest left/right screen edge
            var wa = SystemParameters.WorkArea;
            double midX = Left + Width - 38;
            Left = midX < (wa.Left + wa.Width / 2.0) ? wa.Left - (Width - 76) : wa.Right - Width + 6;
            Top = Math.Clamp(Top, wa.Top + 6, wa.Bottom - 76);
            return;
        }
        _expanded = !_expanded;
        OrbPanel.Visibility = _expanded ? Visibility.Visible : Visibility.Collapsed;
        RefreshButtons();
    }

    private async void Call_Click(object sender, RoutedEventArgs e)
    {
        try { if (_engine.IsConnected) await _engine.DisconnectAsync(); else await _engine.ConnectAsync(); }
        catch (Exception ex) { OrbStatusText.Text = ex.Message; }
    }

    private void Mic_Click(object sender, RoutedEventArgs e) { _engine.Mic.Muted = !_engine.Mic.Muted; RefreshButtons(); }
    private void Speaker_Click(object sender, RoutedEventArgs e)
    {
        _engine.Settings.SpeakerMuted = !_engine.Settings.SpeakerMuted;
        _engine.Speaker.Muted = _engine.Settings.SpeakerMuted;
        if (_engine.Settings.SpeakerMuted) _engine.Speaker.Flush();
        ConfigStore.SaveSettings(_engine.Settings);
        RefreshButtons();
    }
    private async void Voice_Click(object sender, RoutedEventArgs e) { await _engine.CycleVoiceAsync(); RefreshButtons(); }
    private void Record_Click(object sender, RoutedEventArgs e)
    {
        if (_engine.Recorder.IsRecording) { var r = _engine.Recorder.Stop(); OrbStatusText.Text = r.Summary; }
        else { var r = _engine.Recorder.Start(15); OrbStatusText.Text = r.Ok ? $"در حال ضبط ({r.Mode})" : (r.Error ?? "خطا"); }
        RefreshButtons();
    }
    private void Pip_Click(object sender, RoutedEventArgs e)
    {
        _pipOn = !_pipOn;
        PipFrame.Visibility = _pipOn ? Visibility.Visible : Visibility.Collapsed;
        RefreshButtons();
    }
    private async void ShotAsk_Click(object sender, RoutedEventArgs e)
    {
        var p = ScreenRecorder.SaveScreenshot();
        OrbStatusText.Text = $"ذخیره: {Path.GetFileName(p)}";
        if (_engine.IsConnected) await _engine.SendTextAsync("صفحه الان را بررسی کن و اگر کاری نیمه‌تمام است کاملش کن.");
    }
    private async void CameraAsk_Click(object sender, RoutedEventArgs e)
    {
        OrbStatusText.Text = "در حال بررسی دوربین...";
        var res = await _engine.ExecuteToolAsync("inspect_camera", new System.Text.Json.Nodes.JsonObject { ["question"] = "این تصویر دوربین را کوتاه و دقیق فارسی توضیح بده." });
        OrbStatusText.Text = res["ok"]?.GetValue<bool>() == true ? "تحلیل دوربین ارسال شد ✓" : (res["error"]?.ToString() ?? "دوربین یافت نشد");
    }
    private void HideOrb_Click(object sender, RoutedEventArgs e) => Hide();
    private void Explain_Click(object sender, RoutedEventArgs e) { _engine.ApplyExplainMode(!_engine.Settings.ExplainMode); RefreshButtons(); }
    private void OpenMain_Click(object sender, RoutedEventArgs e) => _showMain();
    private void Stop_Click(object sender, RoutedEventArgs e) => _engine.Stop.Trigger("orb_emergency_stop");

    protected override void OnClosed(EventArgs e)
    {
        _timer.Stop();
        base.OnClosed(e);
    }
}
