import { mergeStatePatch } from "./api.ts";

interface StoreSubscription {
  keys: readonly StoreKey[] | "*";
  fn: (state: AppState, changed: StateChangedFlags) => void;
}

export interface CreateStoreOptions {
  scheduleFlush?: (flush: () => void) => void;
}

export function createStore(
  initialState: AppState | null = null,
  { scheduleFlush }: CreateStoreOptions = {}
): Store {
  let state: AppState | null = initialState;
  let version = 0;
  const listeners = new Set<StoreSubscription>();
  let pendingChanged: StateChangedFlags | null = null;
  let flushScheduled = false;

  function dispatch(changed: StateChangedFlags): void {
    if (!state) return;
    for (const sub of listeners) {
      if (changed.all || sub.keys === "*" || sub.keys.some((k) => changed[k])) {
        sub.fn(state, changed);
      }
    }
  }

  function flush(): void {
    flushScheduled = false;
    const changed = pendingChanged;
    pendingChanged = null;
    if (!changed || !state) return;
    dispatch(changed);
  }

  function notify(changed: StateChangedFlags): void {
    if (!state) return;
    if (!scheduleFlush) {
      dispatch(changed);
      return;
    }
    let hasChanges = false;
    for (const key of Object.keys(changed) as (keyof StateChangedFlags)[]) {
      if (changed[key]) {
        if (!pendingChanged) {
          pendingChanged = {};
        }
        pendingChanged[key] = true;
        hasChanges = true;
      }
    }
    if (hasChanges && !flushScheduled) {
      flushScheduled = true;
      scheduleFlush(flush);
    }
  }

  return {
    getState: () => state,
    getVersion: () => version,
    flush,

    subscribe(keys, fn) {
      const sub: StoreSubscription = { keys: keys === "*" ? "*" : [...keys], fn };
      listeners.add(sub);
      return () => listeners.delete(sub);
    },

    setState(nextState) {
      const prevTz = state?.server?.timeZone;
      state = nextState;
      version++;
      if (!nextState) {
        pendingChanged = null;
        return;
      }
      const tz = Boolean(nextState.server?.timeZone && nextState.server.timeZone !== prevTz);
      notify({ all: true, tz });
    },

    patchState(patch) {
      if (!state || !patch) return false;
      const prevTz = state.server?.timeZone;
      const { state: nextState, changed } = mergeStatePatch(state, patch);
      if (!nextState) return false;
      state = nextState;
      version++;
      changed.tz = Boolean(changed.server && nextState.server?.timeZone && nextState.server.timeZone !== prevTz);
      notify(changed);
      return true;
    },

    update(updater, keys = []) {
      if (!state) return false;
      const nextState = updater(state);
      if (!nextState || nextState === state) return false;
      const prevTz = state.server?.timeZone;
      state = nextState;
      version++;
      const changed: StateChangedFlags = {};
      for (const k of keys) changed[k] = true;
      if (changed.server && nextState.server?.timeZone && nextState.server.timeZone !== prevTz) {
        changed.tz = true;
      }
      notify(changed);
      return true;
    }
  };
}
