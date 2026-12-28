using System.Text;
using System.Text.Json.Nodes;

namespace GeminiLive.Core;

/// <summary>
/// Closed-loop autonomous task executor (PLAN -> ACT -> VERIFY -> RETRY/FIX -> NEXT -> DONE).
/// Runs sequential verified steps inside the user's Windows environment using all 31 base tools,
/// canceling immediately if the user interrupts or triggers Emergency Stop.
/// </summary>
public sealed class AutonomousAgent
{
    private readonly AgentEngine _engine;
    private readonly Vision _vision;

    public AutonomousAgent(AgentEngine engine, Vision vision)
    {
        _engine = engine;
        _vision = vision;
    }

    public async Task<JsonObject> RunGoalAsync(string goal, int maxSteps, CancellationToken ct, Action<string>? onProgress = null)
    {
        maxSteps = Math.Clamp(maxSteps, 1, 14);
        var history = new List<string>();
        var swTotal = System.Diagnostics.Stopwatch.StartNew();
        AgentLog.Write("GOAL", $"START max={maxSteps}: {goal}");

        const string sys =
            "You are Paries Autonomous Robot Engine (Windows 10/11). You execute a user's ENTIRE goal step-by-step until empirically verified DONE.\n" +
            "You receive the GOAL, history of executed steps & real results, active window, and current screenshot.\n" +
            "Available tool names:\n" +
            "- blender_exec {bpy_code, output_blend_path?, launch_gui?, background?}  <-- Runs LIVE inside the single open Blender window (port 9879, zero duplicates, returns objects/error)!\n" +
            "- run_python {code}  <-- BEST for scripting, math, data, parsing, assembling assets\n" +
            "- run_shell {command}  <-- Silent PowerShell (installs, winget, files, processes, system info)\n" +
            "- run_cmd {command}  <-- Silent CMD\n" +
            "- web_search {query}  <-- Search internet for docs, scripts, free assets, solutions\n" +
            "- http_fetch {url}  <-- Read web page / API / JSON\n" +
            "- http_download {url, dest_path}  <-- Download files/assets/addons from web\n" +
            "- read_file {path} | write_file {path, content} | list_dir {path}\n" +
            "- open_app {target, new_instance?} (auto-focuses already-open window!) | open_url {url} | focus_window {title_query} | list_windows {}\n" +
            "- press_hotkey {keys} (note: ctrl+comma, F3, esc, enter, win+d...) | type_text {text, press_enter?}\n" +
            "- locate_and_click {target_description, action:'click'|'hover'} | inspect_screen {question} | wait_ms {ms}\n" +
            "Rules:\n" +
            "1. Pick ONE concrete tool call per step (or finish when the goal is genuinely verified).\n" +
            "2. Check previous step's stdout/exit_code/screen_changed! NEVER say done until verified by real tool output or screenshot.\n" +
            "3. In Blender: prefer blender_exec (bpy script) over slow GUI menu clicking! If modifying a live scene, use F3 or bpy script and verify.\n" +
            "4. Never repeat the exact same failing call; change strategy (e.g. search web, download, write script, use keyboard shortcut).\n" +
            "Return ONLY strict JSON:\n" +
            "{\"done\":bool,\"summary\":\"short Persian summary\",\"verify_note\":\"evidence\",\"tool\":\"name_if_not_done\",\"args\":{...}}";

        for (int step = 1; step <= maxSteps; step++)
        {
            ct.ThrowIfCancellationRequested();
            if (_engine.Stop.IsStopped)
                return new JsonObject { ["ok"] = false, ["stopped"] = true, ["steps"] = step - 1, ["error"] = "Emergency stop active." };

            var aw = Desktop.ActiveWindow();
            var shot = Desktop.CaptureJpeg(1024, 58);
            var promptSb = new StringBuilder();
            promptSb.AppendLine($"GOAL: {goal}");
            promptSb.AppendLine($"STEP: {step}/{maxSteps}");
            promptSb.AppendLine($"ACTIVE_WINDOW: {(aw != null ? $"{aw.Process}: {aw.Title}" : "unknown")}");
            promptSb.AppendLine($"BLENDER_EXE: {Desktop.FindBlenderExe() ?? "not found"}");
            if (history.Count > 0)
            {
                promptSb.AppendLine("PREVIOUS_STEPS:");
                foreach (var h in history.TakeLast(6)) promptSb.AppendLine("  " + h);
            }

            Vision.Result vr;
            try
            {
                vr = await _vision.GenerateAsync(
                    sys,
                    new[]
                    {
                        new JsonObject { ["text"] = promptSb.ToString() },
                        new JsonObject { ["inlineData"] = new JsonObject { ["mimeType"] = "image/jpeg", ["data"] = shot.Base64 } },
                    },
                    true,
                    ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { throw; }
            catch (Exception ex)
            {
                AgentLog.Write("GOAL", $"PLAN_ERR step={step}: {ex.Message}");
                return new JsonObject { ["ok"] = false, ["steps"] = step - 1, ["error"] = "Planner error: " + ex.Message };
            }

            JsonObject? plan;
            try
            {
                var cleaned = vr.Text.Trim();
                if (cleaned.StartsWith("```"))
                {
                    var lines = cleaned.Split('\n').ToList();
                    lines.RemoveAt(0);
                    if (lines.Count > 0 && lines[^1].TrimStart().StartsWith("```")) lines.RemoveAt(lines.Count - 1);
                    cleaned = string.Join("\n", lines).Trim();
                }
                plan = JsonNode.Parse(cleaned) as JsonObject;
            }
            catch (Exception ex)
            {
                history.Add($"step {step}: INVALID_JSON ({ex.Message}) raw={vr.Text[..Math.Min(120, vr.Text.Length)]}");
                continue;
            }

            if (plan == null) continue;
            bool done = AgentEngine.Bool(plan, "done");
            string summary = AgentEngine.Str(plan, "summary");
            string verify = AgentEngine.Str(plan, "verify_note");

            if (done)
            {
                AgentLog.Write("GOAL", $"DONE step={step} ({swTotal.ElapsedMilliseconds}ms): {summary} | verify={verify}");
                onProgress?.Invoke($"✅ پایان مأموریت ({step} مرحله): {summary}");
                return new JsonObject
                {
                    ["ok"] = true,
                    ["done"] = true,
                    ["steps"] = step - 1,
                    ["elapsed_ms"] = (int)swTotal.ElapsedMilliseconds,
                    ["summary"] = summary,
                    ["verify_note"] = verify,
                };
            }

            string tool = AgentEngine.Str(plan, "tool");
            var args = plan["args"] as JsonObject ?? new JsonObject();
            if (string.IsNullOrWhiteSpace(tool) || tool == "execute_goal")
            {
                history.Add($"step {step}: skipped invalid tool '{tool}'");
                continue;
            }

            onProgress?.Invoke($"🤖 مرحله {step}/{maxSteps}: {tool} — {summary}");
            AgentLog.Write("GOAL", $"STEP {step}: {tool} args={args.ToJsonString()}");

            var res = await _engine.ExecuteToolDirectAsync(tool, args, ct).ConfigureAwait(false);
            var resStr = res.ToJsonString();
            if (resStr.Length > 420) resStr = resStr[..420] + "...";
            history.Add($"step {step} [{tool}] => {resStr}");
        }

        AgentLog.Write("GOAL", $"MAX_STEPS reached ({maxSteps}) in {swTotal.ElapsedMilliseconds}ms");
        return new JsonObject
        {
            ["ok"] = false,
            ["steps"] = maxSteps,
            ["elapsed_ms"] = (int)swTotal.ElapsedMilliseconds,
            ["error"] = $"Reached max steps ({maxSteps}) before verifying completion.",
            ["last_step"] = history.LastOrDefault() ?? "",
        };
    }
}
