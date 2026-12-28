using Avalonia;

namespace Paries.Linux;

internal static class Program
{
    [STAThread]
    public static void Main(string[] args)
    {
        if (args.Contains("--selftest"))
        {
            var env = LinuxAutomation.DetectEnvironment();
            var guard = new IdempotencyGuard();
            bool d1 = guard.IsDuplicate("click", "{\"x\":10}");
            bool d2 = guard.IsDuplicate("click", "{\"x\":10}");
            Console.WriteLine($"[PASS] Linux Env: session={env.SessionType}, desktop={env.Desktop}, tools={env.AvailableTools}");
            Console.WriteLine($"[{( !d1 && d2 ? "PASS" : "FAIL" )}] IdempotencyGuard: first={d1}, second={d2}");
            if (d1 || !d2) Environment.Exit(1);
            Console.WriteLine("LINUX_SELFTEST_OK");
            return;
        }
        BuildAvaloniaApp().StartWithClassicDesktopLifetime(args);
    }

    public static AppBuilder BuildAvaloniaApp()
        => AppBuilder.Configure<App>()
            .UsePlatformDetect()
            .WithInterFont()
            .LogToTrace();
}
