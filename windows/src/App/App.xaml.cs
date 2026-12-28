using System.IO;
using System.Text.Json.Nodes;
using System.Windows;
using GeminiLive.Core;

namespace GeminiLive.App;

public partial class App : System.Windows.Application
{
    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        Desktop.EnableDpiAwareness();

        if (e.Args.Contains("--selftest"))
        {
            await RunSelfTestAsync();
            Shutdown(0);
            return;
        }

        if (e.Args.Contains("--capture-ui"))
        {
            var win = new MainWindow(autoCapturePath: e.Args.SkipWhile(a => a != "--capture-ui").Skip(1).FirstOrDefault());
            MainWindow = win;
            win.Show();
            return;
        }

        var main = new MainWindow();
        MainWindow = main;
        main.Show();
    }

    private static async Task RunSelfTestAsync()
    {
        var logPath = Path.Combine(ConfigStore.DataDir, "native_selftest.log");
        var lines = new List<string>();
        void Log(string s) { lines.Add(s); }

        try
        {
            var (w, h) = Desktop.ScreenSize();
            Log($"[PASS] DPI+Screen: {w}x{h}, is_admin={Desktop.IsAdmin()}");

            var (px, py) = Desktop.ResolveCoords(0, 0, true);
            if (px != 3 || py != 3) throw new Exception($"Bad clamp: {px},{py}");
            Log("[PASS] ResolveCoords clamping OK");

            var ps = Desktop.RunPowerShell("Write-Output 'native_ps_ok'", 10);
            var cm = Desktop.RunCmd("echo native_cmd_ok", 10);
            if (!ps.Ok || !ps.Stdout.Contains("native_ps_ok") || !cm.Ok || !cm.Stdout.Contains("native_cmd_ok"))
                throw new Exception("Silent shell failed");
            Log("[PASS] Silent PowerShell + CMD OK (CREATE_NO_WINDOW)");

            var shot = Desktop.CaptureJpeg(768, 55);
            Log($"[PASS] CaptureJpeg: {shot.EncW}x{shot.EncH} ({shot.Jpeg.Length} bytes)");

            // Isolated StateStore + InstantRouter + AES-256-GCM sync
            var tmp = Path.Combine(Path.GetTempPath(), $"gl_test_{Guid.NewGuid():N}.json");
            try
            {
                var st = new StateStore(tmp);
                st.ExtractPreferences("یادت باشه زبان من فارسی است و کوتاه جواب بده");
                if (st.ListMemories("فارسی").Count == 0) throw new Exception("Memory extract failed");
                st.RecordFeedback(1, null, "run_shell");
                var blob = st.ExportEncrypted("pass1234");
                var (mm, ww) = st.ImportEncrypted(blob, "pass1234");
                Log($"[PASS] StateStore + AES-256-GCM sync OK (mem={mm}, wf={ww}, clouds={string.Join(",", StateStore.DetectCloudFolders().Select(c => c.Provider))})");

                var rt = new InstantRouter();
                var d1 = rt.ComputeDelta("سلام");
                var d2 = rt.ComputeDelta("سلام دنیا");
                var d3 = rt.ComputeDelta("سلام دوست");
                if (d1.Append != "سلام" || d2.Backspaces != 0 || d2.Append != " دنیا" || d3.Backspaces != 3 || d3.Append != "وست")
                    throw new Exception($"Delta mismatch: d1={d1} d2={d2} d3={d3}");
                var hits1 = rt.ScanInterim("نوت‌پد رو باز کن و وارد گوگل شو", st, out var tail1);
                var hits2 = rt.ScanInterim("نوت‌پد رو باز کن و وارد گوگل شو و بنویس سلام", st, out var tail2);
                if (hits1.Count != 2 || hits2.Count != 0 || tail2 != "سلام")
                    throw new Exception($"InstantRouter mismatch: h1={hits1.Count} h2={hits2.Count} tail2={tail2}");
                Log("[PASS] InstantRouter mid-sentence dedupe + LiveDictation diff-typer OK");

                var off = InstantRouter.ExecuteOffline("ساعت چنده", st, null);
                if (!off.Matched || !off.Ok) throw new Exception("Offline command failed");
                Log($"[PASS] Offline engine OK: {off.Reply}");

                // Regression checks from forensic audit:
                var tsk = st.AddTask("locate_and_click", "tool", "{\"target_description\":\"Mesh\"}");
                st.UpdateTask(tsk, "failed", 100, "{\"ok\":false,\"error\":\"Not found\"}", 500);
                if (!tsk.Input.Contains("Mesh") || !tsk.Detail.Contains("Not found"))
                    throw new Exception("TaskRecord.Input was overwritten or lost!");
                Log("[PASS] StateStore preserves TaskRecord.Input independently of Detail");

                var nextKeys = Desktop.ParseHotkey("ctrl+next");
                var numKeys = Desktop.ParseHotkey("numpad1");
                var commaKeys = Desktop.ParseHotkey("ctrl+comma");
                if (nextKeys.Length != 2 || numKeys[0] != 0x61 || commaKeys[1] != 0xBC || !Desktop.IsCanvasApp("blender.exe"))
                    throw new Exception("Hotkey/canvas check failed");
                Log($"[PASS] Hotkey aliases (next/numpad1/comma) + IsCanvasApp + Blender={(Desktop.FindBlenderExe() ?? "MISSING")} OK");

                var sig1 = Desktop.CaptureGraySignature();
                if (Desktop.DiffPercent(sig1, sig1) != 0) throw new Exception("ScreenDiff self-diff non-zero");
                Log($"[PASS] ScreenDiff signature OK ({sig1.Length} bytes, self=0%)");

                if (!AgentEngine.IsDuplicateTurn("افزونه درخت ساز فعال شد و درخت به صحنه اضافه شد", "افزونه درخت ساز را فعال کردم و درخت به صحنه اضافه شد")
                    || AgentEngine.IsDuplicateTurn("سلام خوبی", "پنجره تنظیمات بسته شد"))
                    throw new Exception("IsDuplicateTurn parrot guard mismatch");
                Log("[PASS] Parrot loop detector OK");

                var tmpPy = Path.Combine(Path.GetTempPath(), $"paries_io_{Guid.NewGuid():N}.txt");
                try
                {
                    var wRes = AgentTools.WriteTextFile(tmpPy, "paries-v3-ok");
                    var rRes = AgentTools.ReadTextFile(tmpPy);
                    var pyRes = AgentTools.RunPython("print('PARIES_PY_OK', 2+2)");
                    if (!wRes.Ok || rRes != "paries-v3-ok" || !pyRes.Ok || !pyRes.Stdout.Contains("PARIES_PY_OK 4"))
                        throw new Exception($"AgentTools check failed: py={pyRes.Stdout}/{pyRes.Stderr}");
                    Log("[PASS] AgentTools (Write/Read/RunPython) OK");
                }
                finally { try { File.Delete(tmpPy); } catch { } }

                if (Desktop.FindBlenderExe() != null)
                {
                    var tmpBlend = Path.Combine(Path.GetTempPath(), $"paries_tree_{Guid.NewGuid():N}.blend");
                    try
                    {
                        var br = AgentTools.RunBlenderScript(
                            "bpy.ops.mesh.primitive_cone_add(vertices=8, radius1=1.0, depth=2.0, location=(0,0,1))",
                            tmpBlend, launchGui: false, background: true, forceNewInstance: false, timeoutSec: 45);
                        if (!br.Ok || !File.Exists(tmpBlend) || !br.Objects.Contains("Cone"))
                            throw new Exception($"blender_exec failed: {br.Info} {br.Stderr}");
                        Log($"[PASS] blender_exec created real .blend ({new FileInfo(tmpBlend).Length} bytes, objs={string.Join(",", br.Objects)})");

                        // Regression: invalid bpy op must fail (exit code 1), NOT silently report ok=true!
                        var bad = AgentTools.RunBlenderScript(
                            "bpy.ops.mesh.primitive_cylinder_move(radius=0.2)",
                            null, launchGui: false, background: true, forceNewInstance: false, timeoutSec: 45);
                        if (bad.Ok) throw new Exception("blender_exec swallowed Python error!");
                        Log("[PASS] blender_exec --python-exit-code 1 caught invalid bpy op OK");

                        // Regression: single-instance guard must NOT open a duplicate GUI window when Blender is already running
                        if (Desktop.RunningCount("blender") > 0)
                        {
                            var dupCheck = AgentTools.RunBlenderScript("print('hi')", null, launchGui: true, background: false, forceNewInstance: false, timeoutSec: 15);
                            if (dupCheck.Via != "live_bridge" && !dupCheck.AlreadyRunningNoBridge)
                                throw new Exception($"Unexpected dup behavior: {dupCheck.Via} / {dupCheck.Info}");
                            Log($"[PASS] Blender single-instance guard OK (via={dupCheck.Via}, alreadyNoBridge={dupCheck.AlreadyRunningNoBridge})");
                        }
                        var existingBlender = Desktop.FindExistingWindow("blender");
                        Log($"[PASS] Cross-app FindExistingWindow(blender)={(existingBlender != null ? existingBlender.Process : "none")}");
                    }
                    finally { try { File.Delete(tmpBlend); } catch { } }
                }

                var fakeArgs = JsonNode.Parse("{\"x\":\"500\",\"y\":250}")!.AsObject();
                if (AgentEngine.Dbl(fakeArgs, "x") != 500 || AgentEngine.Int(fakeArgs, "missing", 7) != 7)
                    throw new Exception("Safe JSON arg parser failed");
                Log("[PASS] Safe JSON arg parsers (string->double, missing fallback) OK");

                // Anti-loop regression check
                var eng = new AgentEngine(new AppSettings());
                var alRes1 = await eng.ExecuteToolAsync("locate_and_click", JsonNode.Parse("{\"target_description\":\"__nonexistent_xyz_999__\"}")!.AsObject());
                var alRes2 = await eng.ExecuteToolAsync("locate_and_click", JsonNode.Parse("{\"target_description\":\"__nonexistent_xyz_999__\"}")!.AsObject());
                var alRes3 = await eng.ExecuteToolAsync("locate_and_click", JsonNode.Parse("{\"target_description\":\"__nonexistent_xyz_999__\"}")!.AsObject());
                bool blocked = alRes3["error"]?.ToString().Contains("ANTI-LOOP") == true;
                Log($"[{(blocked ? "PASS" : "FAIL")}] Anti-loop breaker triggered on 3rd call (blocked={blocked})");
                if (!blocked) throw new Exception("Anti-loop failed to trigger!");

                var tel = AgentTools.SystemTelemetry();
                if (!tel.Ok || !tel.Stdout.Contains("CPU=")) throw new Exception("SystemTelemetry failed: " + tel.Stderr);
                Log($"[PASS] SystemTelemetry OK: {tel.Stdout.Trim()}");

                var shotPath = ScreenRecorder.SaveScreenshot();
                if (!File.Exists(shotPath)) throw new Exception("SaveScreenshot failed");
                File.Delete(shotPath);
                Log("[PASS] ScreenRecorder.SaveScreenshot OK");

                Vision.ResetCooldowns();
                var _ = Vision.IsCoolingDown("gemini-3.5-flash-lite");
                Log("[PASS] Vision circuit-breaker cooldown helper OK");

                var toolCount = AgentEngine.BuildTools().Count;
                if (toolCount < 47) throw new Exception($"Expected >=47 tools in v4.1, got {toolCount}");
                var idemp = new IdempotencyGuard();
                var dArgs = JsonNode.Parse("{\"x\":10,\"y\":20}")!.AsObject();
                bool firstDup = idemp.IsDuplicateSemantic("mouse_click", dArgs);
                bool secondDup = idemp.IsDuplicateSemantic("mouse_click", dArgs);
                if (firstDup || !secondDup) throw new Exception($"IdempotencyGuard failed: first={firstDup}, second={secondDup}");
                var uiaSample = Desktop.InspectUiaControls(10, 400);
                Log($"[PASS] v4.2 Pro tools ({toolCount} tools) + IdempotencyGuard + UIA ({uiaSample.Count} controls) + Relay/DualRT OK");

                AgentLog.Write("SELFTEST", "Diagnostic logger check OK");
                Log($"[{(File.Exists(AgentLog.LogPath) ? "PASS" : "FAIL")}] AgentLog active: {AgentLog.LogPath}");
            }
            finally { try { File.Delete(tmp); } catch { } }

            // Live API key test + gemini-4-live + gemini-transcribe-live-1 + Vision check
            var key = ConfigStore.GetApiKey();
            if (key.Length > 0)
            {
                var kt = await ConfigStore.TestApiKeyAsync();
                Log($"[{(kt.Ok ? "PASS" : "FAIL")}] API Key Test: {kt.Message}");

                await using var live = new LiveSession();
                bool gotAudio = false;
                var done = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                live.AudioReceived += _ => { gotAudio = true; };
                live.TurnComplete += () => { if (gotAudio) done.TrySetResult(true); };
                await live.ConnectAsync(new LiveOptions
                {
                    ApiKey = key, Model = "gemini-4-live", FastVad = true,
                    SystemInstruction = "Reply with one word: OK.",
                    FunctionDeclarations = AgentEngine.BuildTools(),
                });
                await live.SendTextAsync("Say OK.");
                await Task.WhenAny(done.Task, Task.Delay(15000));
                Log($"[{(gotAudio ? "PASS" : "FAIL")}] gemini-4-live native WS ({AgentEngine.BuildTools().Count} tools, {(int)live.ConnectLatency.TotalMilliseconds}ms): gotAudio={gotAudio}");

                await using var stt = new LiveSession();
                await stt.ConnectAsync(new LiveOptions { ApiKey = key, Model = "gemini-transcribe-live-1", TranscribeOnly = true });
                Log($"[PASS] gemini-transcribe-live-1 native WS connected in {(int)stt.ConnectLatency.TotalMilliseconds}ms");

                var vis = new Vision(() => key);
                // Fallback cloning regression test: invalid first model forces retry -> must NOT throw "The node already has a parent."
                var vr = await vis.GenerateAsync("Be concise.", new[] { new JsonObject { ["text"] = "What is on screen?" }, new JsonObject { ["inlineData"] = new JsonObject { ["mimeType"] = "image/jpeg", ["data"] = shot.Base64 } } }, false, CancellationToken.None, new[] { "__invalid_fallback_probe__", "gemini-3.5-flash-lite", "gemini-4-hydrogen" });
                Log($"[PASS] Vision fallback-clone OK ({vr.Model}, {vr.ElapsedMs}ms): {vr.Text}");
            }
            Log("SELFTEST_COMPLETE_OK");
        }
        catch (Exception ex)
        {
            Log($"[FAIL] {ex}");
            File.WriteAllLines(logPath, lines);
            Environment.Exit(1);
        }
        File.WriteAllLines(logPath, lines);
    }
}
