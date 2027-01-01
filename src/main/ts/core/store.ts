import { mergeStatePatch } from "./api.ts";

interface StoreSubscription {
  keys: readonly StoreKey[] | "*";
  fn: (state: AppState, changed: StateChangedFlags) => void;
}

export interface CreateStoreOptions {
  scheduleFlush?: (flush: () => void) => void;
}

export interface TabViewHandle {
  schedule(state: AppState): void;
  markDirty(): void;
  isDirty(): boolean;
}

export interface TabRenderGate {
  register(
    tabName: string,
    render: (state: AppState) => void,
    options?: { alwaysRefreshOnActivate?: boolean }
  ): TabViewHandle;
  activate(tabName: string, state: AppState | null): void;
}

interface RegisteredTabView {
  tabName: string;
  render: (state: AppState) => void;
  alwaysRefreshOnActivate: boolean;
  dirty: boolean;
}

export function createTabRenderGate(getActiveTab: () => string): TabRenderGate {
  const views: RegisteredTabView[] = [];

  return {
    register(tabName, render, { alwaysRefreshOnActivate = false } = {}) {
      const entry: RegisteredTabView = {
        tabName,
        render,
        alwaysRefreshOnActivate,
        dirty: false
      };
      views.push(entry);
      return {
        schedule(state) {
          if (getActiveTab() === entry.tabName) {
            entry.dirty = false;
            entry.render(state);
          } else {
            entry.dirty = true;
          }
        },
        markDirty() {
          entry.dirty = true;
        },
        isDirty: () => entry.dirty
      };
    },

    activate(tabName, state) {
      if (!state) return;
      for (const entry of views) {
        if (entry.tabName !== tabName) continue;
        if (entry.dirty || entry.alwaysRefreshOnActivate) {
          entry.dirty = false;
          entry.render(state);
        }
      }
    }
  };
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
