import {
  apiGet,
  buildSlimStateUrl,
  connectSse,
  HEALTH_PING_TIMEOUT_MS,
  isSseActivityStale,
  notifySseDisconnect,
  pingServer
} from "./api.ts";

export const SSE_CONNECT_TIMEOUT_MS = HEALTH_PING_TIMEOUT_MS;
export const SSE_RECONNECT_BASE_MS = 2_000;
export const SSE_RECONNECT_MAX_MS = 15_000;
const SSE_WAKE_STALE_MS = 135_000;
const SSE_WATCHDOG_CHECK_MS = 30_000;
const SSE_WATCHDOG_STALE_MS = 150_000;
export const SSE_HEALTH_PROBE_QUIET_MS = 65_000;

interface NetworkInformationLike {
  type?: string;
  addEventListener?: (type: string, listener: () => void) => void;
  removeEventListener?: (type: string, listener: () => void) => void;
}

function getNetworkConnection(): NetworkInformationLike | null {
  if (typeof navigator === "undefined") {
    return null;
  }
  const nav = navigator as Navigator & { connection?: NetworkInformationLike };
  return nav.connection ?? null;
}

function isTabVisible(): boolean {
  return document.visibilityState !== "hidden";
}

function isBrowserOffline(): boolean {
  if (typeof navigator !== "undefined" && navigator.onLine === false) {
    return true;
  }
  const netConn = getNetworkConnection();
  return netConn?.type === "none";
}

function getEventSourceClosedState(): number {
  return typeof EventSource !== "undefined" ? EventSource.CLOSED : 2;
}

function generateClientId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `c-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export interface SseLifecycleOptions {
  getState?: () => AppState | null;
  getStateVersion?: () => number;
  getRoomTempLogCursor?: () => RoomTempLogCursor | null;
  onConnectionChange?: (lost: boolean) => void;
  onState?: (data: AppState) => void;
  onStatePatch?: (data: StatePatch) => void;
  onRoomTempLog?: (data: RoomTempLogEvent) => void;
  onInitialLoadError?: (err: unknown) => void;
  onWake?: (opts?: { beforeRender?: boolean }) => void;
  onVisibilityChange?: (visible: boolean) => void;
  connectTimeoutMs?: number;
  watchdogCheckMs?: number;
  healthProbeQuietMs?: number;
  reconnectBaseDelayMs?: number;
  reconnectMaxDelayMs?: number;
  connectSseFn?: typeof connectSse;
  pingServerFn?: (timeoutMs?: number) => Promise<boolean>;
}

export function createSseLifecycle({
  getState,
  getStateVersion,
  getRoomTempLogCursor,
  onConnectionChange,
  onState,
  onStatePatch,
  onRoomTempLog,
  onInitialLoadError,
  onWake,
  onVisibilityChange,
  connectTimeoutMs = SSE_CONNECT_TIMEOUT_MS,
  watchdogCheckMs = SSE_WATCHDOG_CHECK_MS,
  healthProbeQuietMs = SSE_HEALTH_PROBE_QUIET_MS,
  reconnectBaseDelayMs = SSE_RECONNECT_BASE_MS,
  reconnectMaxDelayMs = SSE_RECONNECT_MAX_MS,
  connectSseFn = connectSse,
  pingServerFn = pingServer
}: SseLifecycleOptions) {
  let sseLost = false;
  let sseOpened = false;
  let hasReceivedSseState = false;
  let lastSseActivityAtMs = 0;
  let sseStartedAtMs = 0;
  let esRef: EventSource | null = null;
  let activeClientId: string | null = null;
  let initialLoadTimer: ReturnType<typeof setTimeout> | null = null;
  let connectTimer: ReturnType<typeof setTimeout> | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let reconnectAttempts = 0;
  let watchdogTimer: ReturnType<typeof setInterval> | null = null;
  let wakeFetchInFlight = false;
  let healthProbeSeq = 0;
  let cleanupListeners: (() => void) | null = null;

  function clearConnectTimer(): void {
    if (connectTimer) {
      clearTimeout(connectTimer);
      connectTimer = null;
    }
  }

  function clearReconnectTimer(): void {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
  }

  function scheduleReconnect(): void {
    clearReconnectTimer();
    if (!isTabVisible() || isBrowserOffline()) {
      return;
    }
    const exp = Math.min(reconnectAttempts, 4);
    const delay = Math.min(reconnectMaxDelayMs, reconnectBaseDelayMs * Math.pow(2, exp));
    reconnectAttempts++;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      if (!isTabVisible() || isBrowserOffline()) {
        return;
      }
      startSse({ notifyServer: false });
    }, delay);
  }

  function setLost(nextLost: boolean): void {
    sseLost = nextLost;
    onConnectionChange?.(sseLost);
  }

  function markConnected(notifyIfHasState: boolean): void {
    clearConnectTimer();
    clearReconnectTimer();
    reconnectAttempts = 0;
    healthProbeSeq++;
    sseOpened = true;
    lastSseActivityAtMs = Date.now();
    const wasLost = sseLost;
    sseLost = false;
    if ((wasLost || notifyIfHasState) && getState?.()) {
      onConnectionChange?.(false);
    }
  }

  async function verifyServerReachable(): Promise<boolean> {
    if (!isTabVisible()) {
      return true;
    }
    const seq = ++healthProbeSeq;
    const ok = await pingServerFn(connectTimeoutMs);
    if (seq !== healthProbeSeq || !isTabVisible()) {
      return true;
    }
    return ok;
  }

  async function loadInitial(): Promise<void> {
    if (hasReceivedSseState || !isTabVisible()) {
      return;
    }
    try {
      const data = await apiGet<AppState>(buildSlimStateUrl(getRoomTempLogCursor?.() ?? null));
      // Avoid clobbering newer live state if SSE already delivered the initial snapshot
      if (hasReceivedSseState || !isTabVisible()) {
        return;
      }
      onState?.(data);
    } catch (e) {
      if (!hasReceivedSseState && isTabVisible()) {
        onInitialLoadError?.(e);
      }
    }
  }

  function stop({ notifyServer = true }: { notifyServer?: boolean } = {}): void {
    if (initialLoadTimer) {
      clearTimeout(initialLoadTimer);
      initialLoadTimer = null;
    }
    clearConnectTimer();
    clearReconnectTimer();
    healthProbeSeq++;
    const prevCid = activeClientId;
    const wasOpened = sseOpened;
    activeClientId = null;
    sseStartedAtMs = 0;
    sseOpened = false;
    if (esRef) {
      esRef.onopen = null;
      esRef.onerror = null;
      try {
        esRef.close();
      } catch {
        // ignore
      }
      esRef = null;
    }
    if (notifyServer && prevCid && wasOpened && !sseLost) {
      notifySseDisconnect(prevCid);
    }
  }

  function startSse({ notifyServer = true }: { notifyServer?: boolean } = {}): void {
    if (!isTabVisible()) {
      stop({ notifyServer });
      return;
    }
    stop({ notifyServer });
    if (isBrowserOffline()) {
      setLost(true);
      return;
    }
    const cid = generateClientId();
    activeClientId = cid;
    sseStartedAtMs = Date.now();
    sseOpened = false;
    connectTimer = setTimeout(() => {
      connectTimer = null;
      if (activeClientId !== cid || sseOpened || !isTabVisible()) {
        return;
      }
      setLost(true);
    }, connectTimeoutMs);
    esRef = connectSseFn({
      clientId: cid,
      roomTempLogCursor: getRoomTempLogCursor?.() ?? null,
      onOpen() {
        if (activeClientId !== cid) return;
        markConnected(true);
      },
      onError() {
        if (activeClientId !== cid) return;
        // Close immediately so native EventSource never auto-reconnects with a stale
        // bootId/tempRev cursor or reused cid; schedule a fresh connection with backoff.
        stop({ notifyServer: false });
        if (!isTabVisible()) {
          return;
        }
        setLost(true);
        scheduleReconnect();
      },
      onPing() {
        if (activeClientId !== cid) return;
        markConnected(false);
      },
      onState(data) {
        if (activeClientId !== cid) return;
        clearConnectTimer();
        clearReconnectTimer();
        reconnectAttempts = 0;
        healthProbeSeq++;
        sseOpened = true;
        lastSseActivityAtMs = Date.now();
        hasReceivedSseState = true;
        sseLost = false;
        onState?.(data);
      },
      onStatePatch(data) {
        if (activeClientId !== cid) return;
        const wasLost = sseLost;
        clearConnectTimer();
        clearReconnectTimer();
        reconnectAttempts = 0;
        healthProbeSeq++;
        sseOpened = true;
        lastSseActivityAtMs = Date.now();
        sseLost = false;
        onStatePatch?.(data);
        if (wasLost && getState?.()) {
          onConnectionChange?.(false);
        }
      },
      onRoomTempLog(data) {
        if (activeClientId !== cid) return;
        markConnected(false);
        if (data) {
          onRoomTempLog?.(data);
        }
      }
    });
  }

  async function checkWatchdog(): Promise<void> {
    if (!isTabVisible() || isBrowserOffline()) {
      return;
    }
    if (reconnectTimer) {
      return;
    }
    const closed = !esRef || esRef.readyState === getEventSourceClosedState();
    const connectTimedOut = sseLost && !sseOpened;
    const stale = isSseActivityStale(lastSseActivityAtMs, sseStartedAtMs, Date.now(), SSE_WATCHDOG_STALE_MS);
    if (closed || connectTimedOut || stale) {
      setLost(true);
      startSse({ notifyServer: false });
      return;
    }
    if (!sseOpened) {
      return;
    }
    // Skip redundant /api/health HTTP probes when SSE delivered an event or ping recently.
    if (lastSseActivityAtMs > 0 && (Date.now() - lastSseActivityAtMs) < healthProbeQuietMs) {
      return;
    }
    const reachable = await verifyServerReachable();
    if (!reachable && isTabVisible() && !isBrowserOffline()) {
      setLost(true);
      startSse({ notifyServer: false });
    }
  }

  function pauseForBackground(): void {
    onVisibilityChange?.(false);
    stop({ notifyServer: true });
  }

  async function refreshStateAfterWake({ forceReconnect = false }: { forceReconnect?: boolean } = {}): Promise<void> {
    if (!isTabVisible()) {
      pauseForBackground();
      return;
    }
    onVisibilityChange?.(true);
    onWake?.();
    if (isBrowserOffline()) {
      stop({ notifyServer: false });
      setLost(true);
      return;
    }
    reconnectAttempts = 0;
    const stale = lastSseActivityAtMs > 0 && (Date.now() - lastSseActivityAtMs > SSE_WAKE_STALE_MS);
    const needsReconnect = forceReconnect
      || !esRef
      || esRef.readyState === getEventSourceClosedState()
      || sseLost
      || stale;
    if (needsReconnect) {
      startSse({ notifyServer: !sseLost && sseOpened });
    } else {
      const reachable = await verifyServerReachable();
      if (!reachable && isTabVisible() && !isBrowserOffline()) {
        setLost(true);
        startSse({ notifyServer: false });
      }
    }
    if ((needsReconnect || !hasReceivedSseState) && !wakeFetchInFlight) {
      // Only fall back to a one-shot REST fetch if SSE was already lost or hasn't delivered quickly.
      if (sseLost || !hasReceivedSseState) {
        wakeFetchInFlight = true;
        const versionBeforeFetch = getStateVersion?.();
        try {
          const data = await apiGet<AppState>(buildSlimStateUrl(getRoomTempLogCursor?.() ?? null));
          if (!isTabVisible() || getStateVersion?.() !== versionBeforeFetch) {
            return;
          }
          const state = getState?.();
          const nextTs = data?.timestamp ? Date.parse(data.timestamp) : Number.NaN;
          const curTs = state?.timestamp ? Date.parse(state.timestamp) : Number.NaN;
          if (Number.isFinite(nextTs) && Number.isFinite(curTs) && nextTs < curTs) {
            return;
          }
          onWake?.({ beforeRender: true });
          onState?.(data);
        } catch {
          // SSE or next retry will recover when network finishes waking
        } finally {
          wakeFetchInFlight = false;
        }
      }
    }
  }

  function start(): void {
    watchdogTimer = setInterval(() => {
      void checkWatchdog();
    }, watchdogCheckMs);

    const onVisibility = () => {
      if (isTabVisible()) {
        void refreshStateAfterWake();
      } else {
        pauseForBackground();
      }
    };
    const onPageHide = () => {
      pauseForBackground();
    };
    const onPageShow = (e: PageTransitionEvent) => {
      if (e.persisted && isTabVisible()) {
        void refreshStateAfterWake({ forceReconnect: true });
      }
    };
    const onOnline = () => {
      if (isTabVisible()) {
        void refreshStateAfterWake({ forceReconnect: true });
      }
    };
    const onOffline = () => {
      stop({ notifyServer: false });
      setLost(true);
    };

    document.addEventListener("visibilitychange", onVisibility);
    window.addEventListener("pagehide", onPageHide);
    window.addEventListener("pageshow", onPageShow);
    window.addEventListener("online", onOnline);
    window.addEventListener("offline", onOffline);

    const netConn = getNetworkConnection();
    let lastConnType = typeof netConn?.type === "string" ? netConn.type : null;
    const onNetConnectionChange = () => {
      const nextType = typeof netConn?.type === "string" ? netConn.type : null;
      if (!nextType || nextType === lastConnType) {
        return;
      }
      lastConnType = nextType;
      if (nextType === "none") {
        stop({ notifyServer: false });
        setLost(true);
        return;
      }
      if (isTabVisible()) {
        void refreshStateAfterWake({ forceReconnect: true });
      }
    };
    netConn?.addEventListener?.("change", onNetConnectionChange);

    cleanupListeners = () => {
      document.removeEventListener("visibilitychange", onVisibility);
      window.removeEventListener("pagehide", onPageHide);
      window.removeEventListener("pageshow", onPageShow);
      window.removeEventListener("online", onOnline);
      window.removeEventListener("offline", onOffline);
      netConn?.removeEventListener?.("change", onNetConnectionChange);
    };

    if (isTabVisible()) {
      onVisibilityChange?.(true);
      startSse();
      initialLoadTimer = setTimeout(loadInitial, 300);
    } else {
      onVisibilityChange?.(false);
    }
  }

  async function checkConnection(): Promise<boolean> {
    if (!isTabVisible()) {
      return !sseLost;
    }
    if (isBrowserOffline()) {
      stop({ notifyServer: false });
      setLost(true);
      return false;
    }
    reconnectAttempts = 0;
    if (sseLost || !esRef || esRef.readyState === getEventSourceClosedState()) {
      startSse({ notifyServer: false });
      return !sseLost;
    }
    const reachable = await verifyServerReachable();
    if (!reachable && isTabVisible() && !isBrowserOffline()) {
      setLost(true);
      startSse({ notifyServer: false });
      return false;
    }
    return true;
  }

  function destroy(): void {
    if (watchdogTimer) {
      clearInterval(watchdogTimer);
      watchdogTimer = null;
    }
    cleanupListeners?.();
    cleanupListeners = null;
    stop({ notifyServer: false });
  }

  return {
    start,
    stop,
    destroy,
    checkConnection,
    isLost: () => sseLost
  };
}
