export async function apiGet(url) {
  const resp = await fetch(url);
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok || data.ok === false) {
    throw new Error(data.error || `HTTP ${resp.status}`);
  }
  return data;
}

async function apiMutate(method, url, body) {
  const opts = { method };
  if (body !== undefined) {
    opts.headers = { "Content-Type": "application/json" };
    opts.body = JSON.stringify(body);
  }
  const resp = await fetch(url, opts);
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok || data.ok === false) {
    throw new Error(data.error || `HTTP ${resp.status}`);
  }
  return data;
}

export function apiPost(url, body = {}) {
  return apiMutate("POST", url, body);
}

export function apiPut(url, body = {}) {
  return apiMutate("PUT", url, body);
}

export function apiDelete(url) {
  return apiMutate("DELETE", url);
}

export function connectSse({ onOpen, onError, onState, onTelegram, onValloxEvent, onAppLog }) {
  const es = new EventSource("/api/events");
  es.onopen = () => onOpen?.();
  es.onerror = () => onError?.();
  es.addEventListener("state", (ev) => {
    try {
      onState?.(JSON.parse(ev.data));
    } catch (err) {
      console.error("Bad state event", err);
    }
  });
  es.addEventListener("telegram", (ev) => {
    try {
      onTelegram?.(JSON.parse(ev.data));
    } catch (err) {
      console.error("Bad telegram event", err);
    }
  });
  es.addEventListener("valloxEvent", (ev) => {
    try {
      onValloxEvent?.(JSON.parse(ev.data));
    } catch (err) {
      console.error("Bad valloxEvent", err);
    }
  });
  es.addEventListener("appLog", (ev) => {
    try {
      onAppLog?.(JSON.parse(ev.data));
    } catch (err) {
      console.error("Bad appLog event", err);
    }
  });
  return es;
}
