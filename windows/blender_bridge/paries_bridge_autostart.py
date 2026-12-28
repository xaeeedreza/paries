"""
Paries Live Blender Bridge v2 (Auto-Start)
Loopback-only TCP JSON-lines server on 127.0.0.1:9879.
- Skips automatically in --background headless mode.
- Executes 100% of bpy calls safely on Blender's main UI thread via bpy.app.timers.
- Safe mode-restore: if a script throws while in EDIT/SCULPT mode, restores OBJECT mode cleanly!
- Ops: ping | exec | list_objects_detail | undo | redo | screenshot_viewport
- Zero modifications to userpref.blend or any third-party addon.
"""
import contextlib
import io
import json
import os
import queue
import socket
import tempfile
import threading
import traceback

import bpy

HOST = "127.0.0.1"
PORT = 9879

_REQ_QUEUE = queue.Queue()
_SERVER_STARTED = False
_SOCKET = None


def _redraw_viewports():
    try:
        for wm in bpy.data.window_managers:
            for win in wm.windows:
                for area in win.screen.areas:
                    if area.type in {"VIEW_3D", "OUTLINER", "PROPERTIES", "NODE_EDITOR", "TIMELINE"}:
                        area.tag_redraw()
    except Exception:
        pass


def _ensure_object_mode():
    try:
        obj = bpy.context.active_object
        if obj and obj.mode != "OBJECT":
            bpy.ops.object.mode_set(mode="OBJECT")
    except Exception:
        pass


def _scene_summary():
    try:
        objs = [o.name for o in bpy.data.objects]
        active = bpy.context.active_object.name if bpy.context.active_object else None
        blend_file = bpy.data.filepath or ""
        return objs[:100], active, blend_file
    except Exception:
        return [], None, ""


def _objects_detail():
    items = []
    for o in list(bpy.data.objects)[:80]:
        info = {
            "name": o.name,
            "type": o.type,
            "location": [round(float(v), 3) for v in o.location],
            "dimensions": [round(float(v), 3) for v in o.dimensions],
            "materials": [m.name for m in getattr(o.data, "materials", []) if m] if o.data else [],
            "modifiers": [m.name for m in o.modifiers],
        }
        if o.type == "MESH" and o.data:
            info["verts"] = len(o.data.vertices)
            info["faces"] = len(o.data.polygons)
        items.append(info)
    return items


def _drain_queue():
    try:
        while not _REQ_QUEUE.empty():
            req, done_ev, out = _REQ_QUEUE.get_nowait()
            op = req.get("op", "exec")

            if op == "ping":
                objs, active, fp = _scene_summary()
                out["resp"] = {
                    "ok": True,
                    "pong": True,
                    "bridge_version": "2.0",
                    "blender_version": bpy.app.version_string,
                    "objects": objs,
                    "active_object": active,
                    "blend_file": fp,
                }
                done_ev.set()
                continue

            if op == "list_objects_detail":
                out["resp"] = {"ok": True, "details": _objects_detail(), "blend_file": bpy.data.filepath or ""}
                done_ev.set()
                continue

            if op in ("undo", "redo"):
                try:
                    if op == "undo":
                        bpy.ops.ed.undo()
                    else:
                        bpy.ops.ed.redo()
                    _redraw_viewports()
                    objs, active, fp = _scene_summary()
                    out["resp"] = {"ok": True, "op": op, "objects": objs, "active_object": active, "blend_file": fp}
                except Exception:
                    out["resp"] = {"ok": False, "error": traceback.format_exc()[-1500:]}
                done_ev.set()
                continue

            if op == "screenshot_viewport":
                dest = req.get("path") or os.path.join(tempfile.gettempdir(), "paries_blender_vp.png")
                try:
                    os.makedirs(os.path.dirname(dest), exist_ok=True)
                    bpy.ops.screen.screenshot(filepath=dest)
                    out["resp"] = {"ok": os.path.exists(dest), "path": dest}
                except Exception:
                    out["resp"] = {"ok": False, "error": traceback.format_exc()[-1500:]}
                done_ev.set()
                continue

            code = req.get("code", "")
            save_path = req.get("save_path") or ""
            stdout_buf = io.StringIO()
            stderr_buf = io.StringIO()
            ok = True
            err = ""
            try:
                try:
                    bpy.ops.ed.undo_push(message="Paries Live Command")
                except Exception:
                    pass
                ns = {"bpy": bpy, "__name__": "__main__"}
                with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
                    exec(compile(code, "<paries_live_v2>", "exec"), ns)
                    if save_path:
                        os.makedirs(os.path.dirname(save_path), exist_ok=True)
                        bpy.ops.wm.save_as_mainfile(filepath=save_path)
            except Exception:
                ok = False
                err = traceback.format_exc()
                _ensure_object_mode()
            finally:
                _redraw_viewports()
                try:
                    bpy.context.view_layer.update()
                except Exception:
                    pass

            objs, active, fp = _scene_summary()
            out["resp"] = {
                "ok": ok,
                "stdout": stdout_buf.getvalue()[-2500:],
                "stderr": stderr_buf.getvalue()[-1500:],
                "error": err[-2000:],
                "objects": objs,
                "active_object": active,
                "blend_file": fp,
            }
            done_ev.set()
    except Exception:
        pass
    return 0.03


def _handle_client(conn):
    try:
        conn.settimeout(60.0)
        buf = b""
        while True:
            chunk = conn.recv(65536)
            if not chunk:
                break
            buf += chunk
            if b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                if not line.strip():
                    continue
                req = json.loads(line.decode("utf-8", errors="replace"))
                done_ev = threading.Event()
                out = {}
                _REQ_QUEUE.put((req, done_ev, out))
                finished = done_ev.wait(timeout=90.0)
                resp = out.get("resp") if finished else {"ok": False, "error": "Timed out waiting for Blender main thread."}
                conn.sendall((json.dumps(resp, ensure_ascii=False) + "\n").encode("utf-8"))
                break
    except Exception as exc:
        try:
            conn.sendall((json.dumps({"ok": False, "error": str(exc)}) + "\n").encode("utf-8"))
        except Exception:
            pass
    finally:
        try:
            conn.close()
        except Exception:
            pass


def _server_loop(sock):
    sock.listen(8)
    while True:
        try:
            conn, _ = sock.accept()
            threading.Thread(target=_handle_client, args=(conn,), daemon=True).start()
        except Exception:
            break


def register():
    global _SERVER_STARTED, _SOCKET
    if bpy.app.background or _SERVER_STARTED:
        return
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.bind((HOST, PORT))
        _SOCKET = sock
        _SERVER_STARTED = True
        bpy.app.timers.register(_drain_queue, first_interval=0.05, persistent=True)
        threading.Thread(target=_server_loop, args=(sock,), daemon=True).start()
        print(f"[PariesBridge v2] Live server listening on {HOST}:{PORT}")
    except OSError:
        pass


def unregister():
    global _SERVER_STARTED, _SOCKET
    try:
        if _SOCKET is not None:
            _SOCKET.close()
    except Exception:
        pass
    _SOCKET = None
    _SERVER_STARTED = False


if __name__ == "__main__":
    register()
