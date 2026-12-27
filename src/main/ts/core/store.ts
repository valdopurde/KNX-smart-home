import { mergeStatePatch } from "./api.ts";

interface StoreSubscription {
  keys: readonly StoreKey[] | "*";
  fn: (state: AppState, changed: StateChangedFlags) => void;
}

export function createStore(initialState: AppState | null = null): Store {
  let state: AppState | null = initialState;
  let version = 0;
  const listeners = new Set<StoreSubscription>();

  function notify(changed: StateChangedFlags): void {
    if (!state) return;
    for (const sub of listeners) {
      if (changed.all || sub.keys === "*" || sub.keys.some((k) => changed[k])) {
        sub.fn(state, changed);
      }
    }
  }

  return {
    getState: () => state,
    getVersion: () => version,

    subscribe(keys, fn) {
      const sub: StoreSubscription = { keys: keys === "*" ? "*" : [...keys], fn };
      listeners.add(sub);
      return () => listeners.delete(sub);
    },

    setState(nextState) {
      const prevTz = state?.server?.timeZone;
      state = nextState;
      version++;
      if (!nextState) return;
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
