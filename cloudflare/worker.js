/**
 * Paries · پریس v5.1.1 — Cloudflare Worker Edge Relay, Multi-AI Proxy (Gemini + OpenAI + Claude),
 * Server-Enforced 14h Trial License Engine, Owner Purchase Inbox & Cross-Device Fleet Monitor.
 */

const DEFAULT_TRIAL_HOURS = 14;
const HOUR_MS = 3600 * 1000;
const YEAR_TTL_SEC = 365 * 24 * 3600;
const INBOX_TTL_SEC = 30 * 24 * 3600;

function corsHeaders(origin = "*") {
  return {
    "Access-Control-Allow-Origin": origin,
    "Access-Control-Allow-Methods": "GET, POST, PUT, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Paries-Token, x-goog-api-key, x-api-key, anthropic-version, OpenAI-Beta",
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

function sanitizeId(raw) {
  return String(raw || "").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 64);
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

async function handleClaudeRest(req, url, env) {
  const clientKey = (req.headers.get("x-api-key") || "").trim();
  const serverKey = (env.ANTHROPIC_API_KEY || "").trim();
  const key = clientKey.length > 10 ? clientKey : serverKey;
  if (!key) {
    return jsonResp({ ok: false, error: "Claude API key missing — set ANTHROPIC_API_KEY secret on Worker or enter your sk-ant-... key in app Settings." }, 503);
  }
  const subPath = url.pathname.replace(/^\/claude/, "") || "/v1/messages";
  const outParams = new URLSearchParams(url.searchParams);
  outParams.delete("token");
  const qs = outParams.toString();
  const body = req.method === "GET" || req.method === "HEAD" ? undefined : await req.arrayBuffer();
  const headers = new Headers();
  headers.set("x-api-key", key);
  headers.set("anthropic-version", req.headers.get("anthropic-version") || "2023-06-01");
  const ct = req.headers.get("Content-Type");
  if (ct) headers.set("Content-Type", ct);
  try {
    const resp = await fetch(`https://api.anthropic.com${subPath}${qs ? "?" + qs : ""}`, { method: req.method, headers, body });
    console.log(JSON.stringify({ event: "claude_rest", path: subPath, status: resp.status, keySource: clientKey.length > 10 ? "client" : "worker" }));
    const h = new Headers(resp.headers);
    Object.entries(corsHeaders()).forEach(([k, v]) => h.set(k, v));
    return new Response(resp.body, { status: resp.status, headers: h });
  } catch (e) {
    return jsonResp({ ok: false, error: String(e && e.message ? e.message : e) }, 502);
  }
}

// ---------------- Trial License (14h Server UTC) + Owner Inbox ----------------

async function getLicensePolicy(env) {
  if (!env.FLEET_KV) return { trialHours: DEFAULT_TRIAL_HOURS, lockAllBeforeMs: 0 };
  try {
    const raw = await env.FLEET_KV.get("cfg:license_policy");
    if (raw) {
      const p = JSON.parse(raw);
      return {
        trialHours: typeof p.trialHours === "number" && p.trialHours > 0 ? p.trialHours : DEFAULT_TRIAL_HOURS,
        lockAllBeforeMs: typeof p.lockAllBeforeMs === "number" ? p.lockAllBeforeMs : 0,
      };
    }
  } catch {}
  return { trialHours: DEFAULT_TRIAL_HOURS, lockAllBeforeMs: 0 };
}

function evaluateLicense(rec, policy, now) {
  const trialMs = policy.trialHours * HOUR_MS;
  const expiresAtMs = rec.firstSeenMs + trialMs + (rec.bonusMs || 0);
  if (rec.revoked === true) return { locked: true, reason: "revoked", expiresAtMs, remainingMs: 0 };
  if (rec.approved === true) return { locked: false, reason: "approved", expiresAtMs: expiresAtMs + 3650 * 24 * HOUR_MS, remainingMs: 3650 * 24 * HOUR_MS };
  if (policy.lockAllBeforeMs > 0 && rec.firstSeenMs < policy.lockAllBeforeMs) {
    return { locked: true, reason: "policy_cutoff", expiresAtMs, remainingMs: 0 };
  }
  const rem = expiresAtMs - now;
  if (rem <= 0) return { locked: true, reason: "trial_expired", expiresAtMs, remainingMs: 0 };
  return { locked: false, reason: "trial_active", expiresAtMs, remainingMs: rem };
}

async function handleLicenseCheck(req, env) {
  const now = Date.now();
  if (!env.FLEET_KV) {
    return jsonResp({ ok: true, locked: false, reason: "kv_unavailable", serverMs: now, trialHours: DEFAULT_TRIAL_HOURS, remainingMs: DEFAULT_TRIAL_HOURS * HOUR_MS });
  }
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const id = sanitizeId(data.deviceId);
  if (!id || id.length < 4) return jsonResp({ ok: false, error: "deviceId required" }, 400);
  const policy = await getLicensePolicy(env);
  const key = `lic:${id}`;
  let rec = null;
  try {
    const raw = await env.FLEET_KV.get(key);
    if (raw) rec = JSON.parse(raw);
  } catch {}

  let shouldWrite = false;
  if (!rec) {
    rec = {
      deviceId: id,
      name: String(data.name || id).slice(0, 64),
      platform: String(data.platform || "unknown").slice(0, 32),
      version: String(data.version || "5.1.1").slice(0, 24),
      firstSeenMs: now,
      lastSeenMs: now,
      approved: false,
      revoked: false,
      bonusMs: 0,
      note: "",
    };
    shouldWrite = true;
  } else {
    const newVer = String(data.version || rec.version || "5.1.1").slice(0, 24);
    const newName = String(data.name || rec.name || id).slice(0, 64);
    const newPlat = String(data.platform || rec.platform || "unknown").slice(0, 32);
    if (now - (rec.lastSeenMs || 0) > 60_000 || rec.version !== newVer || rec.name !== newName) {
      rec.lastSeenMs = now;
      rec.version = newVer;
      rec.name = newName;
      rec.platform = newPlat;
      shouldWrite = true;
    }
  }
  if (shouldWrite) {
    await env.FLEET_KV.put(key, JSON.stringify(rec), { expirationTtl: YEAR_TTL_SEC });
  }
  const ev = evaluateLicense(rec, policy, now);
  console.log(JSON.stringify({ event: "license_check", platform: rec.platform, version: rec.version, locked: ev.locked, reason: ev.reason }));
  return jsonResp({
    ok: true,
    deviceId: id,
    locked: ev.locked,
    reason: ev.reason,
    firstSeenMs: rec.firstSeenMs,
    expiresAtMs: ev.expiresAtMs,
    remainingMs: ev.remainingMs,
    approved: !!rec.approved,
    revoked: !!rec.revoked,
    trialHours: policy.trialHours,
    serverMs: now,
  });
}

async function handleLicenseList(env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound", licenses: [] }, 503);
  const now = Date.now();
  const policy = await getLicensePolicy(env);
  const listed = await env.FLEET_KV.list({ prefix: "lic:", limit: 200 });
  const licenses = [];
  for (const k of listed.keys) {
    const raw = await env.FLEET_KV.get(k.name);
    if (!raw) continue;
    try {
      const rec = JSON.parse(raw);
      const ev = evaluateLicense(rec, policy, now);
      licenses.push({ ...rec, locked: ev.locked, reason: ev.reason, remainingMs: ev.remainingMs, expiresAtMs: ev.expiresAtMs });
    } catch {}
  }
  licenses.sort((a, b) => (b.lastSeenMs || 0) - (a.lastSeenMs || 0));
  return jsonResp({ ok: true, count: licenses.length, policy, serverMs: now, licenses });
}

async function handleLicenseSet(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound" }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const id = sanitizeId(data.deviceId);
  const action = String(data.action || "").trim().toLowerCase();
  if (!id || !action) return jsonResp({ ok: false, error: "deviceId and action required" }, 400);
  const key = `lic:${id}`;
  const now = Date.now();
  let rec = null;
  try { const raw = await env.FLEET_KV.get(key); if (raw) rec = JSON.parse(raw); } catch {}
  if (!rec) {
    rec = { deviceId: id, name: id, platform: "unknown", version: "?", firstSeenMs: now, lastSeenMs: now, approved: false, revoked: false, bonusMs: 0, note: "" };
  }
  if (action === "approve") { rec.approved = true; rec.revoked = false; }
  else if (action === "revoke") { rec.revoked = true; rec.approved = false; }
  else if (action === "unrevoke") { rec.revoked = false; }
  else if (action === "extend24h") { rec.revoked = false; rec.bonusMs = (rec.bonusMs || 0) + 24 * HOUR_MS; }
  else if (action === "extend7d") { rec.revoked = false; rec.bonusMs = (rec.bonusMs || 0) + 7 * 24 * HOUR_MS; }
  else if (action === "reset14h") { rec.revoked = false; rec.approved = false; rec.firstSeenMs = now; rec.bonusMs = 0; }
  else return jsonResp({ ok: false, error: "Unknown action" }, 400);
  if (typeof data.note === "string") rec.note = data.note.slice(0, 120);
  await env.FLEET_KV.put(key, JSON.stringify(rec), { expirationTtl: YEAR_TTL_SEC });
  const policy = await getLicensePolicy(env);
  const ev = evaluateLicense(rec, policy, now);
  console.log(JSON.stringify({ event: "license_set", action, locked: ev.locked }));
  return jsonResp({ ok: true, license: { ...rec, locked: ev.locked, reason: ev.reason, remainingMs: ev.remainingMs } });
}

async function handleLicensePolicy(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound" }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const cur = await getLicensePolicy(env);
  const next = {
    trialHours: typeof data.trialHours === "number" && data.trialHours >= 0.5 && data.trialHours <= 720 ? data.trialHours : cur.trialHours,
    lockAllBeforeMs: data.lockAllExisting === true ? Date.now() : (typeof data.lockAllBeforeMs === "number" ? data.lockAllBeforeMs : cur.lockAllBeforeMs),
  };
  await env.FLEET_KV.put("cfg:license_policy", JSON.stringify(next), { expirationTtl: YEAR_TTL_SEC });
  return jsonResp({ ok: true, policy: next });
}

async function handleSupportMessage(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "Store unavailable" }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const deviceId = sanitizeId(data.deviceId || "anon");
  const message = String(data.message || "").trim().slice(0, 600);
  if (message.length < 3) return jsonResp({ ok: false, error: "پیام خیلی کوتاه است." }, 400);

  // Simple per-device anti-spam throttle (15s)
  const throttleKey = `rl:msg:${deviceId}`;
  const seen = await env.FLEET_KV.get(throttleKey);
  if (seen) return jsonResp({ ok: false, error: "لطفاً ۱۵ ثانیه صبر کنید و دوباره ارسال کنید." }, 429);
  await env.FLEET_KV.put(throttleKey, "1", { expirationTtl: 60 });

  const now = Date.now();
  const id = `${now}_${deviceId.slice(0, 16)}`;
  const entry = {
    id,
    deviceId,
    name: String(data.name || "").trim().slice(0, 64),
    contact: String(data.contact || "").trim().slice(0, 96),
    platform: String(data.platform || "unknown").slice(0, 32),
    version: String(data.version || "5.1.1").slice(0, 24),
    message,
    sentAtMs: now,
  };
  await env.FLEET_KV.put(`inbox:${id}`, JSON.stringify(entry), { expirationTtl: INBOX_TTL_SEC });

  // Optional instant Telegram alert to Owner (if TG_OWNER_BOT_TOKEN & TG_OWNER_CHAT_ID secrets exist)
  if (env.TG_OWNER_BOT_TOKEN && env.TG_OWNER_CHAT_ID) {
    try {
      const txt = `🔔 پیام خرید/تمدید Paries\nدستگاه: ${entry.deviceId}\nنام: ${entry.name || "-"}\nراه ارتباطی: ${entry.contact || "-"}\nپلتفرم: ${entry.platform} (v${entry.version})\nپیام: ${entry.message}`;
      await fetch(`https://api.telegram.org/bot${env.TG_OWNER_BOT_TOKEN}/sendMessage`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ chat_id: env.TG_OWNER_CHAT_ID, text: txt }),
      });
    } catch {}
  }
  console.log(JSON.stringify({ event: "support_message", platform: entry.platform }));
  return jsonResp({ ok: true, id, sentAtMs: now });
}

async function handleSupportInbox(env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound", messages: [] }, 503);
  const listed = await env.FLEET_KV.list({ prefix: "inbox:", limit: 100 });
  const messages = [];
  for (const k of listed.keys) {
    const raw = await env.FLEET_KV.get(k.name);
    if (raw) { try { messages.push(JSON.parse(raw)); } catch {} }
  }
  messages.sort((a, b) => (b.sentAtMs || 0) - (a.sentAtMs || 0));
  return jsonResp({ ok: true, count: messages.length, messages });
}

async function handleSupportDelete(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound" }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const id = sanitizeId(data.id);
  if (!id) return jsonResp({ ok: false, error: "id required" }, 400);
  await env.FLEET_KV.delete(`inbox:${id}`);
  return jsonResp({ ok: true, deleted: id });
}

// ---------------- Cross-Device Fleet Monitor ----------------

async function handleFleetHeartbeat(req, env) {
  if (!env.FLEET_KV) return jsonResp({ ok: false, error: "FLEET_KV not bound." }, 503);
  let data = {};
  try { data = await req.json(); } catch { return jsonResp({ ok: false, error: "Invalid JSON" }, 400); }
  const id = sanitizeId(data.deviceId);
  if (!id) return jsonResp({ ok: false, error: "deviceId required" }, 400);
  const entry = {
    deviceId: id,
    name: String(data.name || id).slice(0, 64),
    platform: String(data.platform || "unknown").slice(0, 24),
    edition: String(data.edition || "user").slice(0, 16),
    version: String(data.version || "5.1.1").slice(0, 24),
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
      const policy = await getLicensePolicy(env);
      return jsonResp({
        ok: true,
        relay: "paries-v5.1.1",
        geminiKeyCount: geminiKeys(env).length,
        openaiConfigured: !!(env.OPENAI_API_KEY && env.OPENAI_API_KEY.trim().length > 10),
        claudeConfigured: !!(env.ANTHROPIC_API_KEY && env.ANTHROPIC_API_KEY.trim().length > 10),
        fleetEnabled: !!env.FLEET_KV,
        licenseEnabled: !!env.FLEET_KV,
        trialHours: policy.trialHours,
        authRequired: true,
        cfColo: (req.cf && req.cf.colo) || "unknown",
        cfCountry: (req.cf && req.cf.country) || "unknown",
      });
    }

    // Public license check & purchase/renewal message (NO owner secret required)
    if (url.pathname === "/license/check" && req.method === "POST") return handleLicenseCheck(req, env);
    if (url.pathname === "/support/message" && req.method === "POST") return handleSupportMessage(req, env);

    // Protected Owner + Relay routes
    if (!isAuthorized(req, url, env)) {
      return jsonResp({ ok: false, error: "Unauthorized — invalid or missing RELAY_TOKEN." }, 401);
    }
    if (url.pathname === "/fleet/heartbeat" && req.method === "POST") return handleFleetHeartbeat(req, env);
    if (url.pathname === "/fleet/devices" && req.method === "GET") return handleFleetList(env);
    if (url.pathname === "/license/list" && req.method === "GET") return handleLicenseList(env);
    if (url.pathname === "/license/set" && req.method === "POST") return handleLicenseSet(req, env);
    if (url.pathname === "/license/policy" && req.method === "POST") return handleLicensePolicy(req, env);
    if (url.pathname === "/support/inbox" && req.method === "GET") return handleSupportInbox(env);
    if (url.pathname === "/support/delete" && req.method === "POST") return handleSupportDelete(req, env);
    if (url.pathname === "/ws/gemini") return handleGeminiWs(env);
    if (url.pathname === "/ws/openai") return handleOpenAiWs(url, env);
    if (url.pathname.startsWith("/gemini/")) return handleGeminiRest(req, url, env);
    if (url.pathname.startsWith("/openai/")) return handleOpenAiRest(req, url, env);
    if (url.pathname.startsWith("/claude/")) return handleClaudeRest(req, url, env);
    return jsonResp({ ok: false, error: "Route not found." }, 404);
  },
};
