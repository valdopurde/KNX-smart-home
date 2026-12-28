const DEFAULT_TIMEOUT_MS = 10_000;
export const HEALTH_PING_TIMEOUT_MS = 1_000;

function withTimeout(opts: RequestInit = {}, timeoutMs = DEFAULT_TIMEOUT_MS): { opts: RequestInit; cleanup: () => void } {
  if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function") {
    return { opts: { ...opts, signal: AbortSignal.timeout(timeoutMs) }, cleanup: () => {} };
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("Request timed out")), timeoutMs);
  return { opts: { ...opts, signal: controller.signal }, cleanup: () => clearTimeout(timer) };
}

async function apiRequest<T = unknown>(method: string, url: string, body?: unknown): Promise<T> {
  const baseOpts: RequestInit = { method };
  if (body !== undefined) {
    baseOpts.headers = { "Content-Type": "application/json" };
    baseOpts.body = JSON.stringify(body);
  }
  const { opts, cleanup } = withTimeout(baseOpts);
  try {
    const resp = await fetch(url, opts);
    if (!resp.ok) {
      const errData = await resp.json().catch(() => ({})) as { error?: string };
      throw new Error(errData.error || `HTTP ${resp.status}`);
    }
    const raw: unknown = await resp.json();
    if (raw && typeof raw === "object" && (raw as { ok?: unknown }).ok === false) {
      const errMsg = (raw as { error?: unknown }).error;
      throw new Error(typeof errMsg === "string" && errMsg ? errMsg : `HTTP ${resp.status}`);
    }
    return raw as T;
  } finally {
    cleanup();
  }
}

export function apiGet<T = unknown>(url: string): Promise<T> {
  return apiRequest<T>("GET", url);
}

export function apiPost<T = unknown>(url: string, body: unknown = {}): Promise<T> {
  return apiRequest<T>("POST", url, body);
}

export function apiPut<T = unknown>(url: string, body: unknown = {}): Promise<T> {
  return apiRequest<T>("PUT", url, body);
}

export function apiDelete<T = unknown>(url: string): Promise<T> {
  return apiRequest<T>("DELETE", url);
}

export async function pingServer(timeoutMs = HEALTH_PING_TIMEOUT_MS): Promise<boolean> {
  const { opts, cleanup } = withTimeout({ method: "GET", cache: "no-store" }, timeoutMs);
  try {
    const resp = await fetch("/api/health", opts);
    return resp.ok;
  } catch {
    return false;
  } finally {
    cleanup();
  }
}

export function isSseActivityStale(
  lastActivityAtMs: unknown,
  startedAtMs: unknown,
  nowMs = Date.now(),
  staleAfterMs = 150_000
): boolean {
  const refAtMs = Math.max(Number(lastActivityAtMs) || 0, Number(startedAtMs) || 0);
  if (refAtMs <= 0) {
    return false;
  }
  return (nowMs - refAtMs) > staleAfterMs;
}

export function buildSseUrl(
  clientId?: string | null,
  roomTempLogCursor: RoomTempLogCursor | null = null
): string {
  const params: string[] = [];
  if (clientId) {
    params.push(`cid=${encodeURIComponent(clientId)}`);
  }
  if (roomTempLogCursor?.bootId && Number.isInteger(roomTempLogCursor.tempRev) && roomTempLogCursor.tempRev > 0) {
    params.push(`bootId=${encodeURIComponent(roomTempLogCursor.bootId)}`);
    params.push(`tempRev=${encodeURIComponent(String(roomTempLogCursor.tempRev))}`);
  }
  return params.length ? `/api/events?${params.join("&")}` : "/api/events";
}

export function buildSlimStateUrl(roomTempLogCursor: RoomTempLogCursor | null = null): string {
  const params = ["slim=1"];
  if (roomTempLogCursor?.bootId && Number.isInteger(roomTempLogCursor.tempRev) && roomTempLogCursor.tempRev > 0) {
    params.push(`bootId=${encodeURIComponent(roomTempLogCursor.bootId)}`);
    params.push(`tempRev=${encodeURIComponent(String(roomTempLogCursor.tempRev))}`);
  }
  return `/api/state?${params.join("&")}`;
}

export function mergeStatePatch(
  prevState: AppState | null,
  patch: StatePatch | null | undefined
): { state: AppState | null; changed: StateChangedFlags } {
  if (!prevState || !patch || typeof patch !== "object") {
    return { state: prevState, changed: {} };
  }
  const next: AppState = { ...prevState };
  const changed: StateChangedFlags = {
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
  if (Array.isArray(patch.timers) || Array.isArray(patch.valloxTempTimers)
      || Array.isArray(patch.timerTargets)) {
    if (Array.isArray(patch.timers)) next.timers = patch.timers;
    if (Array.isArray(patch.valloxTempTimers)) next.valloxTempTimers = patch.valloxTempTimers;
    if (Array.isArray(patch.timerTargets)) next.timerTargets = patch.timerTargets;
    changed.timers = true;
  }
  if (patch.connections && typeof patch.connections === "object") {
    const nextConn: ConnectionsState = { ...(prevState.connections || {}) };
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

export interface ConnectSseOptions {
  clientId?: string | null;
  roomTempLogCursor?: RoomTempLogCursor | null;
  onOpen?: () => void;
  onError?: () => void;
  onPing?: () => void;
  onState?: (data: AppState) => void;
  onStatePatch?: (data: StatePatch) => void;
  onRoomTempLog?: (data: RoomTempLogEvent) => void;
}

function addJsonEventListener<T>(
  es: EventSource,
  eventName: string,
  handler: ((data: T) => void) | undefined
): void {
  es.addEventListener(eventName, (ev) => {
    try {
      handler?.(JSON.parse((ev as MessageEvent<string>).data) as T);
    } catch (err) {
      console.error(`Bad ${eventName} event`, err);
    }
  });
}

export function connectSse({
  clientId,
  roomTempLogCursor,
  onOpen,
  onError,
  onPing,
  onState,
  onStatePatch,
  onRoomTempLog
}: ConnectSseOptions): EventSource {
  const url = buildSseUrl(clientId, roomTempLogCursor ?? null);
  const es = new EventSource(url);
  es.onopen = () => onOpen?.();
  es.onerror = () => onError?.();
  es.addEventListener("ping", () => onPing?.());
  addJsonEventListener<AppState>(es, "state", onState);
  addJsonEventListener<StatePatch>(es, "statePatch", onStatePatch);
  addJsonEventListener<RoomTempLogFullEvent>(es, "roomTempLog", onRoomTempLog);
  addJsonEventListener<RoomTempLogSingleEvent | RoomTempLogBatchEvent>(es, "roomTempLogDelta", onRoomTempLog);
  return es;
}

export function notifySseDisconnect(clientId: string | null | undefined): void {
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
