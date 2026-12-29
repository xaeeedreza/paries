/**
 * Paries · پریس v5.1.0 — Cloudflare Worker Edge Relay + Cross-Device Fleet Monitor
 * Zero-VPN proxy + automatic multi-key rotation (3 Gemini keys) + OpenAI REST/Realtime WS + KV Fleet Monitor.
 */

function corsHeaders(origin = "*") {
  return {
    "Access-Control-Allow-Origin": origin,
    "Access-Control-Allow-Methods": "GET, POST, PUT, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Paries-Token, x-goog-api-key, OpenAI-Beta",
  };
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const max = Math.max(a.length, b.length);
  let diff = a.length ^ b.length;
  for (let i = 0; i < max; i++) diff |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return diff === 0;
}

function isAuthorized(req, url, env) {
  if (!env.RELAY_TOKEN) return false;
  const headerTok = req.headers.get("X-Paries-Token") || "";
  const auth = req.headers.get("Authorization") || "";
  const bearerTok = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  const queryTok = url.searchParams.get("token") || "";
  return timingSafeEqual(headerTok, env.RELAY_TOKEN) || timingSafeEqual(bearerTok, env.RELAY_TOKEN) || timingSafeEqual(queryTok, env.RELAY_TOKEN);
}

function geminiKeys(env) {
  return [env.GEMINI_KEY_1, env.GEMINI_KEY_2, env.GEMINI_KEY_3].map((k) => (k || "").trim()).filter((k) => k.length > 10);
}

function jsonResp(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...corsHeaders() },
  });
}

function safeCloseWs(ws, code, reason) {
  const valid = code === 1000 || (typeof code === "number" && code >= 3000 && code <= 4999);
  try { ws.close(valid ? code : 1000, typeof reason === "string" ? reason.slice(0, 120) : ""); } catch {}
}

async function pipeWebSockets(clientWs, upstreamWs, tag = "ws") {
  clientWs.accept();
  upstreamWs.accept();
  clientWs.addEventListener("message", (ev) => { try { upstreamWs.send(ev.data); } catch {} });
  upstreamWs.addEventListener("message", (ev) => { try { clientWs.send(ev.data); } catch {} });
  clientWs.addEventListener("close", (ev) => {
    console.log(JSON.stringify({ event: "ws_client_close", tag, code: ev.code, reason: ev.reason || "" }));
    safeCloseWs(upstreamWs, ev.code, ev.reason);
  });
  upstreamWs.addEventListener("close", (ev) => {
    console.log(JSON.stringify({ event: "ws_upstream_close", tag, code: ev.code, reason: ev.reason || "" }));
    safeCloseWs(clientWs, ev.code, ev.reason);
  });
  clientWs.addEventListener("error", () => safeCloseWs(upstreamWs, 1011, "client_error"));
  upstreamWs.addEventListener("error", () => safeCloseWs(clientWs, 1011, "upstream_error"));
}

async function handleGeminiWs(env) {
  const keys = geminiKeys(env);
  if (keys.length === 0) return jsonResp({ ok: false, error: "No GEMINI_KEY_* secrets configured." }, 503);
  let lastStatus = 502;
  let lastErr = "";
  for (let i = 0; i < keys.length; i++) {
    const upstreamUrl = `https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${encodeURIComponent(keys[i])}`;
    try {
      const resp = await fetch(upstreamUrl, { headers: { Upgrade: "websocket" } });
      console.log(JSON.stringify({ event: "gemini_ws", keySlot: i + 1, status: resp.status }));
      if (resp.status === 101 && resp.webSocket) {
        const pair = new WebSocketPair();
        const [client, server] = Object.values(pair);
        pipeWebSockets(server, resp.webSocket, `gemini_slot_${i + 1}`);
        return new Response(null, { status: 101, webSocket: client });
      }
      lastStatus = resp.status;
      lastErr = await resp.text().catch(() => "");
    } catch (e) {
      lastErr = String(e && e.message ? e.message : e);
      console.log(JSON.stringify({ event: "gemini_ws_err", keySlot: i + 1, error: lastErr.slice(0, 120) }));
    }
  }
  return jsonResp({ ok: false, error: `All ${keys.length} Gemini keys failed WS upgrade`, status: lastStatus, detail: lastErr.slice(0, 240) }, lastStatus);
}

async function handleOpenAiWs(url, env) {
  const key = (env.OPENAI_API_KEY || "").trim();
  if (!key) return jsonResp({ ok: false, error: "OPENAI_API_KEY secret not configured." }, 503);
  const model = url.searchParams.get("model") || "gpt-realtime-2.1-mini";
  try {
    const resp = await fetch(`https://api.openai.com/v1/realtime?model=${encodeURIComponent(model)}`, {
      headers: { Upgrade: "websocket", Authorization: `Bearer ${key}` },
    });
    console.log(JSON.stringify({ event: "openai_ws", model, status: resp.status }));
    if (resp.status === 101 && resp.webSocket) {
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      pipeWebSockets(server, resp.webSocket, "openai");
      return new Response(null, { status: 101, webSocket: client });
    }
    const errText = await resp.text().catch(() => "");
    return jsonResp({ ok: false, error: "OpenAI Realtime upgrade failed", status: resp.status, detail: errText.slice(0, 280) }, resp.status);
  } catch (e) {
    return jsonResp({ ok: false, error: String(e && e.message ? e.message : e) }, 502);
  }
}

async function handleGeminiRest(req, url, env) {
  const keys = geminiKeys(env);
  if (keys.length === 0) return jsonResp({ ok: false, error: "No GEMINI_KEY_* secrets configured." }, 503);
  const subPath = url.pathname.replace(/^\/gemini/, "") || "/v1beta/models";
  const outParams = new URLSearchParams(url.searchParams);
  outParams.delete("token"); outParams.delete("key");
  const qs = outParams.toString();
  const body = req.method === "GET" || req.method === "HEAD" ? undefined : await req.arrayBuffer();
  let lastResp = null;
  let lastErr = "";
  for (let i = 0; i < keys.length; i++) {
    const headers = new Headers();
    headers.set("x-goog-api-key", keys[i]);
    const ct = req.headers.get("Content-Type");
    if (ct) headers.set("Content-Type", ct);
    try {
      const resp = await fetch(`https://generativelanguage.googleapis.com${subPath}${qs ? "?" + qs : ""}`, { method: req.method, headers, body });
      console.log(JSON.stringify({ event: "gemini_rest", path: subPath, keySlot: i + 1, status: resp.status }));
      if (resp.ok || (resp.status !== 429 && resp.status !== 403 && resp.status !== 500 && resp.status !== 503)) {
        const h = new Headers(resp.headers);
        Object.entries(corsHeaders()).forEach(([k, v]) => h.set(k, v));
        h.set("X-Paries-Key-Slot", String(i + 1));
        return new Response(resp.body, { status: resp.status, headers: h });
      }
      lastResp = resp;
    } catch (e) {
      lastErr = String(e && e.message ? e.message : e);
      console.log(JSON.stringify({ event: "gemini_rest_err", path: subPath, keySlot: i + 1, error: lastErr.slice(0, 120) }));
    }
  }
  if (!lastResp) return jsonResp({ ok: false, error: `All ${keys.length} Gemini keys threw network error`, detail: lastErr.slice(0, 240) }, 502);
  const h = new Headers(lastResp.headers);
  Object.entries(corsHeaders()).forEach(([k, v]) => h.set(k, v));
  return new Response(lastResp.body, { status: lastResp.status, headers: h });
}

async function handleOpenAiRest(req, url, env) {
  const key = (env.OPENAI_API_KEY || "").trim();
  if (!key) return jsonResp({ ok: false, error: "OPENAI_API_KEY secret not configured." }, 503);
  const subPath = url.pathname.replace(/^\/openai/, "") || "/v1/models";
  const outParams = new URLSearchParams(url.searchParams);
  outParams.delete("token");
  const qs = outParams.toString();
  const body = req.method === "GET" || req.method === "HEAD" ? undefined : await req.arrayBuffer();
  const headers = new Headers();
  headers.set("Authorization", `Bearer ${key}`);
  const ct = req.headers.get("Content-Type");
  if (ct) headers.set("Content-Type", ct);
  const resp = await fetch(`https://api.openai.com${subPath}${qs ? "?" + qs : ""}`, { method: req.method, headers, body });
  console.log(JSON.stringify({ event: "openai_rest", path: subPath, status: resp.status }));
  const h = new Headers(resp.headers);
  Object.entries(corsHeaders()).forEach(([k, v]) => h.set(k, v));
  return new Response(resp.body, { status: resp.status, headers: h });
}

async function handleFleetHeartbeat(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound." }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const id = String(data.deviceId || "").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 64);
  if (!id) return jsonResp({ ok: false, error: "deviceId required" }, 400);
  const entry = {
    deviceId: id,
    name: String(data.name || id).slice(0, 64),
    platform: String(data.platform || "unknown").slice(0, 24),
    edition: String(data.edition || "user").slice(0, 16),
    version: String(data.version || "5.1.0").slice(0, 24),
    status: String(data.status || "online").slice(0, 48),
    activeAction: String(data.activeAction || "").slice(0, 120),
    batteryPct: typeof data.batteryPct === "number" ? data.batteryPct : -1,
    rttMs: typeof data.rttMs === "number" ? data.rttMs : 0,
    lastSeenMs: Date.now(),
    cfColo: (req.cf && req.cf.colo) || "unknown",
  };
  await env.FLEET_KV.put(`dev:${id}`, JSON.stringify(entry), { expirationTtl: 86400 });
  return jsonResp({ ok: true, saved: entry });
}

async function handleFleetList(env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound.", devices: [] }, 503);
  const listed = await env.FLEET_KV.list({ prefix: "dev:", limit: 50 });
  const devices = [];
  for (const k of listed.keys) {
    const raw = await env.FLEET_KV.get(k.name);
    if (raw) { try { devices.push(JSON.parse(raw)); } catch {} }
  }
  devices.sort((a, b) => (b.lastSeenMs || 0) - (a.lastSeenMs || 0));
  return jsonResp({ ok: true, count: devices.length, serverMs: Date.now(), devices });
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: corsHeaders() });
    if (url.pathname === "/health" || url.pathname === "/") {
      return jsonResp({
        ok: true,
        relay: "paries-v5.1",
        geminiKeyCount: geminiKeys(env).length,
        openaiConfigured: !!(env.OPENAI_API_KEY && env.OPENAI_API_KEY.trim().length > 10),
        fleetEnabled: !!env.FLEET_KV,
        authRequired: true,
        cfColo: (req.cf && req.cf.colo) || "unknown",
        cfCountry: (req.cf && req.cf.country) || "unknown",
      });
    }
    if (!isAuthorized(req, url, env)) {
      return jsonResp({ ok: false, error: "Unauthorized — invalid or missing RELAY_TOKEN." }, 401);
    }
    if (url.pathname === "/fleet/heartbeat" && req.method === "POST") return handleFleetHeartbeat(req, env);
    if (url.pathname === "/fleet/devices" && req.method === "GET") return handleFleetList(env);
    if (url.pathname === "/ws/gemini") return handleGeminiWs(env);
    if (url.pathname === "/ws/openai") return handleOpenAiWs(url, env);
    if (url.pathname.startsWith("/gemini/")) return handleGeminiRest(req, url, env);
    if (url.pathname.startsWith("/openai/")) return handleOpenAiRest(req, url, env);
    return jsonResp({ ok: false, error: "Route not found." }, 404);
  },
};
