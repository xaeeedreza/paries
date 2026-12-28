using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace GeminiLive.Core;

public sealed class MemoryEntry
{
    public string Id { get; set; } = $"mem-{Guid.NewGuid():N}"[..14];
    public string Category { get; set; } = "preference";
    public string Key { get; set; } = "";
    public string Value { get; set; } = "";
    public double Confidence { get; set; } = 0.9;
    public long UpdatedAt { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
}

public sealed class WorkflowStep
{
    public string Tool { get; set; } = "";
    public string Label { get; set; } = "";
    public Dictionary<string, JsonElement> Args { get; set; } = new();
}

public sealed class WorkflowDef
{
    public string Id { get; set; } = $"wf-{Guid.NewGuid():N}"[..11];
    public string Name { get; set; } = "";
    public string Description { get; set; } = "";
    public List<string> Triggers { get; set; } = new();
    public List<WorkflowStep> Steps { get; set; } = new();
    public bool Pinned { get; set; } = true;
    public int RunCount { get; set; }
}

public sealed class TaskRecord
{
    public string Id { get; set; } = $"tsk-{Guid.NewGuid():N}"[..12];
    public string Title { get; set; } = "";
    public string Kind { get; set; } = "tool";
    public string Status { get; set; } = "running"; // running | completed | failed | stopped
    public int Progress { get; set; }
    public string Input { get; set; } = "";
    public string Detail { get; set; } = "";
    public int ElapsedMs { get; set; }
    public int Feedback { get; set; }
    public long UpdatedAt { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public sealed class WeightEntry
{
    public double Value { get; set; } = 0.5;
    public int Pos { get; set; }
    public int Neg { get; set; }
}

public sealed class StateSnapshot
{
    public int SchemaVersion { get; set; } = 2;
    public List<MemoryEntry> Memories { get; set; } = new();
    public Dictionary<string, WeightEntry> Weights { get; set; } = new();
    public Dictionary<string, int> ActionCounts { get; set; } = new();
    public int[] HourHistogram { get; set; } = new int[24];
    public List<WorkflowDef> Workflows { get; set; } = new();
    public List<TaskRecord> Tasks { get; set; } = new();
}

/// <summary>Atomic local JSON store for long-term memory, behavioral patterns, adaptive weights, workflows, tasks, and AES-256-GCM cloud sync.</summary>
public sealed class StateStore
{
    private readonly object _lock = new();
    private readonly string _path;
    private StateSnapshot _state;
    private static readonly byte[] Magic = Encoding.ASCII.GetBytes("GVSYNC2\n");

    public event Action? Changed;

    public StateStore(string? pathOverride = null)
    {
        _path = pathOverride ?? Path.Combine(ConfigStore.DataDir, "native_state.json");
        _state = Load();
        EnsureDefaults();
    }

    private StateSnapshot Load()
    {
        try
        {
            if (File.Exists(_path))
                return JsonSerializer.Deserialize<StateSnapshot>(File.ReadAllText(_path)) ?? new StateSnapshot();
        }
        catch { }
        return new StateSnapshot();
    }

    private void SaveUnsafe()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            var tmp = _path + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_state, new JsonSerializerOptions { WriteIndented = true }));
            File.Move(tmp, _path, true);
        }
        catch { }
    }

    private void EnsureDefaults()
    {
        lock (_lock)
        {
            if (_state.HourHistogram.Length != 24) _state.HourHistogram = new int[24];
            var defW = new Dictionary<string, double>
            {
                ["verbosity_short"] = 0.85,
                ["prefer_shell_over_gui"] = 0.72,
                ["proactive_suggestions"] = 0.45,
                ["persian_reply"] = 0.92,
                ["confirm_caution"] = 0.85,
            };
            foreach (var (k, v) in defW)
                if (!_state.Weights.ContainsKey(k)) _state.Weights[k] = new WeightEntry { Value = v };

            if (_state.Workflows.Count == 0)
            {
                _state.Workflows.Add(new WorkflowDef
                {
                    Id = "wf-morning-focus", Name = "آماده‌سازی کار صبحگاهی",
                    Description = "باز کردن نوت‌پد و بررسی IP شبکه",
                    Triggers = new() { "آماده شو", "شروع کار", "morning setup" },
                    Steps = new()
                    {
                        new() { Tool = "open_app", Label = "باز کردن نوت‌پد", Args = ToArgs(new { target = "notepad" }) },
                        new() { Tool = "run_cmd", Label = "بررسی آی‌پی", Args = ToArgs(new { command = "ipconfig | findstr /i IPv4" }) },
                    }
                });
                _state.Workflows.Add(new WorkflowDef
                {
                    Id = "wf-sys-health", Name = "بررسی سلامت سیستم",
                    Description = "خواندن RAM آزاد و فضای دیسک C در پس‌زمینه",
                    Triggers = new() { "سلامت سیستم", "وضعیت سیستم", "system health" },
                    Steps = new()
                    {
                        new()
                        {
                            Tool = "run_shell", Label = "RAM & Disk",
                            Args = ToArgs(new
                            {
                                command = "$os=Get-CimInstance Win32_OperatingSystem; $d=Get-PSDrive C; " +
                                          "Write-Output ('RAM ' + [math]::Round($os.FreePhysicalMemory/1MB,2) + '/' + " +
                                          "[math]::Round($os.TotalVisibleMemorySize/1MB,2) + ' GB | C: ' + [math]::Round($d.Free/1GB,1) + ' GB')"
                            })
                        }
                    }
                });
                _state.Workflows.Add(new WorkflowDef
                {
                    Id = "wf-google", Name = "باز کردن گوگل",
                    Description = "باز کردن صفحه گوگل در مرورگر پیش‌فرض",
                    Triggers = new() { "گوگل باز کن", "open google" },
                    Steps = new() { new() { Tool = "open_url", Label = "Google", Args = ToArgs(new { url = "https://www.google.com" }) } }
                });
            }
            SaveUnsafe();
        }
    }

    private static Dictionary<string, JsonElement> ToArgs(object obj) =>
        JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(JsonSerializer.Serialize(obj)) ?? new();

    // ---------------------------------------------------------------- memory

    public MemoryEntry UpsertMemory(string key, string value, string category = "preference")
    {
        key = key.Trim(); value = value.Trim();
        if (key.Length == 0 || value.Length == 0) throw new ArgumentException("Key and value are required.");
        lock (_lock)
        {
            var ex = _state.Memories.FirstOrDefault(m => m.Category == category && string.Equals(m.Key, key, StringComparison.OrdinalIgnoreCase));
            if (ex != null) { ex.Value = value; ex.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(); SaveUnsafe(); Changed?.Invoke(); return ex; }
            var e = new MemoryEntry { Key = key, Value = value, Category = category };
            _state.Memories.Insert(0, e);
            SaveUnsafe(); Changed?.Invoke();
            return e;
        }
    }

    public List<MemoryEntry> ListMemories(string? query = null)
    {
        lock (_lock)
        {
            if (string.IsNullOrWhiteSpace(query)) return _state.Memories.ToList();
            var q = query.Trim().ToLowerInvariant();
            return _state.Memories.Where(m => m.Key.ToLowerInvariant().Contains(q) || m.Value.ToLowerInvariant().Contains(q)).ToList();
        }
    }

    public bool DeleteMemory(string id)
    {
        lock (_lock)
        {
            int n = _state.Memories.RemoveAll(m => m.Id == id);
            if (n > 0) { SaveUnsafe(); Changed?.Invoke(); }
            return n > 0;
        }
    }

    // ---------------------------------------------------------------- patterns & weights

    public void RecordAction(string action)
    {
        lock (_lock)
        {
            _state.ActionCounts[action] = _state.ActionCounts.GetValueOrDefault(action) + 1;
            _state.HourHistogram[DateTime.Now.Hour]++;
            SaveUnsafe();
        }
    }

    public void ExtractPreferences(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return;
        var low = text.ToLowerInvariant();
        var m = Regex.Match(text, @"(?:یادت باشه|به خاطر بسپار|remember that)\s+(.+)", RegexOptions.IgnoreCase);
        if (m.Success)
        {
            var fact = m.Groups[1].Value.Trim(' ', '.', '،', ':');
            if (fact.Length >= 3) UpsertMemory($"note_{DateTime.Now:HHmmss}", fact, "fact");
        }
        if (low.Contains("کوتاه جواب") || low.Contains("مختصر") || low.Contains("be brief")) AdjustWeight("verbosity_short", +0.10, true);
        if (low.Contains("توضیح کامل") || low.Contains("more detail")) AdjustWeight("verbosity_short", -0.10, false);
        if (low.Contains("پاورشل") || low.Contains("cmd") || low.Contains("powershell")) AdjustWeight("prefer_shell_over_gui", +0.06, true);
    }

    public void AdjustWeight(string key, double delta, bool positive)
    {
        lock (_lock)
        {
            if (!_state.Weights.TryGetValue(key, out var w)) w = _state.Weights[key] = new WeightEntry();
            w.Value = Math.Round(Math.Clamp(w.Value + delta, 0.05, 1.0), 3);
            if (positive) w.Pos++; else w.Neg++;
            SaveUnsafe(); Changed?.Invoke();
        }
    }

    public void SetWeight(string key, double value)
    {
        lock (_lock)
        {
            if (!_state.Weights.TryGetValue(key, out var w)) w = _state.Weights[key] = new WeightEntry();
            w.Value = Math.Round(Math.Clamp(value, 0.05, 1.0), 3);
            SaveUnsafe(); Changed?.Invoke();
        }
    }

    public void RecordFeedback(int rating, string? taskId = null, string strategy = "")
    {
        bool pos = rating >= 0;
        double d = pos ? +0.06 : -0.06;
        if (!string.IsNullOrEmpty(taskId))
        {
            lock (_lock)
            {
                var t = _state.Tasks.FirstOrDefault(x => x.Id == taskId);
                if (t != null) t.Feedback = pos ? 1 : -1;
            }
        }
        if (strategy.Contains("shell", StringComparison.OrdinalIgnoreCase) || strategy.Contains("cmd", StringComparison.OrdinalIgnoreCase))
            AdjustWeight("prefer_shell_over_gui", d, pos);
        else if (strategy.Contains("click", StringComparison.OrdinalIgnoreCase))
            AdjustWeight("prefer_shell_over_gui", -d * 0.5, pos);
        else AdjustWeight("verbosity_short", d * 0.5, pos);
    }

    public StateSnapshot Snapshot()
    {
        lock (_lock)
        {
            return JsonSerializer.Deserialize<StateSnapshot>(JsonSerializer.Serialize(_state))!;
        }
    }

    public int? PeakHour()
    {
        lock (_lock)
        {
            int max = _state.HourHistogram.Max();
            return max == 0 ? null : Array.IndexOf(_state.HourHistogram, max);
        }
    }

    public string BuildPromptContext()
    {
        var snap = Snapshot();
        var sb = new StringBuilder();
        sb.AppendLine("User memory & learned weights:");
        sb.AppendLine("- Weights: " + string.Join(", ", snap.Weights.Select(kv => $"{kv.Key}={kv.Value.Value:F2}")));
        if (snap.ActionCounts.Count > 0)
            sb.AppendLine("- Frequent actions: " + string.Join(", ", snap.ActionCounts.OrderByDescending(kv => kv.Value).Take(5).Select(kv => $"{kv.Key}({kv.Value})")));
        foreach (var m in snap.Memories.Take(12)) sb.AppendLine($"- [{m.Category}] {m.Key}: {m.Value}");
        return sb.ToString();
    }

    // ---------------------------------------------------------------- workflows & tasks

    public List<WorkflowDef> ListWorkflows() { lock (_lock) return _state.Workflows.ToList(); }

    public WorkflowDef? FindWorkflow(string nameOrTrigger)
    {
        var q = nameOrTrigger.Trim().ToLowerInvariant();
        if (q.Length == 0) return null;
        lock (_lock)
        {
            return _state.Workflows.FirstOrDefault(w => w.Id.Equals(q, StringComparison.OrdinalIgnoreCase) || w.Name.Equals(q, StringComparison.OrdinalIgnoreCase))
                ?? _state.Workflows.FirstOrDefault(w => w.Name.ToLowerInvariant().Contains(q) || w.Triggers.Any(t => t.Length > 1 && (q.Contains(t.ToLowerInvariant()) || t.ToLowerInvariant().Contains(q))));
        }
    }

    public WorkflowDef SaveWorkflow(WorkflowDef wf)
    {
        if (string.IsNullOrWhiteSpace(wf.Name) || wf.Steps.Count == 0) throw new ArgumentException("Workflow needs name and steps.");
        lock (_lock)
        {
            _state.Workflows.RemoveAll(x => x.Id == wf.Id);
            _state.Workflows.Insert(0, wf);
            SaveUnsafe(); Changed?.Invoke();
            return wf;
        }
    }

    public bool DeleteWorkflow(string id)
    {
        lock (_lock)
        {
            int n = _state.Workflows.RemoveAll(x => x.Id == id);
            if (n > 0) { SaveUnsafe(); Changed?.Invoke(); }
            return n > 0;
        }
    }

    public void MarkWorkflowRun(string id)
    {
        lock (_lock)
        {
            var wf = _state.Workflows.FirstOrDefault(x => x.Id == id);
            if (wf != null) { wf.RunCount++; SaveUnsafe(); Changed?.Invoke(); }
        }
    }

    public TaskRecord AddTask(string title, string kind = "tool", string input = "")
    {
        var trimmed = input.Length > 600 ? input[..600] : input;
        var t = new TaskRecord { Title = title, Kind = kind, Input = trimmed, Detail = "", Status = "running", Progress = 15 };
        lock (_lock)
        {
            _state.Tasks.Insert(0, t);
            if (_state.Tasks.Count > 120) _state.Tasks.RemoveRange(120, _state.Tasks.Count - 120);
            SaveUnsafe();
        }
        Changed?.Invoke();
        return t;
    }

    public void UpdateTask(TaskRecord t, string status, int progress, string detail = "", int elapsedMs = 0)
    {
        lock (_lock)
        {
            t.Status = status; t.Progress = Math.Clamp(progress, 0, 100);
            if (detail.Length > 0) t.Detail = detail.Length > 800 ? detail[..800] : detail;
            if (elapsedMs > 0) t.ElapsedMs = elapsedMs;
            t.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            SaveUnsafe();
        }
        Changed?.Invoke();
    }

    // ---------------------------------------------------------------- encrypted cloud sync (OneDrive + AES-256-GCM)

    public static List<(string Provider, string BundlePath, bool Exists)> DetectCloudFolders()
    {
        var res = new List<(string, string, bool)>();
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var od = Environment.GetEnvironmentVariable("OneDrive") ?? Path.Combine(home, "OneDrive");
        foreach (var (name, dir) in new[] { ("OneDrive", od), ("Google Drive", Path.Combine(home, "Google Drive")), ("Dropbox", Path.Combine(home, "Dropbox")) })
        {
            if (Directory.Exists(dir))
            {
                var p = Path.Combine(dir, "GeminiVoiceAgent", "sync.gvsync");
                res.Add((name, p, File.Exists(p)));
            }
        }
        return res;
    }

    private static byte[] DeriveKey(string pass, byte[] salt) =>
        Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(pass), salt, 200_000, HashAlgorithmName.SHA256, 32);

    public byte[] ExportEncrypted(string passphrase)
    {
        if (passphrase.Trim().Length < 4) throw new ArgumentException("رمز عبور حداقل ۴ کاراکتر باشد.");
        var salt = RandomNumberGenerator.GetBytes(16);
        var nonce = RandomNumberGenerator.GetBytes(12);
        var key = DeriveKey(passphrase, salt);
        var pt = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(Snapshot()));
        var ct = new byte[pt.Length];
        var tag = new byte[16];
        using (var aes = new AesGcm(key, 16)) aes.Encrypt(nonce, pt, ct, tag, Magic);
        using var ms = new MemoryStream();
        ms.Write(Magic); ms.Write(salt); ms.Write(nonce); ms.Write(tag); ms.Write(ct);
        return ms.ToArray();
    }

    public (int Memories, int Workflows) ImportEncrypted(byte[] blob, string passphrase)
    {
        if (blob.Length < Magic.Length + 44 || !blob.AsSpan(0, Magic.Length).SequenceEqual(Magic))
            throw new InvalidDataException("فرمت فایل همگام‌سازی نامعتبر است.");
        var span = blob.AsSpan(Magic.Length);
        var salt = span[..16].ToArray();
        var nonce = span[16..28].ToArray();
        var tag = span[28..44].ToArray();
        var ct = span[44..].ToArray();
        var key = DeriveKey(passphrase, salt);
        var pt = new byte[ct.Length];
        using (var aes = new AesGcm(key, 16)) aes.Decrypt(nonce, ct, tag, pt, Magic);
        var incoming = JsonSerializer.Deserialize<StateSnapshot>(Encoding.UTF8.GetString(pt)) ?? throw new InvalidDataException("Empty bundle.");
        lock (_lock)
        {
            foreach (var m in incoming.Memories)
                if (!_state.Memories.Any(x => x.Category == m.Category && x.Key == m.Key)) _state.Memories.Add(m);
            foreach (var w in incoming.Workflows)
                if (!_state.Workflows.Any(x => x.Id == w.Id)) _state.Workflows.Add(w);
            foreach (var (k, v) in incoming.Weights) _state.Weights[k] = v;
            SaveUnsafe();
        }
        Changed?.Invoke();
        return (incoming.Memories.Count, incoming.Workflows.Count);
    }
}
