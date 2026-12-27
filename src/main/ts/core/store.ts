import { mergeStatePatch } from "./api.ts";

export function createStore(initialState = null) {
  let state = initialState;
  let version = 0;
  const listeners = new Set<any>();

  function notify(changed) {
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
      const sub = { keys: keys === "*" ? "*" : [...keys], fn };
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
      const changed: any = {};
      for (const k of keys) changed[k] = true;
      if (changed.server && nextState.server?.timeZone && nextState.server.timeZone !== prevTz) {
        changed.tz = true;
      }
      notify(changed);
      return true;
    }
  };
}
