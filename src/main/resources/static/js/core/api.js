const DEFAULT_TIMEOUT_MS = 10_000;

function withTimeout(opts = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
  if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function") {
    return { opts: { ...opts, signal: AbortSignal.timeout(timeoutMs) }, cleanup: () => {} };
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("Request timed out")), timeoutMs);
  return { opts: { ...opts, signal: controller.signal }, cleanup: () => clearTimeout(timer) };
}

async function apiRequest(method, url, body) {
  const baseOpts = { method };
  if (body !== undefined) {
    baseOpts.headers = { "Content-Type": "application/json" };
    baseOpts.body = JSON.stringify(body);
  }
  const { opts, cleanup } = withTimeout(baseOpts);
  try {
    const resp = await fetch(url, opts);
    if (!resp.ok) {
      const errData = await resp.json().catch(() => ({}));
      throw new Error(errData.error || `HTTP ${resp.status}`);
    }
    const data = await resp.json();
    if (data && data.ok === false) {
      throw new Error(data.error || `HTTP ${resp.status}`);
    }
    return data;
  } finally {
    cleanup();
  }
}

export function apiGet(url) {
  return apiRequest("GET", url);
}

export function apiPost(url, body = {}) {
  return apiRequest("POST", url, body);
}

export function apiPut(url, body = {}) {
  return apiRequest("PUT", url, body);
}

export function apiDelete(url) {
  return apiRequest("DELETE", url);
}

export function isSseActivityStale(lastActivityAtMs, startedAtMs, nowMs = Date.now(), staleAfterMs = 150_000) {
  const refAtMs = Math.max(Number(lastActivityAtMs) || 0, Number(startedAtMs) || 0);
  if (refAtMs <= 0) {
    return false;
  }
  return (nowMs - refAtMs) > staleAfterMs;
}

export function buildSseUrl(clientId, roomTempLogCursor = null) {
  const params = [];
  if (clientId) {
    params.push(`cid=${encodeURIComponent(clientId)}`);
  }
  if (roomTempLogCursor?.bootId && Number.isInteger(roomTempLogCursor.tempRev) && roomTempLogCursor.tempRev > 0) {
    params.push(`bootId=${encodeURIComponent(roomTempLogCursor.bootId)}`);
    params.push(`tempRev=${encodeURIComponent(String(roomTempLogCursor.tempRev))}`);
  }
  return params.length ? `/api/events?${params.join("&")}` : "/api/events";
}

export function buildSlimStateUrl(roomTempLogCursor = null) {
  const params = ["slim=1"];
  if (roomTempLogCursor?.bootId && Number.isInteger(roomTempLogCursor.tempRev) && roomTempLogCursor.tempRev > 0) {
    params.push(`bootId=${encodeURIComponent(roomTempLogCursor.bootId)}`);
    params.push(`tempRev=${encodeURIComponent(String(roomTempLogCursor.tempRev))}`);
  }
  return `/api/state?${params.join("&")}`;
}

export function connectSse({ clientId, roomTempLogCursor, onOpen, onError, onPing, onState, onRoomTempLog }) {
  const url = buildSseUrl(clientId, roomTempLogCursor);
  const es = new EventSource(url);
  es.onopen = () => onOpen?.();
  es.onerror = () => onError?.();
  es.addEventListener("ping", () => onPing?.());
  const listeners = [
    ["state", onState],
    ["roomTempLog", onRoomTempLog],
    ["roomTempLogDelta", onRoomTempLog]
  ];
  for (const [eventName, handler] of listeners) {
    es.addEventListener(eventName, (ev) => {
      try {
        handler?.(JSON.parse(ev.data));
      } catch (err) {
        console.error(`Bad ${eventName} event`, err);
      }
    });
  }
  return es;
}

export function notifySseDisconnect(clientId) {
  if (!clientId) return;
  const url = `/api/events/close?cid=${encodeURIComponent(clientId)}`;
  try {
    if (typeof navigator !== "undefined" && typeof navigator.sendBeacon === "function") {
      navigator.sendBeacon(url);
      return;
    }
  } catch {
    // Fallback below
  }
  try {
    fetch(url, { method: "POST", keepalive: true }).catch(() => {});
  } catch {
    // ignore
  }
}
