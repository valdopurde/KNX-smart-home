const DEFAULT_TIMEOUT_MS = 10_000;

function withTimeout(opts = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
  if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function") {
    return { opts: { ...opts, signal: AbortSignal.timeout(timeoutMs) }, cleanup: () => {} };
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("Request timed out")), timeoutMs);
  return { opts: { ...opts, signal: controller.signal }, cleanup: () => clearTimeout(timer) };
}

async function apiRequest(method, url, body?) {
  const baseOpts: any = { method };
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

export function mergeStatePatch(prevState, patch): { state: any; changed: any } {
  if (!prevState || !patch || typeof patch !== "object") {
    return { state: prevState, changed: {} };
  }
  const next = { ...prevState };
  const changed = {
    rooms: false,
    apartment: false,
    server: false,
    timers: false,
    connections: false,
    connKnx: false,
    connVallox: false,
    connCo2: false
  };

  if (typeof patch.timestamp === "string") {
    next.timestamp = patch.timestamp;
  }
  if (typeof patch.mode === "string") {
    next.mode = patch.mode;
  }
  if (Array.isArray(patch.rooms)) {
    next.rooms = patch.rooms;
    changed.rooms = true;
  }
  if (patch.apartment && typeof patch.apartment === "object") {
    next.apartment = patch.apartment;
    changed.apartment = true;
  }
  if (patch.server && typeof patch.server === "object") {
    next.server = patch.server;
    changed.server = true;
  }
  if (Array.isArray(patch.timers) || Array.isArray(patch.coolingTimers)
      || Array.isArray(patch.valloxTempTimers) || Array.isArray(patch.timerTargets)) {
    if (Array.isArray(patch.timers)) next.timers = patch.timers;
    if (Array.isArray(patch.coolingTimers)) next.coolingTimers = patch.coolingTimers;
    if (Array.isArray(patch.valloxTempTimers)) next.valloxTempTimers = patch.valloxTempTimers;
    if (Array.isArray(patch.timerTargets)) next.timerTargets = patch.timerTargets;
    changed.timers = true;
  }
  if (patch.connections && typeof patch.connections === "object") {
    const nextConn = { ...(prevState.connections || {}) };
    if (patch.connections.baosRest !== undefined) {
      nextConn.baosRest = patch.connections.baosRest;
      changed.connKnx = true;
    }
    if (patch.connections.knxTunnel !== undefined) {
      nextConn.knxTunnel = patch.connections.knxTunnel;
      changed.connKnx = true;
    }
    if (patch.connections.vallox !== undefined) {
      nextConn.vallox = patch.connections.vallox;
      changed.connVallox = true;
    }
    if (patch.connections.shelly !== undefined) {
      nextConn.shelly = patch.connections.shelly;
      changed.connVallox = true;
    }
    if (patch.connections.co2 !== undefined) {
      nextConn.co2 = patch.connections.co2;
      changed.connCo2 = true;
    }
    changed.connections = changed.connKnx || changed.connVallox || changed.connCo2;
    if (changed.connections) {
      next.connections = nextConn;
    }
  }
  return { state: next, changed };
}

export function connectSse({ clientId, roomTempLogCursor, onOpen, onError, onPing, onState, onStatePatch, onRoomTempLog }) {
  const url = buildSseUrl(clientId, roomTempLogCursor);
  const es = new EventSource(url);
  es.onopen = () => onOpen?.();
  es.onerror = () => onError?.();
  es.addEventListener("ping", () => onPing?.());
  const listeners = [
    ["state", onState],
    ["statePatch", onStatePatch],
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
