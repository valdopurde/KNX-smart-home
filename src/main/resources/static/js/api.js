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

export function connectSse({ onOpen, onError, onPing, onState, onRoomTempLog, onTelegram, onValloxEvent, onAppLog }) {
  const es = new EventSource("/api/events");
  es.onopen = () => onOpen?.();
  es.onerror = () => onError?.();
  es.addEventListener("ping", () => onPing?.());
  const listeners = [
    ["state", onState],
    ["roomTempLog", onRoomTempLog],
    ["telegram", onTelegram],
    ["valloxEvent", onValloxEvent],
    ["appLog", onAppLog]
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
