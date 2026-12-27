const NAV_TIMEOUT_MS = 5000;

const OFFLINE_HTML = `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover">
  <meta name="theme-color" content="#111312">
  <title>Tark kodu</title>
  <style>
    :root {
      color-scheme: dark;
      --bg: #111312;
      --text: #e5e3da;
      --muted: #848b83;
      --accent: #f09a1e;
      --accent-ink: #111312;
    }
    [data-theme="light"] {
      color-scheme: light;
      --bg: #e2e4df;
      --text: #171a18;
      --muted: #555c56;
      --accent: #b86200;
      --accent-ink: #ffffff;
    }
    * { box-sizing: border-box; }
    html, body {
      margin: 0;
      height: 100%;
      background: var(--bg);
      color: var(--text);
      font-family: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", monospace;
    }
    main {
      min-height: 100%;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      padding:
        calc(32px + env(safe-area-inset-top, 0px))
        calc(32px + env(safe-area-inset-right, 0px))
        calc(32px + env(safe-area-inset-bottom, 0px))
        calc(32px + env(safe-area-inset-left, 0px));
      text-align: center;
    }
    h1 {
      margin: 20px 0 8px;
      font-size: 1.1rem;
      letter-spacing: 0.04em;
    }
    p {
      margin: 0 0 24px;
      font-size: 0.84rem;
      color: var(--muted);
    }
    button {
      border: none;
      background: var(--accent);
      color: var(--accent-ink);
      font: 700 0.82rem/1 inherit;
      letter-spacing: 0.08em;
      text-transform: uppercase;
      padding: 13px 28px;
      cursor: pointer;
    }
  </style>
</head>
<body>
  <main>
    <svg viewBox="0 0 64 64" width="56" height="56" aria-hidden="true">
      <rect x="2" y="2" width="60" height="60" fill="none" stroke="var(--accent)" stroke-width="3"/>
      <path d="M14 31L32 16l18 15v20H14V31z" fill="none" stroke="var(--muted)" stroke-width="3.5" stroke-linejoin="miter"/>
      <rect x="26" y="34" width="12" height="12" fill="var(--accent)"/>
    </svg>
    <h1>Not in home network</h1>
    <p id="host-msg">Unable to reach apartment controller</p>
    <button id="btn-retry" type="button">Retry</button>
  </main>
  <script>
    (function () {
      var theme = "dark";
      try { theme = localStorage.getItem("knx-theme") === "light" ? "light" : "dark"; } catch (e) {}
      document.documentElement.setAttribute("data-theme", theme);
      var meta = document.querySelector('meta[name="theme-color"]');
      if (meta) meta.setAttribute("content", theme === "light" ? "#e2e4df" : "#111312");
      var hostEl = document.getElementById("host-msg");
      if (hostEl && location.host) hostEl.textContent = "Unable to reach " + location.host;
      document.getElementById("btn-retry").addEventListener("click", function () { location.reload(); });
      window.addEventListener("online", function () { location.reload(); });
    })();
  </script>
</body>
</html>`;

self.addEventListener("install", () => {
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(self.clients.claim());
});

async function fetchNavigationWithTimeout(request) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), NAV_TIMEOUT_MS);
  try {
    return await fetch(request, { signal: controller.signal });
  } catch {
    return new Response(OFFLINE_HTML, {
      status: 200,
      headers: {
        "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store"
      }
    });
  } finally {
    clearTimeout(timer);
  }
}

self.addEventListener("fetch", (event) => {
  if (event.request.mode !== "navigate") {
    return;
  }
  event.respondWith(fetchNavigationWithTimeout(event.request));
});
