using Avalonia;
using Avalonia.Controls;
using Avalonia.Layout;
using Avalonia.Media;
using Avalonia.Platform.Storage;

namespace Paries.Linux;

public sealed class MainWindow : Window
{
    private readonly LinuxVault _vault = LinuxVault.Load();
    private readonly LinuxAiBridge _ai = new();
    private readonly TextBlock _statusText;
    private readonly TextBox _chatLog;
    private readonly TextBox _input;
    private readonly TextBox _gemKey;
    private readonly TextBox _oaiKey;
    private readonly TextBox _claudeKey;
    private readonly TextBox _relayUrl;
    private readonly TextBox _relayTok;
    private readonly CheckBox _useRelay;
    private readonly ComboBox _providerBox;
    private readonly ComboBox _voiceEngineBox;
    private string? _attachedFile;

    public MainWindow()
    {
        Title = "Paries · پریس Linux v5.1.1";
        Width = 520;
        Height = 760;
        Background = new SolidColorBrush(Color.Parse("#073168"));
        FlowDirection = FlowDirection.RightToLeft;

        var env = LinuxAutomation.DetectEnvironment();

        _statusText = new TextBlock { Text = $"آماده · {env.SessionType}/{env.Desktop}", Foreground = Brushes.Cyan, FontSize = 12, VerticalAlignment = VerticalAlignment.Center };
        _chatLog = new TextBox { IsReadOnly = true, AcceptsReturn = true, TextWrapping = TextWrapping.Wrap, MinHeight = 220, Background = new SolidColorBrush(Color.Parse("#04162D")), Foreground = Brushes.White };
        _input = new TextBox { Watermark = "فرمان، سؤال کد یا پرامپت عکس...", Background = new SolidColorBrush(Color.Parse("#0A2C59")), Foreground = Brushes.White };

        _gemKey = new TextBox { PasswordChar = '•', Text = _vault.GeminiKey, Watermark = "Gemini Key (AIza... / AQ....)" };
        _oaiKey = new TextBox { PasswordChar = '•', Text = _vault.OpenAiKey, Watermark = "OpenAI Key (sk-...)" };
        _claudeKey = new TextBox { PasswordChar = '•', Text = _vault.ClaudeKey, Watermark = "Claude Key (sk-ant-...)" };
        _relayUrl = new TextBox { Text = _vault.RelayUrl, Watermark = "https://paries-relay.YOUR.workers.dev" };
        _relayTok = new TextBox { PasswordChar = '•', Text = _vault.RelayToken, Watermark = "RELAY_TOKEN" };
        _useRelay = new CheckBox { Content = "فعال‌سازی Cloudflare Relay (بدون VPN)", IsChecked = _vault.UseRelay, Foreground = Brushes.White };

        _providerBox = new ComboBox { ItemsSource = new[] { "auto", "gemini", "claude", "openai" }, SelectedItem = _vault.AiProvider };
        _voiceEngineBox = new ComboBox { ItemsSource = new[] { "dual", "gemini", "openai" }, SelectedItem = _vault.VoiceEngine };

        var btnCall = new Button { Content = "📞 تست/شروع لایو", Background = new SolidColorBrush(Color.Parse("#00E5FF")), Foreground = Brushes.Black };
        btnCall.Click += async (_, _) =>
        {
            SaveVaultFromUi();
            var (ok, msg) = await _ai.ConnectLiveAsync(_vault, s => AppendLog($"[WS] {s}"));
            _statusText.Text = ok ? $"متصل ({_vault.VoiceEngine})" : $"خطا: {msg}";
            AppendLog(ok ? "✓ کانال صوتی زنده متصل شد." : $"✗ {msg}");
        };
        var btnShot = new Button { Content = "📸 اسکرین‌شات" };
        btnShot.Click += (_, _) => { var (ok, p) = LinuxAutomation.TakeScreenshot(); AppendLog(ok ? $"✓ ذخیره شد: {p}" : $"✗ {p}"); };
        var btnCam = new Button { Content = "📷 وبکم" };
        btnCam.Click += async (_, _) =>
        {
            var (ok, p) = LinuxAutomation.CaptureWebcam();
            if (!ok) { AppendLog($"✗ {p}"); return; }
            AppendLog($"📷 تصویر وبکم: {p}");
            var (_, txt) = await _ai.ChatOrAnalyzeAsync(_vault, "این تصویر وبکم را کوتاه و دقیق فارسی توضیح بده.", p);
            AppendLog(txt);
        };
        var btnAttach = new Button { Content = "📎 فایل/عکس/ویدیو" };
        btnAttach.Click += async (_, _) =>
        {
            var files = await StorageProvider.OpenFilePickerAsync(new FilePickerOpenOptions { AllowMultiple = false, Title = "انتخاب فایل برای تحلیل" });
            if (files.Count > 0) { _attachedFile = files[0].Path.LocalPath; AppendLog($"📎 پیوست شد: {Path.GetFileName(_attachedFile)}"); }
        };
        var btnImg = new Button { Content = "🎨 ساخت عکس" };
        btnImg.Click += async (_, _) =>
        {
            SaveVaultFromUi();
            var p = string.IsNullOrWhiteSpace(_input.Text) ? "تصویر مدرن" : _input.Text!;
            _input.Text = "";
            AppendLog($"شما: 🎨 {p}");
            var (_, msg) = await _ai.GenerateImageAsync(_vault, p);
            AppendLog(msg);
        };
        var btnSend = new Button { Content = "ارسال", Background = new SolidColorBrush(Color.Parse("#00E5FF")), Foreground = Brushes.Black };
        btnSend.Click += async (_, _) =>
        {
            SaveVaultFromUi();
            var t = (_input.Text ?? "").Trim();
            var fp = _attachedFile; _attachedFile = null;
            if (t.Length == 0 && fp == null) return;
            _input.Text = "";
            AppendLog($"شما: {(fp != null ? $"[📎 {Path.GetFileName(fp)}] " : "")}{t}");
            var (_, reply) = await _ai.ChatOrAnalyzeAsync(_vault, t, fp);
            AppendLog(reply);
        };

        var btnSaveTest = new Button { Content = "✓ ذخیره و تست همه کلیدها و Relay", Background = new SolidColorBrush(Color.Parse("#22E58B")), Foreground = Brushes.Black };
        btnSaveTest.Click += async (_, _) =>
        {
            SaveVaultFromUi();
            var (gOk, gMsg) = await _ai.TestGeminiAsync(_vault);
            var (oOk, oMsg) = await _ai.TestOpenAiAsync(_vault);
            var (cOk, cMsg) = await _ai.TestClaudeAsync(_vault);
            var (rOk, rMsg) = _vault.UseRelay ? await _ai.TestRelayAsync(_vault) : (true, "Relay خاموش");
            AppendLog($"{(gOk ? "✓" : "✗")} {gMsg}\n{(oOk ? "✓" : "✗")} {oMsg}\n{(cOk ? "✓" : "✗")} {cMsg}\n{(rOk ? "✓" : "✗")} {rMsg}");
        };

        var homePanel = new StackPanel { Spacing = 8, Margin = new Thickness(12) };
        homePanel.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { new TextBlock { Text = "پریس · Paries Linux v5.1.1", FontSize = 18, FontWeight = FontWeight.Bold, Foreground = Brushes.White }, _statusText } });
        homePanel.Children.Add(new TextBlock { Text = $"ابزارهای شناسایی‌شده سیستم: {(string.IsNullOrEmpty(env.AvailableTools) ? "نصب xdotool/scrot/ffmpeg پیشنهاد می‌شود" : env.AvailableTools)}", FontSize = 11, Foreground = Brushes.LightCyan, TextWrapping = TextWrapping.Wrap });
        homePanel.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, Children = { btnCall, btnShot, btnCam, btnAttach, btnImg } });
        homePanel.Children.Add(_chatLog);
        homePanel.Children.Add(new DockPanel { Children = { btnSend, _input } });

        var settingsPanel = new StackPanel { Spacing = 6, Margin = new Thickness(12) };
        settingsPanel.Children.Add(new TextBlock { Text = "کلید Gemini (AIza... یا AQ....):", Foreground = Brushes.White });
        settingsPanel.Children.Add(_gemKey);
        settingsPanel.Children.Add(new TextBlock { Text = "کلید OpenAI / ChatGPT (sk-...):", Foreground = Brushes.White });
        settingsPanel.Children.Add(_oaiKey);
        settingsPanel.Children.Add(new TextBlock { Text = "کلید Claude / Anthropic (sk-ant-...):", Foreground = Brushes.White });
        settingsPanel.Children.Add(_claudeKey);
        settingsPanel.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { new TextBlock { Text = "موتور چت:", Foreground = Brushes.White, VerticalAlignment = VerticalAlignment.Center }, _providerBox, new TextBlock { Text = "موتور صدا:", Foreground = Brushes.White, VerticalAlignment = VerticalAlignment.Center }, _voiceEngineBox } });
        settingsPanel.Children.Add(_useRelay);
        settingsPanel.Children.Add(_relayUrl);
        settingsPanel.Children.Add(_relayTok);
        settingsPanel.Children.Add(btnSaveTest);

        var tabs = new TabControl();
        tabs.Items.Add(new TabItem { Header = "✦ خانه", Content = new ScrollViewer { Content = homePanel } });
        tabs.Items.Add(new TabItem { Header = "⚙ تنظیمات & Relay", Content = new ScrollViewer { Content = settingsPanel } });
        Content = tabs;
    }

    private void SaveVaultFromUi()
    {
        _vault.GeminiKey = (_gemKey.Text ?? "").Trim();
        _vault.OpenAiKey = (_oaiKey.Text ?? "").Trim();
        _vault.ClaudeKey = (_claudeKey.Text ?? "").Trim();
        _vault.RelayUrl = (_relayUrl.Text ?? "").Trim().TrimEnd('/');
        _vault.RelayToken = (_relayTok.Text ?? "").Trim();
        _vault.UseRelay = _useRelay.IsChecked == true;
        _vault.AiProvider = _providerBox.SelectedItem?.ToString() ?? "auto";
        _vault.VoiceEngine = _voiceEngineBox.SelectedItem?.ToString() ?? "dual";
        _vault.Save();
    }

    private void AppendLog(string line)
    {
        _chatLog.Text = string.IsNullOrEmpty(_chatLog.Text) ? line : _chatLog.Text + "\n\n" + line;
        _chatLog.CaretIndex = _chatLog.Text.Length;
    }
}
