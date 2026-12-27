import { apiGet, buildSlimStateUrl, connectSse, isSseActivityStale, notifySseDisconnect } from "./api.ts";

const SSE_WAKE_STALE_MS = 135_000;
const SSE_WATCHDOG_CHECK_MS = 30_000;
const SSE_WATCHDOG_STALE_MS = 150_000;

function isTabVisible(): boolean {
  return document.visibilityState !== "hidden";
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
  onRoomTempLog?: (data: RoomTempLogDelta) => void;
  onInitialLoadError?: (err: unknown) => void;
  onWake?: (opts?: { beforeRender?: boolean }) => void;
  onVisibilityChange?: (visible: boolean) => void;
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
  onVisibilityChange
}: SseLifecycleOptions) {
  let sseLost = false;
  let hasReceivedSseState = false;
  let lastSseActivityAtMs = 0;
  let sseStartedAtMs = 0;
  let esRef: EventSource | null = null;
  let activeClientId: string | null = null;
  let initialLoadTimer: ReturnType<typeof setTimeout> | null = null;
  let wakeFetchInFlight = false;

  function setLost(nextLost: boolean): void {
    sseLost = nextLost;
    onConnectionChange?.(sseLost);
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
    const prevCid = activeClientId;
    activeClientId = null;
    sseStartedAtMs = 0;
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
    if (notifyServer && prevCid) {
      notifySseDisconnect(prevCid);
    }
  }

  function startSse(): void {
    if (!isTabVisible()) {
      stop();
      return;
    }
    stop({ notifyServer: true });
    const cid = generateClientId();
    activeClientId = cid;
    sseStartedAtMs = Date.now();
    esRef = connectSse({
      clientId: cid,
      roomTempLogCursor: getRoomTempLogCursor?.() ?? null,
      onOpen() {
        if (activeClientId !== cid) return;
        lastSseActivityAtMs = Date.now();
        sseLost = false;
        if (getState?.()) {
          onConnectionChange?.(false);
        }
      },
      onError() {
        if (activeClientId !== cid) return;
        if (!isTabVisible()) {
          stop();
          return;
        }
        setLost(true);
      },
      onPing() {
        if (activeClientId !== cid) return;
        lastSseActivityAtMs = Date.now();
        if (sseLost) {
          sseLost = false;
          if (getState?.()) onConnectionChange?.(false);
        }
      },
      onState(data) {
        if (activeClientId !== cid) return;
        lastSseActivityAtMs = Date.now();
        hasReceivedSseState = true;
        sseLost = false;
        onState?.(data);
      },
      onStatePatch(data) {
        if (activeClientId !== cid) return;
        lastSseActivityAtMs = Date.now();
        sseLost = false;
        onStatePatch?.(data);
      },
      onRoomTempLog(data) {
        if (activeClientId !== cid) return;
        lastSseActivityAtMs = Date.now();
        if (data) {
          onRoomTempLog?.(data);
        }
      }
    });
  }

  function checkWatchdog(): void {
    if (!isTabVisible()) {
      return;
    }
    const closed = !esRef || esRef.readyState === EventSource.CLOSED;
    const stale = isSseActivityStale(lastSseActivityAtMs, sseStartedAtMs, Date.now(), SSE_WATCHDOG_STALE_MS);
    if (!closed && !stale) {
      return;
    }
    setLost(true);
    startSse();
  }

  function pauseForBackground(): void {
    onVisibilityChange?.(false);
    stop({ notifyServer: true });
  }

  async function refreshStateAfterWake(): Promise<void> {
    if (!isTabVisible()) {
      pauseForBackground();
      return;
    }
    onVisibilityChange?.(true);
    onWake?.();
    const stale = lastSseActivityAtMs > 0 && (Date.now() - lastSseActivityAtMs > SSE_WAKE_STALE_MS);
    const needsReconnect = !esRef || esRef.readyState === EventSource.CLOSED || sseLost || stale;
    if (needsReconnect) {
      startSse();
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
    setInterval(checkWatchdog, SSE_WATCHDOG_CHECK_MS);

    document.addEventListener("visibilitychange", () => {
      if (isTabVisible()) {
        refreshStateAfterWake();
      } else {
        pauseForBackground();
      }
    });

    window.addEventListener("pagehide", () => {
      pauseForBackground();
    });

    window.addEventListener("pageshow", (e) => {
      if (e.persisted && isTabVisible()) {
        refreshStateAfterWake();
      }
    });

    window.addEventListener("online", () => {
      if (isTabVisible()) {
        refreshStateAfterWake();
      }
    });

    if (isTabVisible()) {
      onVisibilityChange?.(true);
      startSse();
      initialLoadTimer = setTimeout(loadInitial, 300);
    } else {
      onVisibilityChange?.(false);
    }
  }

  return {
    start,
    stop,
    isLost: () => sseLost
  };
}
