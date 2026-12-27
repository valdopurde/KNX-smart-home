import { $ } from "./dom.ts";

export function normalizeUiHash(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed === "__UI_HASH__") return null;
  return trimmed;
}

export function shouldShowUiUpdate(
  clientHash: unknown,
  serverHash: unknown,
  dismissedHash: unknown = null
): boolean {
  const c = normalizeUiHash(clientHash);
  const s = normalizeUiHash(serverHash);
  if (!c || !s) return false;
  if (c === s) return false;
  return normalizeUiHash(dismissedHash) !== s;
}

export function collectReloadAssetUrls(origin: string, resourceUrls: readonly unknown[] = []): string[] {
  const urls = new Set<string>(["/"]);
  for (const raw of resourceUrls) {
    if (typeof raw !== "string" || !raw) continue;
    try {
      const parsed = new URL(raw, origin);
      if (parsed.origin !== origin) continue;
      if (!parsed.pathname.startsWith("/css/") && !parsed.pathname.startsWith("/js/")) continue;
      urls.add(parsed.pathname);
      if (parsed.search) {
        urls.add(parsed.pathname + parsed.search);
      }
    } catch {
      // ignore malformed URLs
    }
  }
  return [...urls];
}

export function initUiUpdateModal({ onBeforeReload }: { onBeforeReload?: () => void } = {}) {
  const modal = $("modal-ui-update");
  const reloadBtn = $<HTMLButtonElement>("btn-reload-ui-update");

  let clientHash = normalizeUiHash(
    document.querySelector('meta[name="ui-version"]')?.getAttribute("content")
  );
  let reloading = false;

  function hide(): void {
    modal?.classList.add("hidden");
  }

  async function hardRefresh(): Promise<void> {
    if (reloading) return;
    reloading = true;
    if (reloadBtn) {
      reloadBtn.disabled = true;
      reloadBtn.textContent = "Refreshing…";
    }

    try {
      onBeforeReload?.();
    } catch {
      // ignore
    }

    try {
      const resourceUrls: string[] = [];
      if (typeof performance !== "undefined" && typeof performance.getEntriesByType === "function") {
        for (const entry of performance.getEntriesByType("resource")) {
          if (entry?.name) resourceUrls.push(entry.name);
        }
      }
      document.querySelectorAll('link[rel="stylesheet"][href], script[src]').forEach((el) => {
        const ref = el.getAttribute("href") || el.getAttribute("src");
        if (ref) resourceUrls.push(ref);
      });
      const toReload = collectReloadAssetUrls(window.location.origin, resourceUrls);
      const revalidate = Promise.allSettled(
        toReload.map((u) => fetch(u, { cache: "reload", credentials: "same-origin" }))
      );
      await Promise.race([
        revalidate,
        new Promise((resolve) => setTimeout(resolve, 2500))
      ]);
    } catch {
      // Proceed to reload even if cache revalidation fails
    }

    window.location.reload();
  }

  reloadBtn?.addEventListener("click", hardRefresh);

  return {
    checkServerUiHash(rawServerHash: unknown): void {
      const serverHash = normalizeUiHash(rawServerHash);
      if (!serverHash) return;
      if (!clientHash) {
        clientHash = serverHash;
        return;
      }
      if (clientHash === serverHash) {
        hide();
        return;
      }
      if (shouldShowUiUpdate(clientHash, serverHash, null)) {
        modal?.classList.remove("hidden");
      }
    }
  };
}
