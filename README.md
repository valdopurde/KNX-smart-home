# KNX Apartment Control (`KNX IP BAOS 777`)

Lightweight, zero-dependency **Java 21** web control application and KNX bus reference for a **Weinzierl KNX IP BAOS 777** (`192.168.0.18`), built to run on a **Raspberry Pi 3 B** on the apartment LAN.

---

## Quick Start

```bash
# Install TypeScript compiler once (Node.js 20+)
npm install

# Lint (Checkstyle + PMD), compile (Java 21 + NullAway + TypeScript), run Java & FE tests, and build JAR
mvn clean package

# Run frontend TypeScript unit tests standalone (Node.js 20+)
npm test

# Run against live BAOS 777 at 192.168.0.18 (Raspberry Pi 3 B / Java 21+)
java -Xms16m -Xmx64m -XX:MaxMetaspaceSize=48m -XX:ReservedCodeCacheSize=32m \
  -XX:+UseSerialGC -XX:TrimNativeHeapInterval=60000 -XX:+ExitOnOutOfMemoryError \
  -Dsun.net.httpserver.maxReqTime=15 \
  -Djava.net.preferIPv4Stack=true \
  -Djava.awt.headless=true \
  -jar target/knx-control.jar \
  --secret secret.json

# Or preview the UI locally with simulated bus traffic
java -jar target/knx-control.jar --demo --port 80
```

- **Java 21+ & Node.js 20+ (build):** Compiled with `--release 21` (`java -version` on the Raspberry Pi must be 21+). Node.js 20+ is only needed at build/test time for TypeScript compilation (`src/main/ts/`) and frontend tests; runtime on the Pi requires only Java 21 (plus Python 3 stdlib if using the SCD30 CO₂ sensor).
- **`-XX:MaxMetaspaceSize=48m`, `-XX:ReservedCodeCacheSize=32m` & `-XX:+ExitOnOutOfMemoryError`:** Caps native metaspace and JIT code cache alongside `-Xmx64m` (with `-XX:TrimNativeHeapInterval=60000` releasing idle native pages) and exits cleanly on OOM so `systemd` restarts the service automatically.
- **`-Dsun.net.httpserver.maxReqTime=15`:** Limits stalled HTTP request reads to 15 seconds.
- **`-Djava.net.preferIPv4Stack=true`:** Avoids dual-stack socket issues for 4-byte IPv4 KNXnet/IP UDP tunnelling addresses.
- **`-Djava.awt.headless=true`:** Ensures the JVM runs strictly headless with no GUI/WindowServer registration.
- **`--secret <path>` & `--state-file <path>`:** `secret.json` holds BAOS REST credentials (`{"username": "...", "password": "..."}`). [deploy/knx-control.service](deploy/knx-control.service) runs with `ProtectSystem=strict` (keeping `/opt/knx-control` read-only) and passes `--state-file /var/lib/knx-control/knx-state.json` (`StateDirectory=knx-control`) as the directory anchor for per-domain persistence files (`knx-bus-state.json`, `knx-settings.json`, `knx-heating-stats.json`, `knx-finetune-state.json`, `knx-finetune-history.jsonl`, `cooling-timers.json`, `vallox-temp-timers.json`, and daily `knx-temp-log-YYYY-MM-DD.jsonl`). When `--state-file` is omitted, it defaults to `knx-state.json` alongside `secret.json`.

Open `http://localhost` (or `http://server.local` / `http://192.168.0.72`). For full CLI options and Raspberry Pi 3 B `systemd` setup ([deploy/knx-control.service](deploy/knx-control.service)), see [APP.md](APP.md).

## Testing Conventions (Sandbox-Safe)

All tests must run **in-memory with no real sockets or bound ports**, so `mvn test` / `mvn clean package` work inside restricted sandboxes (including AI agents):

- **HTTP clients:** inject `ee.knx.http.InMemoryHttpClient` instead of starting an `HttpServer`.
- **WebSocket / TCP clients:** inject a piped `TransportFactory` (`PipedInputStream` / `PipedOutputStream`) instead of loopback sockets.
- **Web routes & SSE:** use `WebServer.createInMemory(...)`, `WebServer.dispatch(...)`, and `ee.knx.web.InMemoryHttpExchange`.
- **Maven locks:** [`.mvn/maven.config`](.mvn/maven.config) sets `-Daether.syncContext.named.factory=noop` so builds don't write to `~/.m2/repository/.locks`.

## Deployment

```bash
mvn clean package && rsync -avz target/knx-control.jar valdo@server.local:/opt/knx-control/knx-control.jar.new && ssh -t valdo@server.local 'sudo mv /opt/knx-control/knx-control.jar.new /opt/knx-control/knx-control.jar && sudo systemctl restart knx-control'
```

---

## Web Application Features

- **Home (Dashboard):**
  - **Alert Banners:** Surfaces active **Vallox faults**, **filter change due**, **heating adjustment mode warnings** (when not set to Supply air), **Elutuba heating timer ends too early** warnings (for Heating Finetune Control mode), and active/scheduled **Vacation Mode** status.
  - **Ventilatsioon (`5/0/3` + Vallox 096 MV L + SCD30 CO₂):** Segmented control (**Home / Away / Boost 25min / Cooling 25min / Fireplace**) with live fan meter, outdoor/supply temperatures, live **CO₂ (`ppm`)**, **Auto / Auto (Paused)** CO₂ badge, post-heater status indicator, countdowns, and **extendable Boost & Cooling** (**+15 min** increments up to **59 min** via `POST /api/apartment/boost/extend` and `POST /api/apartment/cooling/extend`, with Cooling subject to heating/frost safety checks).
  - Per-room cards for **Vannituba**, **Elutuba**, and **Magamistuba** with Away/Home toggle, live **Heating ON / Idle** valve indicator, air temperature, **Vannituba floor sensor (`5/1/6`)**, and setpoint stepper/slider (`18.0–26.0 °C`).
  - **Graph:** Interactive 7-day 10-minute chart (`knx-temp-log-YYYY-MM-DD.jsonl` + weekly timers) plotting room temperatures (higher of air/floor for Vannituba), scheduled setpoints (rooms and Vallox target temp), Vallox cell bypass / post-heater states, **Vallox effective `Fan %`**, **SCD30 `CO₂ (ppm)`**, and the **Heating Finetune `Stop` cutoff** marker when Control mode is active. Rooms currently in **Away** mode (and Vallox Target Temp when no Vallox temp timers are enabled) default to hidden, and post-heater logging is suppressed for **45 seconds** after exiting Cooling to filter brief mode-switch spikes.
  - **Installable Web App (PWA):** Ships `manifest.webmanifest`, standalone/maskable PNG icons, transparent mobile status-bar styling, and `sw.js` with a 5-second navigation timeout offline fallback ("Not in home network") when outside the apartment LAN.
- **Timers:**
  - Enable/disable, add, edit, and delete (with confirmation) weekly schedules across three timer types (plus a skew warning banner when Heating Finetune is active):
    - **BAOS 777 (`/rest/timers`):** Room **Temperature Setpoint** (`DP 5`, `DP 8`, `DP 11`), **All Rooms (`DP 1`, `5/0/2`)**, and **Ventilatsioon (`DP 19`, `5/0/3`)** Away/Home schedules.
    - **Vallox Cooling (app-managed, persisted in `cooling-timers.json`):** Scheduled Cooling runs (`1–59 min`) with automatic heating/frost safety guards.
    - **Vallox Target Temp (app-managed, persisted in `vallox-temp-timers.json`, max 2):** Scheduled Home/Away supply air target temperatures (`5–18 °C`).
  - **Auto-staggered seconds:** Computes deterministic 5-second slots from the KNX group address (plus collision avoidance within the same `HH:MM`) so simultaneous BAOS timers do not collide on the 9600 bps KNX bus. Displays `HH:MM` in the table with full `HH:MM:SS` on hover.
- **Settings, Logs & Info:**
  - **Settings:**
    - **Automatic CO₂ Mode Control:** Toggle SCD30-driven `Away ↔ Home ↔ Boost` switching (`POST /api/apartment/co2-auto`, persisted in `knx-settings.json`: `< 450 ppm` → Away, `≥ 480 ppm` → Home, `> 822 ppm` → Boost 27 min, `< 5 min` & `≥ 770 ppm` → `+25 min` up to 59 min, `< 770 ppm` → Home; pauses during Fireplace/Cooling and for 30 min on manual overrides).
    - **Automatic Fireplace mode:** Toggle acceptance of external Shelly Fireplace API commands (`POST /api/apartment/fireplace-auto`, enabled by default, persisted in `knx-settings.json`).
    - **Heating Finetune:** Physics-informed Bayesian Ridge Regression (`POST /api/apartment/heating-finetune`, persisted in `knx-finetune-state.json` & `knx-finetune-history.jsonl`) that runs a daily `05:29` cycle using Open-Meteo Tallinn daytime weather (outdoor temp calibrated against Vallox, RH, and vertical south-facing solar irradiance) to predict Elutuba's floor-heating cutoff for a target 23:00 temperature (`18.00–22.00 °C` in UI, default `20.80 °C`). Supports **Observe** mode, **Control** mode (automatically setting Elutuba Home/Away at the predicted cutoff), and **Exclude today** (also triggered automatically if Auto CO₂ starts Boost).
    - **Vallox Mode Settings:** View and update per-mode settings (**Home**, **Away**, **Boost**, **Cooling**, **Fireplace** fan speeds and supply air target temperatures).
    - **Vacation Mode:** One-shot scheduled start/end window (`POST /api/apartment/vacation-mode`, persisted in `knx-settings.json`) that switches all rooms Away, enables Auto CO₂, and pauses Heating Finetune at start, then restores Vannituba & Elutuba to Home and restores prior automation settings on end or manual cancel.
  - **Logs:** Live KNX bus telegrams, Vallox WebSocket exchanges, **SCD30 CO₂ sensor readings**, and Java application server logs polled incrementally via `GET /api/logs` every **5 seconds** only while the Logs tab is active and visible. Live UI updates stream over Server-Sent Events (`/api/events`) as section-level `statePatch` diffs and `roomTempLogDelta` buckets on a **unified 60-second** broadcast/heartbeat timer (skipping redundant `ping` frames when a client was active within 45s, and pushing immediately on user actions and KNX heating flag changes). Backgrounded tabs unregister cleanly (`POST /api/events/close`), reconnect with a `{ bootId, tempRev }` cursor to fetch only missed 10-minute history buckets instead of resending 7 days of logs, and prompt to refresh when a new UI build is deployed. Static assets are cached gzip-only in memory (`~111 KiB`), version all CSS/JS and relative ES module imports with `?v=<uiHash>` (`Cache-Control: public, max-age=31536000, immutable`; `no-cache` on `/index.html`, `/manifest.webmanifest`, `/sw.js`), and JSON REST responses `>= 1 KB` are gzip-compressed.
  - **Info:** Live **Vallox 096 MV L** (general telemetry, **Fault Diagnostics**, and mode configs), **Shelly Smart Plug**, **SCD30 CO₂ Sensor**, **BAOS 777 REST**, **KNXnet/IP Tunnelling**, and **Java 21 Server** (active SSE clients, host metrics & UI build hash) cards, plus an **Estimated Monthly Heating Cost** stacked bar chart (KNX floor + Vallox post-heater) and header connection badges.
- **Bus Safety & State Caching (Per-Domain Stores):**
  - **Startup:** Restores cached bus-only states (`knx-bus-state.json`), automation settings (`knx-settings.json`), local Cooling/Vallox timers (`cooling-timers.json`, `vallox-temp-timers.json`), monthly KNX/Vallox heating stats (`knx-heating-stats.json`), Heating Finetune state/history (`knx-finetune-state.json`, `knx-finetune-history.jsonl`), and 7-day room temperature/fan/CO₂ history (`knx-temp-log-YYYY-MM-DD.jsonl`) from disk. Strictly **passive** on the KNX bus — never sends automatic `GroupValueRead` frames at startup or on reconnects.
  - **Runtime & SD Wear:** Listens passively to KNXnet/IP Tunnelling (`UDP 3671`), polls BAOS REST via HTTP `GET` every **5 minutes** (`300s` default via `--poll-seconds` / `KNX_POLL_SECONDS`), polls Vallox via WebSocket `READ_TABLES` every **60 seconds** (`--vallox-poll-seconds` / `VALLOX_POLL_SECONDS`), polls SCD30 CO₂ over I²C every **60 seconds** (`--co2-poll-seconds` / `CO2_POLL_SECONDS`), fetches Open-Meteo once daily at `05:29` when Heating Finetune is enabled, and runs passive **4-hour Shelly health pings** (plus on startup and manual refresh) while Fireplace is idle. All periodic stores (`knx-bus-state.json`, `knx-heating-stats.json`, `knx-finetune-state.json`/`knx-finetune-history.jsonl`, and append-only `knx-temp-log-YYYY-MM-DD.jsonl`) are serialized through `PeriodicDiskFlusher` on **10-minute UTC bucket rollovers** (`:00/:10/...`) only when dirty (and synchronously on shutdown), skipping `5/1/6` (`~10s` floor temp broadcasts) on `knx-bus-state.json` to minimize SD card wear.
  - **Protected GAs:** Never sends `GroupValueRead` to `5/0/2` (Comfort mode), BAOS-exposed GAs, `5/1/5` (Vannituba Away/Home), or `5/1/1` (Vannituba status object) — including on manual bus read requests.

---

## Fireplace Mode API (Shelly Plug S Gen3)

Designed for **Shelly Plug S Gen3** (`http://192.168.0.190/`, configurable via `--shelly-url` / `SHELLY_PLUG_URL`). Both `GET` and `POST` are supported for Shelly **Actions ("Hit URL")** against `server.local` (`192.168.0.72`):

- **Enable (59 min + 1-min plug polling):** `http://server.local/api/fireplace/on`
- **Disable (stop & restore previous Home/Away profile):** `http://server.local/api/fireplace/off`
- **Status / JSON toggle:** `GET /api/fireplace` or `POST /api/fireplace` with `{"enabled": true|false}`

API commands are gated by the **Automatic Fireplace mode** toggle in Settings (enabled by default; when disabled, API `ON`/`OFF` requests are ignored), and API `ON` also requires Vallox outdoor air temperature **`> 0.0 °C`**. Accepted API activation starts a **59-minute** session, while manually starting Fireplace from the Web UI uses the unit's configured `A_CYC_FIREPLACE_TIME` (defaulting to `15 min`). Whenever Fireplace is active (whether started via API, Web UI, or externally on Vallox), the app polls `http://192.168.0.190/rpc/Switch.GetStatus?id=0` every minute: if `apower <= 100 W` — or after **2 consecutive failed/unreachable polls** — Fireplace exits and restores Vallox to its previous Home/Away profile; if `> 100 W` when `<= 3 min` remains without an `/off` call, a new 59-min session starts automatically. While Fireplace is idle, passive health pings run on startup, every **4 hours**, and on manual refresh to keep the Shelly status badge and Info card current without altering Fireplace state.

---

## Network & Access

- **Gateway:** Weinzierl **KNX IP BAOS 777** at `192.168.0.18` (Individual Address `1.1.2`)
- **Web UI / REST API:** `http://192.168.0.18/rest/` (API `v34`, credentials in `secret.json`, header `Authorization: Token token=<token>`)
- **KNXnet/IP Tunnelling:** `192.168.0.18:3671` (UDP, enabled — allows reading/writing **any** KNX group address on the bus without ETS)

---

## Physical Devices

| Physical Address | Device / Role |
|---|---|
| `1.1.1` | Heating / floor controller (periodic floor temp, Vannituba setpoint mirror/valve) |
| `1.1.2` | KNX IP BAOS 777 (IP interface / Web UI / REST server) |
| `1.1.11` | **Vannituba** (Bathroom) wall controller |
| `1.1.12` | **Elutuba** (Living room) wall controller |
| `1.1.13` | **Magamistuba** (Bedroom) wall controller |

---

## KNX Group Addresses

### Apartment-wide (`5/0/x`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/0/1` | — | 1-bit | Apartment status/flag | `1.1.1` / `1.1.2` | Bus-only (not in BAOS Web UI); read `1` |
| `5/0/2` | `1`, `2` | `1.002` | **Mugavusrežiim** (Comfort mode) | `1.1.2` | Global Comfort ON/OFF in BAOS Web UI; not triggered by individual room toggles |
| `5/0/3` | `19`, `20` | `1.002` | **Ventilatsioon** (Away / Home) | `1.1.2` | Only KNX ventilation control; switches unit between Away and Home (speeds/target temp are not on KNX) |

### Vannituba / Bathroom (`5/1/x`, controller `1.1.11`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/1/5` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.11` | Bus-only; independent of `5/0/2` |
| `5/1/7` | `5` | `9.001` | Temperature setpoint (°C) | `1.1.11` | Exposed in BAOS Web UI & REST |
| `5/1/9` | `4` | `9.001` | Current room temperature (°C) | `1.1.11` | Exposed in BAOS Web UI & REST |
| `5/1/0` | — | `9.001` | Setpoint mirror / sync (°C) | `1.1.1` | Bus-only; mirrors `5/1/7` |
| `5/1/1` | — | 1-bit | Status/object on `1.1.11` | `1.1.11` | Bus-only; observed `0` in `GroupValueResponse` |
| `5/1/6` | — | `9.001` | Floor temperature sensor (°C) | `1.1.1` | Bus-only; broadcast every ~10s (`~25.3 °C`) |
| `5/1/8` | — | 1-bit | Heating demand / valve state | `1.1.1` | Bus-only; observed `0` |

### Elutuba / Living room (`5/2/x`, controller `1.1.12`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/2/3` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.12` | Bus-only; independent of `5/0/2` |
| `5/2/2` | `8` | `9.001` | Temperature setpoint (°C) | `1.1.12` | Exposed in BAOS Web UI & REST |
| `5/2/1` | `7` | `9.001` | Current room temperature (°C) | `1.1.12` | Exposed in BAOS Web UI & REST |
| `5/2/0` | — | 1-bit | Heating demand / valve state (inferred) | `1.1.12` | Bus-only; observed `0` after setpoint/mode change |

### Magamistuba / Bedroom (`5/3/x`, controller `1.1.13`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/3/3` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.13` | Bus-only; independent of `5/0/2` |
| `5/3/2` | `11` | `9.001` | Temperature setpoint (°C) | `1.1.13` | Exposed in BAOS Web UI & REST |
| `5/3/1` | `10` | `9.001` | Current room temperature (°C) | `1.1.13` | Exposed in BAOS Web UI & REST |
| `5/3/0` | — | 1-bit | Heating demand / valve state (inferred) | `1.1.13` | Bus-only; observed `0` after setpoint/mode change |

---

## Key Findings

1. **Per-room Away / Home is independent (`5/1/5`, `5/2/3`, `5/3/3`):**
   - `1` = **Home**, `0` = **Away**.
   - Toggling the wall controllers does **not** trigger `5/0/2` (`Mugavusrežiim`).
   - **Never send `GroupValueRead` to `5/0/2`:** BAOS's `GroupValueResponse` on `5/0/2` can overwrite Bathroom (`1.1.11`) back to Away if `5/0/2` is stale (`0`). Read `5/0/2` only via BAOS REST (`GET /rest/datapoints/values`).
2. **BAOS 777 Web UI & REST API vs. ETS:**
   - The BAOS 777 only exposes the **10 ETS-configured datapoints** (`1, 2, 4, 5, 7, 8, 10, 11, 19, 20`) in its Web UI and `/rest/datapoints/values`.
   - Adding new boxes/datapoints to the BAOS 777 Web UI requires **ETS** (the BAOS 777 has `1,200` total datapoint slots across `400` functions, currently `10` used).
   - **Workaround without ETS:** Because KNXnet/IP Tunnelling (`192.168.0.18:3671`) is enabled, the Java app and scripts can read and write **bus-only** addresses (`5/1/5`, `5/2/3`, `5/3/3`, etc.) directly over UDP port `3671`.
3. **BAOS Timers:**
   - BAOS timers can target any writable BAOS-exposed datapoint (`DP 1`, `DP 5`, `DP 8`, `DP 11`, `DP 19`) via `/rest/timers`.
   - Two timers firing at the exact same second (or 1 second apart) can drop one telegram on the BAOS 777 / KNX bus, so timer seconds are staggered by ≥ 5 seconds per group address.
   - Device time mode is `manual` and timezone is currently `Europe/Berlin` (adjustable via REST without ETS).
4. **BAOS Web UI `"Korter"` Label (ETS Room Metadata):**
   - The BAOS Web UI's `"Korter"` room/dashboard name comes from Room `1` programmed via ETS, exposed read-only at `GET /rest/structured/views/rooms` (all 5 boxes sit under `room: 1` in `GET /rest/structured/functions`).
   - It is stored in the ETS parameter bytes (`GET /rest/parameters`, starting with `[1, 75, 111, 114, 116, 101, 114, ...]` = ASCII `"Korter"`) and can only be renamed via ETS.

---

## Vallox 096 MV L (`192.168.0.193`) — Architecture & Dev Guide

The apartment's **Vallox 096 MV L** ventilation unit sits on the same LAN (`192.168.0.193`, upgraded to SW **`2.0.14`**).

### 1. Exposed Interfaces & KNX Relationship

- **LAN (`192.168.0.193:80`):** Serves the MyVallox web UI (`http://192.168.0.193/`) and exposes a **binary WebSocket API** at `ws://192.168.0.193:80/`. There is **no** HTTP/JSON REST API and **no** native Modbus TCP (port `502`) over Ethernet.
- **Serial (Hardware only):** Vallox's documented Modbus interface is **Modbus RTU** only, exposed via the internal RS-485 `X102` screw terminals (`19200` baud, Even parity, `1` stop bit, slave ID `1`).
- **KNX / BAOS Link (`5/0/3`):**
  - The only KNX ventilation group address (`5/0/3`, BAOS `DP 19`/`20`) drives **Digital Input 1** (`A_CYC_DIGITAL_INPUT_1_MODE` = `2`, `home_away_switch`).
  - **Digital Input 2** (`A_CYC_DIGITAL_INPUT_2_MODE` = `0`, `web_none`) is a physical dry-contact terminal on the Vallox board; BAOS 777 is an IP gateway (not a relay actuator), so BAOS cannot trigger Digital Input 2 without a KNX relay channel wired to it.
- **Programmable Input (`EXTRA` profile):** Setting Digital Input 2 to *Programmable input* maps it to the `EXTRA` registers (`A_CYC_EXTRA_*`), which temporarily override **supply/extract fan %**, **supply air target temperature**, and **duration (`HH:MM`)** when triggered (reverting automatically when `A_CYC_EXTRA_TIMER_ENABLED = 1`, or staying active while closed if disabled). On SW `2.0.14` (`>= 2.0.0`), `vallox_websocket_api` triggers `Profile.EXTRA` via `A_CYC_EXTRA_TIMER` (`4614`), though the built-in web UI only exposes profiles `0–3` (Home, Away, Boost, Fireplace).

### 2. WebSocket Handshake & Transport Notes (Java 21)

- **Use a minimal RFC 6455 handshake:** The embedded HTTP/WebSocket server on port `80` rejects some modern HTTP client defaults (e.g., Node `undici` `fetch`/`WebSocket` failed with `ECONNRESET` / non-101 when sending extra headers or `permessage-deflate`). Send a minimal `Upgrade: websocket` request with `Host`, `Upgrade`, `Connection`, `Sec-WebSocket-Key`, `Sec-WebSocket-Version: 13`, and **no** compression extensions.
- **Open → single request → close:** The unit's own UI (`bundle.js`) opens a WebSocket, sends one request, parses the binary reply, and closes the socket immediately (`closeSocket()`). Do not hold long-lived idle connections or open concurrent sockets to the unit.
- **Polling & flash-wear safety:**
  - Read polling (`READ_TABLES`) is strictly non-destructive; the Vallox UI enforces a **20-second minimum** interval (30–300 s is ideal).
  - Prefer writing runtime `g_cyclone_sw_state` registers (`4612`–`4614`) for temporary overrides rather than polling writes to `g_cyclone_settings` (`20xxx`), which represent persistent configuration.

### 3. Binary Wire Protocol

All WebSocket payloads are **binary frames** (`opcode = 0x02`) of `uint16` words:

- **Outgoing requests (little-endian `uint16` words):**
  `[wordCountMinus1, command, ...args, checksum]` where `checksum = sum(words[0..n-2]) & 0xffff`.
  - **`WS_WEB_UI_COMMAND_READ_TABLES` (`246` / `0xF6`)** — dumps all register tables in one frame. Fixed **8-byte** payload:
    - Words: `[3, 246, 0, 249]` → bytes `03 00 F6 00 00 00 F9 00`
  - **`WS_WEB_UI_COMMAND_READ_DATA` (`250` / `0xFA`)** — read specific register addresses:
    - Words: `[2 + N, 250, addr_0, ..., addr_{N-1}, checksum]`
  - **`WS_WEB_UI_COMMAND_WRITE_DATA` (`249` / `0xF9`)** — write `(address, value)` pairs:
    - Words: `[2 + 2*N, 249, addr_0, val_0, ..., addr_{N-1}, val_{N-1}, checksum]`
- **Incoming `READ_TABLES` response (big-endian `uint16` words):**
  - Payload is **`1410` bytes (`705` `uint16` words)** decoded as **big-endian** (`ByteOrder.BIG_ENDIAN`).
  - Short control replies (`<= 4` words) include `WS_WEB_UI_ACK` (`245`), `WS_WEB_UI_DATA_SEND_REPLY` (`248`), and error codes `251`–`255` (checksum / invalid command / boundary / length).

### 4. `READ_TABLES` Offset Mapping (`705`-word buffer)

Each Modbus-style register address maps into the `705`-word response via contiguous table blocks (mirrors `IoGlobal.calculateOffset()` in `bundle.js`):

| Table Block | Addr Range (`start < addr <= end`) | Word Count | `sum` | Formula (`index` in `uint16[705]`) |
|---|---|---|---|---|
| `g_cyclone_general_info` | `0 < a <= 35` | `36` | `36` | `a` |
| `g_typhoon_general_info` | `256 < a <= 282` | `27` | `63` | `(a - 256) + 36` |
| `g_cyclone_hw_state` | `4352 < a <= 4394` | `43` | `106` | `(a - 4352) + 63` |
| `g_cyclone_sw_state` | `4608 < a <= 4632` | `25` | `131` | `(a - 4608) + 106` |
| `g_cyclone_time` | `4848 < a <= 4854` | `7` | `138` | `(a - 4848) + 131` |
| `g_cyclone_output` | `4864 < a <= 4870` | `7` | `145` | `(a - 4864) + 138` |
| `g_cyclone_input` | `5120 < a <= 5126` | `7` | `152` | `(a - 5120) + 145` |
| `g_cyclone_config` | `8192 < a <= 8221` | `30` | `182` | `(a - 8192) + 152` |
| `g_cyclone_settings` | `20480 < a <= 20555` | `76` | `258` | `(a - 20480) + 182` |
| `g_typhoon_settings` | `21760 < a <= 21782` | `23` | `281` | `(a - 21760) + 258` |
| `g_self_test` | `32768 < a <= 32783` | `16` | `297` | `(a - 32768) + 281` |
| `g_faults` | `36864 < a <= 37063` | `200` | `497` | `(a - 36864) + 297` |
| `g_cyclone_weekly_schedule` | `40960 < a <= 41128` | `169` | `666` | `(a - 40960) + 497` |

*(Each block starts at the prior block's cumulative `sum`, matching `bundle.js`'s `(addr - rangeStart) + prevSumPlusOne - 1`.)*

### 5. Key Registers & Conversions

- **Temperatures:** Stored as centi-Kelvin (`uint16`). Convert via `°C = (raw / 100.0) - 273.15` (and `raw = Math.round((celsius + 273.15) * 100)`).

| Constant | Register | Type / Units | Notes |
|---|---|---|---|
| `A_CYC_APPL_SW_VERSION_1..9` | `2..10` | `uint16` byte-swapped | Swap bytes `((w & 0xff) << 8) \| (w >> 8)`, drop leading `0`s → `"2.0.14"` |
| `A_CYC_FAN_SPEED` | `4353` | `%` | Current overall fan speed % |
| `A_CYC_TEMP_EXTRACT_AIR` | `4354` | centi-Kelvin | Extract air temp |
| `A_CYC_TEMP_EXHAUST_AIR` | `4355` | centi-Kelvin | Exhaust air temp |
| `A_CYC_TEMP_OUTDOOR_AIR` | `4356` | centi-Kelvin | Outside air temp |
| `A_CYC_TEMP_SUPPLY_CELL_AIR` | `4357` | centi-Kelvin | Supply air after heat-recovery cell |
| `A_CYC_TEMP_SUPPLY_AIR` | `4358` | centi-Kelvin | Supply air temp |
| `A_CYC_EXTR_FAN_SPEED` | `4361` | `RPM` | Extract fan speed |
| `A_CYC_SUPP_FAN_SPEED` | `4362` | `RPM` | Supply fan speed |
| `A_CYC_RH_VALUE` | `4363` | `% RH` | Active humidity reading (`A_CYC_ANALOG_SENSOR_INPUT` `4372` holds internal sensor; `4373..4378` = `65535` if no external RS-485 RH sensors) |
| `A_CYC_CO2_VALUE` | `4364` | `ppm` | Active CO₂ reading (`0` if no CO₂ sensor) |
| `A_CYC_STATE` | `4609` | `0` = Home, `1` = Away | Controlled by `5/0/3` via Digital Input 1 |
| `A_CYC_BOOST_TIMER` | `4612` | `minutes` | Remaining Boost timer (`0` = inactive, `65535` = indefinite) |
| `A_CYC_FIREPLACE_TIMER` | `4613` | `minutes` | Remaining Fireplace timer (`0` = inactive) |
| `A_CYC_EXTRA_TIMER` | `4614` | `minutes` | Remaining `EXTRA` timer (`0` = inactive) |
| `A_CYC_CELL_STATE` | `4616` | `0..3` | `0` = Heat recovery, `1` = Cool recovery, `2` = Bypass, `3` = Defrosting |
| `A_CYC_IO_HEATER` | `4868` | `uint16` | Live post-heater output state (`g_cyclone_output`; `4869` = extra/pre-heater) |
| `A_CYC_FIREPLACE_EXTR_FAN` / `SUPP_FAN` | `20487` / `20488` | `%` | Fireplace profile extract / supply fan speed settings |
| `A_CYC_EXTRA_AIR_TEMP_TARGET` | `20493` | centi-Kelvin | `EXTRA` supply air target temp |
| `A_CYC_EXTRA_EXTR_FAN` / `SUPP_FAN` | `20494` / `20495` | `%` | `EXTRA` extract / supply fan speed settings |
| `A_CYC_EXTRA_TIME` | `20496` | `minutes` | Configured `EXTRA` duration (`HH * 60 + MM`) |
| `A_CYC_AWAY_SPEED_SETTING` / `TEMP` | `20501` / `20502` | `%` / centi-Kelvin | Away profile fan speed & target temp |
| `A_CYC_HOME_SPEED_SETTING` / `TEMP` | `20507` / `20508` | `%` / centi-Kelvin | Home profile fan speed & target temp |
| `A_CYC_BOOST_SPEED_SETTING` / `TEMP` | `20513` / `20514` | `%` / centi-Kelvin | Boost profile fan speed & target temp |
| `A_CYC_DIGITAL_INPUT_1_MODE` / `2` | `20518` / `20519` | enum (`0..8`) | `0` = None, `2` = Home/Away, `8` = Programmable input |
| `A_CYC_FIREPLACE_TIME` | `20545` | `minutes` | Configured Fireplace profile duration |
| `A_CYC_PARTIAL_BYPASS` | `20551` | `0` / `1` / `2` | `0` = Off, `1` = On (auto above ~`+3 °C`), `2` = Special premises |
| `A_CYC_POST_HEATER_WINTER_SETPOINT` | `20554` | centi-Kelvin | Outdoor temp limit (`-20..20 °C`) for post-heater winter activation |
| `A_CYC_EXTRA_TIMER_ENABLED` | `21772` | `0` / `1` | `1` = use `A_CYC_EXTRA_TIME` countdown |

---

## Additional Documentation

- [APP.md](APP.md) — Build/test commands, CLI flags & environment variables, and Raspberry Pi 3 B `systemd` deployment guide.
- [ARCHITECTURE.md](ARCHITECTURE.md) — Backend package map, frontend TypeScript module layout, persistence tiers, and feature hook-in guide.

---

## Workspace Scripts

- `scripts/inspect_baos.py` — Lists BAOS 777 rooms, functions, datapoint IDs, KNX group addresses, DPTs, and current values.
- `scripts/baos_rest.py` — Inspects REST API state (`status`, `timers`) and reads/writes/logs the 10 BAOS datapoints (`read-dp`, `set-dp`, `history`).
- `scripts/knx_sniff.py` — Passive KNX bus sniffer over KNXnet/IP Tunnelling (`192.168.0.18:3671`).
- `scripts/inspect_vallox.py` — Read-only Vallox 096 MV L inspector over WebSocket `READ_TABLES` (`ws://192.168.0.193:80/`).
- `scripts/vallox_ctl.py` — CLI for Vallox status, RAM timer overrides (`cooling`, `boost`, `fireplace`, `profile`), `extra-config`, `faults`, and register read/write.
- `scripts/vallox_watch.py` — Read-only live Vallox telemetry watcher (temperatures, cell/bypass mode, RPM, RH, efficiency %, timer countdowns) with optional CSV logging (`>= 20s` poll interval).
