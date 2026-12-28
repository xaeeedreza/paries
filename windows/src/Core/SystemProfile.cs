using System.Diagnostics;
using System.Net.NetworkInformation;
using System.Security.Principal;
using System.Text.Json.Nodes;
using Microsoft.Win32;

namespace GeminiLive.Core;

/// <summary>
/// Deterministic on-device Windows hardware, display, audio/camera, network/VPN, elevation & running-app probe.
/// </summary>
public static class SystemProfile
{
    public static bool IsElevated()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch { return false; }
    }

    public static string ReadCpuName()
    {
        try
        {
            using var k = Registry.LocalMachine.OpenSubKey(@"HARDWARE\DESCRIPTION\System\CentralProcessor\0");
            return (k?.GetValue("ProcessorNameString")?.ToString() ?? "").Trim();
        }
        catch { return "unknown"; }
    }

    public static List<string> ListActiveApps()
    {
        var keys = new[] { "blender", "telegram", "chrome", "msedge", "firefox", "code", "photoshop", "obs64", "whatsapp", "discord", "explorer" };
        try
        {
            return Process.GetProcesses()
                .Where(p => keys.Contains(p.ProcessName, StringComparer.OrdinalIgnoreCase))
                .Select(p => p.ProcessName)
                .Distinct(StringComparer.OrdinalIgnoreCase)
                .OrderBy(n => n)
                .ToList();
        }
        catch { return new(); }
    }

    public static (string Nic, bool VpnLikely) ProbeNetwork()
    {
        try
        {
            var up = NetworkInterface.GetAllNetworkInterfaces()
                .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
                .ToList();
            bool vpn = up.Any(n =>
            {
                var d = (n.Name + " " + n.Description).ToLowerInvariant();
                return d.Contains("tun") || d.Contains("tap") || d.Contains("wintun") || d.Contains("wireguard") || d.Contains("vpn") || d.Contains("xray") || d.Contains("sing-box");
            });
            var names = string.Join(", ", up.Take(3).Select(n => n.NetworkInterfaceType.ToString()));
            return (names.Length > 0 ? names : "offline", vpn);
        }
        catch { return ("unknown", false); }
    }

    public static int CountDiskFreeGb(string drive = "C")
    {
        try { return (int)(new DriveInfo(drive).AvailableFreeSpace / (1024L * 1024 * 1024)); }
        catch { return -1; }
    }

    public static JsonObject BuildJson(double lastConnectMs = 0)
    {
        var (nic, vpn) = ProbeNetwork();
        var apps = new JsonArray(ListActiveApps().Select(a => (JsonNode)a).ToArray());
        var pingTier = lastConnectMs <= 0 ? "UNKNOWN" : lastConnectMs < 600 ? "FAST" : lastConnectMs < 1500 ? "MEDIUM" : "HIGH";
        return new JsonObject
        {
            ["os"] = Environment.OSVersion.VersionString,
            ["cpu"] = ReadCpuName(),
            ["cpu_cores"] = Environment.ProcessorCount,
            ["is_admin"] = IsElevated(),
            ["disk_c_free_gb"] = CountDiskFreeGb("C"),
            ["network_if"] = nic,
            ["vpn_active"] = vpn,
            ["connect_ms"] = (int)lastConnectMs,
            ["ping_tier"] = pingTier,
            ["active_key_apps"] = apps,
        };
    }

    public static string BuildCompactSummary(double lastConnectMs = 0)
    {
        var j = BuildJson(lastConnectMs);
        var apps = string.Join(", ", (j["active_key_apps"] as JsonArray)?.Select(x => x?.ToString()) ?? Array.Empty<string>());
        return $"[WINDOWS HARDWARE INTELLIGENCE]\n" +
               $"CPU: {j["cpu"]} ({j["cpu_cores"]} cores) | Admin={j["is_admin"]} | C: free={j["disk_c_free_gb"]}GB\n" +
               $"Network: {j["network_if"]} | VPN={j["vpn_active"]} | PingTier={j["ping_tier"]} ({j["connect_ms"]}ms)\n" +
               $"Key running apps: {(string.IsNullOrEmpty(apps) ? "none" : apps)}";
    }
}
