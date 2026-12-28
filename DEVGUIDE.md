# Developer & Operations Guide (`KNX Apartment Control`)

Build, test, deployment, runtime behavior, and hardware protocol reference for **KNX Apartment Control** — a zero-runtime-dependency **Java 21** + strict **TypeScript** web control application for a **Raspberry Pi 3 B** integrating Weinzierl **KNX IP BAOS 777** (`192.168.0.18`), **Vallox 096 MV L** (`192.168.0.193`), **Shelly Plug S Gen3** (`192.168.0.190`), **Sensirion SCD30** CO₂ (I²C), and **Open-Meteo**.

For backend package layout, frontend module structure, static-asset caching, and feature hook-in guidelines, see [ARCHITECTURE.md](ARCHITECTURE.md).

---

## Build & Test

Requires **JDK 21+**, **Maven**, and **Node.js 20+** (build/test only; Raspberry Pi runtime requires only Java 21, plus Python 3 stdlib if using the SCD30 CO₂ sensor).

```bash
# Install TypeScript compiler once
npm install

# Full build: Checkstyle + PMD, Java 21 + NullAway + TypeScript compile, all Java & FE tests, JAR
mvn clean package

# Fast inner-loop Java test run (skips Checkstyle, PMD & FE tests)
mvn test -Pfast -Dtest=ValloxServiceTest

# Java lint only (Checkstyle + PMD on main & test sources)
mvn validate

# Frontend TypeScript build / typecheck / watch / unit tests standalone
npm run build
npm run typecheck
npm run watch
npm test
```

Produces `target/knx-control.jar` (~675 KB, compiled with `--release 21`, zero external runtime dependencies).

### Testing Conventions (Sandbox-Safe)

All tests run **in-memory with no real sockets or bound ports**, so `mvn test` / `mvn clean package` work inside restricted sandboxes:

- **HTTP clients:** inject `ee.knx.http.InMemoryHttpClient` instead of starting an `HttpServer`.
- **WebSocket / TCP clients:** inject a piped `TransportFactory` (`PipedInputStream` / `PipedOutputStream`) instead of loopback sockets.
- **Web routes & SSE:** use `WebServer.createInMemory(...)`, `WebServer.dispatch(...)`, and `ee.knx.web.InMemoryHttpExchange`.
- **Maven locks:** [`.mvn/maven.config`](.mvn/maven.config) sets `-Daether.syncContext.named.factory=noop` to avoid writing `~/.m2/repository/.locks`.

---

## Run Locally & JVM Tuning

```bash
# Demo / simulation mode (no KNX, Vallox, Shelly, or SCD30 hardware required)
java -jar target/knx-control.jar --demo --port 8080

# Live mode against BAOS 777 at 192.168.0.18 (Raspberry Pi 3 B tuning, ~35–50 MB RAM)
java -Xms16m -Xmx64m -XX:MaxMetaspaceSize=48m -XX:ReservedCodeCacheSize=32m \
  -XX:+UseSerialGC -XX:TrimNativeHeapInterval=60000 -XX:+ExitOnOutOfMemoryError \
  -Dsun.net.httpserver.maxReqTime=15 \
  -Djava.net.preferIPv4Stack=true \
  -Djava.awt.headless=true \
  -jar target/knx-control.jar \
  --secret secret.json
```

Open `http://localhost:8080` (demo) or `http://localhost` / `http://server.local` / `http://192.168.0.72` (live).

- **Memory caps (`-Xmx64m`, `-XX:MaxMetaspaceSize=48m`, `-XX:ReservedCodeCacheSize=32m`, `-XX:+UseSerialGC`):** Bounds heap, metaspace, and JIT code cache on Pi 3 B; `-XX:TrimNativeHeapInterval=60000` releases idle native pages and `-XX:+ExitOnOutOfMemoryError` lets `systemd` restart cleanly on OOM.
- **`-Dsun.net.httpserver.maxReqTime=15`:** Caps stalled HTTP request reads at 15 seconds.
- **`-Djava.net.preferIPv4Stack=true`:** Avoids dual-stack socket issues for 4-byte IPv4 KNXnet/IP UDP tunnelling addresses.
- **`-Djava.awt.headless=true`:** Runs strictly headless with no GUI/WindowServer registration.

---

## CLI Options & Environment Variables

| Flag | Env Var | Default | Description |
|---|---|---|---|
| `--host` | `KNX_HOST` | `192.168.0.18` | BAOS 777 IP address |
| `--knx-port` | `KNX_TUNNEL_PORT` | `3671` | KNXnet/IP Tunnelling UDP port |
| `--baos-url` | `KNX_BAOS_URL` | `http://<host>` | BAOS 777 REST base URL |
| `--secret` | `KNX_SECRET_FILE` | `./secret.json` | BAOS REST credentials JSON (`{"username": "...", "password": "..."}`) |
| `--state-file` | `KNX_STATE_FILE` | `<secret-dir>/knx-state.json` | Directory anchor for per-domain persistence files (see [Persistence, Polling & Bus Safety](#persistence-polling--bus-safety)) |
| `--bind` | `HTTP_BIND` | `0.0.0.0` | HTTP server bind address |
| `--port`, `--http-port` | `HTTP_PORT` | `80` | HTTP web UI port |
| `--poll-seconds` | `KNX_POLL_SECONDS` | `300` | BAOS REST background refresh interval |
| `--vallox-host` | `VALLOX_HOST` | `192.168.0.193` | Vallox 096 MV L IP address |
| `--vallox-port` | `VALLOX_PORT` | `80` | Vallox WebSocket port |
| `--vallox-poll-seconds` | `VALLOX_POLL_SECONDS` | `60` | Vallox `READ_TABLES` poll interval (minimum `20s`) |
| `--shelly-url` | `SHELLY_PLUG_URL` | `http://192.168.0.190` | Shelly Plug S Gen3 base URL for Fireplace supervision |
| `--co2-i2c-bus` | `CO2_I2C_BUS` | `1` | Sensirion SCD30 Linux I²C bus number (`/dev/i2c-<num>`) |
| `--co2-poll-seconds` | `CO2_POLL_SECONDS` | `60` | SCD30 CO₂ poll interval in seconds (minimum `20s`) |
| `--demo` | `KNX_DEMO` | `false` | Simulated KNX bus, BAOS, Vallox, Shelly Plug, SCD30 CO₂ & Open-Meteo |

---

## Deploy on Raspberry Pi 3 B

### Initial Setup

1. Install Java 21 (Raspberry Pi OS Bookworm / Debian 12+):
   ```bash
   sudo apt update && sudo apt install -y openjdk-21-jre-headless
   ```
2. Copy the JAR and `secret.json`:
   ```bash
   ssh valdo@<pi-ip> "sudo mkdir -p /opt/knx-control && sudo chown valdo:valdo /opt/knx-control"
   scp target/knx-control.jar secret.json valdo@<pi-ip>:/opt/knx-control/
   ssh valdo@<pi-ip> "chmod 600 /opt/knx-control/secret.json"
   ```
3. Install and enable [deploy/knx-control.service](deploy/knx-control.service) (`TZ=Europe/Tallinn`, `MALLOC_ARENA_MAX=2`, `MemoryMax=192M`, `ProtectSystem=strict` keeping `/opt/knx-control` read-only, `StateDirectory=knx-control` → `/var/lib/knx-control/`):
   ```bash
   scp deploy/knx-control.service valdo@<pi-ip>:/tmp/
   ssh valdo@<pi-ip> "sudo mv /tmp/knx-control.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now knx-control"
   ```
   - For the SCD30 CO₂ sensor, ensure `python3` is installed, user `valdo` is in the `i2c` group, and `/dev/i2c-1` is enabled (`dtparam=i2c_arm=on,i2c_arm_baudrate=10000` in `/boot/firmware/config.txt`).
4. Verify:
   ```bash
   sudo systemctl status knx-control
   journalctl -u knx-control -f
   ```

### Quick Redeploy

```bash
mvn clean package && rsync -avz target/knx-control.jar valdo@server.local:/opt/knx-control/knx-control.jar.new && ssh -t valdo@server.local 'sudo mv /opt/knx-control/knx-control.jar.new /opt/knx-control/knx-control.jar && sudo systemctl restart knx-control'
```

---

## Web Application Features

### Home (Dashboard)

- **Alert Banners:** Surfaces active Vallox faults, filter change due, heating adjustment mode warnings (when not *Supply air*), Elutuba heating timer ends too early (in Heating Finetune Control mode), and active/scheduled Vacation Mode status.
- **Ventilatsioon (`5/0/3` + Vallox 096 MV L + SCD30 CO₂):**
  - Mode selector (**Home / Away / Boost 25min / Cooling 25min / Fireplace**) with live fan meter, outdoor/supply temps, CO₂ (`ppm`), **Auto / Auto (Paused)** badge, post-heater indicator, and countdowns.
  - Extendable Boost & Cooling (`+15 min` increments up to `59 min` via `POST /api/apartment/boost/extend` and `/cooling/extend`, with Cooling subject to heating/frost safety checks).
- **Room Cards (Vannituba, Elutuba, Magamistuba):** Away/Home toggle, live **Heating ON / Idle** valve indicator, air temperature, Vannituba floor sensor (`5/1/6`), and setpoint stepper/slider (`18.0–26.0 °C`).
- **7-Day Graph:** Interactive 10-minute SVG chart plotting room temperatures (higher of air/floor for Vannituba), scheduled setpoints (rooms + Vallox target temp), Vallox bypass/post-heater states (with 45s post-cooling spike suppression), effective `Fan %`, SCD30 `CO₂ (ppm)`, and Heating Finetune `Stop` cutoff when Control mode is active. Away rooms (and disabled Vallox target-temp schedules) default to hidden.
- **Installable PWA:** `manifest.webmanifest`, standalone/maskable PNG icons, and `sw.js` with a 5-second navigation timeout offline fallback (*"Not in home network"*).

### Timers

- Weekly schedule CRUD across two timer types (plus a skew warning banner when Heating Finetune is active):
  - **BAOS 777 (`/rest/timers`):** Room setpoints (`DP 5`, `DP 8`, `DP 11`), All Rooms (`DP 1`, `5/0/2`), and Ventilatsioon (`DP 19`, `5/0/3`).
  - **Vallox Target Temp (local, max 2):** Scheduled Home/Away supply air target temperatures (`5–18 °C`, persisted in `vallox-temp-timers.json`).
- **Auto-staggered seconds:** Assigns deterministic 5-second slots per group address (plus collision avoidance within the same `HH:MM`) to prevent dropped telegrams on the 9600 bps KNX bus. Table displays `HH:MM`, full `HH:MM:SS` on hover.

### Settings

- **Automatic CO₂ Mode Control (`POST /api/apartment/co2-auto`):**
  - `< 450 ppm` → Away; `≥ 480 ppm` → Home; `> 822 ppm` → Boost (`27 min`); `< 5 min` remaining & `≥ 770 ppm` → `+25 min` (max `59 min`); `< 770 ppm` → Home.
  - Pauses during Fireplace/Cooling and for `30 min` after manual overrides.
- **Automatic Fireplace Mode (`POST /api/apartment/fireplace-auto`):** Enabled by default; gates external Shelly Fireplace API requests.
- **Heating Finetune (`POST /api/apartment/heating-finetune`):**
  - Daily `05:29` cycle running pure-Java Bayesian Ridge Regression on Open-Meteo Tallinn daytime weather (outdoor temp calibrated against Vallox, RH, vertical south-facing solar irradiance) to predict Elutuba's floor-heating cutoff for a target 23:00 temperature (`18.00–22.00 °C`, default `20.80 °C`).
  - Supports **Observe**, **Control** (sets Elutuba Home/Away at predicted cutoff), and **Exclude today** (auto-set if Auto CO₂ triggers Boost).
- **Vallox Mode Settings:** View/update fan speeds and supply air target temperatures for Home, Away, Boost, Cooling, and Fireplace.
- **Vacation Mode (`POST /api/apartment/vacation-mode`):** One-shot scheduled start/end window; switches all rooms Away, enables Auto CO₂, and pauses Heating Finetune at start, then restores Vannituba & Elutuba to Home and restores prior automation settings on end or manual cancel.

### Logs, Live Updates & Info

- **Logs:** KNX bus telegrams, Vallox WebSocket exchanges, SCD30 CO₂ readings, and Java server logs polled incrementally via `GET /api/logs` every `5s` only while the Logs tab is active and visible.
- **SSE Transport (`/api/events`):** Streams section-level `statePatch` diffs and `roomTempLogDelta` buckets on a unified `60s` broadcast/heartbeat timer (skipping `ping` if active within `45s`; immediate on user actions and KNX heating flag changes). Backgrounded tabs unregister via `POST /api/events/close`, reconnect with `{ bootId, tempRev }` to fetch only missed 10-minute buckets, and prompt to reload on new UI builds. (See [ARCHITECTURE.md](ARCHITECTURE.md#frontend-map-srcmainresourcesstatic--srcmaints) for static-asset caching.)
- **Info:** Live cards for Vallox (telemetry, Fault Diagnostics, mode configs), Shelly Smart Plug, SCD30 CO₂, BAOS 777 REST, KNXnet/IP Tunnelling, and Java 21 Server (SSE clients, host metrics, UI build hash), plus an **Estimated Monthly Heating Cost** stacked bar chart (KNX floor + Vallox post-heater).

---

## Persistence, Polling & Bus Safety

### Per-Domain Persistence (`--state-file` directory anchor)

- **Tier 1 — Periodic (`PeriodicDiskFlusher`):** Written atomically only on **10-minute UTC rollovers** (`:00/:10/...`) when dirty, and synchronously on shutdown, to minimize Raspberry Pi SD-card wear:
  - `knx-bus-state.json` — bus-only KNX states (skips `5/1/6` ~10s floor-temp broadcasts).
  - `knx-heating-stats.json` — monthly KNX heating minutes and Vallox post-heater watt-minutes.
  - `knx-finetune-state.json` & `knx-finetune-history.jsonl` — Heating Finetune model state and append-only daily training records.
  - `knx-temp-log-YYYY-MM-DD.jsonl` — daily append-only 7-day 10-minute room temp, Vallox bypass/post-heater/fan, and CO₂ history.
- **Tier 2 — Explicit user edits (atomic write on change):**
  - `knx-settings.json` — Auto CO₂, Automatic Fireplace, Vacation Mode, and Heating Finetune toggles/config.
  - `vallox-temp-timers.json` — app-managed Vallox supply-air target temperature timers.

### Polling Schedule

| Integration | Transport | Interval |
|---|---|---|
| KNX bus | KNXnet/IP Tunnelling (`UDP 3671`) | Passive real-time listener |
| BAOS 777 REST | HTTP `GET` | `300s` (`--poll-seconds`) |
| Vallox 096 MV L | Binary WebSocket `READ_TABLES` | `60s` (`--vallox-poll-seconds`, min `20s`) |
| Sensirion SCD30 | Linux I²C via bundled `scripts/scd30_read.py` | `60s` (`--co2-poll-seconds`, min `20s`) |
| Open-Meteo | HTTPS (`api.open-meteo.com`, Tallinn) | Daily at `05:29` when Heating Finetune is enabled |
| Shelly Plug S Gen3 | HTTP RPC (`Switch.GetStatus?id=0`) | `1 min` while Fireplace active; startup + `4h` health ping while idle |

### Bus Safety Rules

- **Strictly passive on startup/reconnect:** Restores cached state from disk and never issues automatic `GroupValueRead` frames.
- **Protected GAs:** Never sends `GroupValueRead` to `5/0/2` (Comfort mode), BAOS-exposed GAs, `5/1/5` (Vannituba Away/Home), or `5/1/1` (Vannituba status object) — including on manual read requests.

---

## Fireplace Mode API (Shelly Plug S Gen3)

Supports both `GET` and `POST` for Shelly **Actions ("Hit URL")** against `server.local` (`192.168.0.72`), targeting Shelly Plug S Gen3 (`http://192.168.0.190/`, configurable via `--shelly-url`):

- **Enable (`59 min` + 1-min plug polling):** `http://server.local/api/fireplace/on`
- **Disable (stop & restore previous Home/Away):** `http://server.local/api/fireplace/off`
- **Status / JSON toggle:** `GET /api/fireplace` or `POST /api/fireplace` with `{"enabled": true|false}`

**Gating & Power Supervision:**
- API `ON`/`OFF` requests require **Automatic Fireplace mode** enabled in Settings; API `ON` also requires Vallox outdoor air temperature **`> 0.0 °C`**.
- API activation runs for `59 min`; manual Web UI activation uses `A_CYC_FIREPLACE_TIME` (default `15 min`).
- Whenever Fireplace is active (API, Web UI, or external), the app polls `http://192.168.0.190/rpc/Switch.GetStatus?id=0` every minute:
  - `apower <= 100 W`, or **2 consecutive unreachable/failed polls** → exits Fireplace and restores Vallox's prior Home/Away profile.
  - `apower > 100 W` with `<= 3 min` remaining → automatically starts a fresh `59 min` session.
- While idle, passive health pings run on startup, every `4h`, and on manual refresh without changing Fireplace state.

---

## KNX Bus & BAOS 777 Reference

- **Gateway:** Weinzierl **KNX IP BAOS 777** at `192.168.0.18` (Individual Address `1.1.2`).
- **REST API:** `http://192.168.0.18/rest/` (API `v34`, header `Authorization: Token token=<token>`, credentials in `secret.json`).
- **KNXnet/IP Tunnelling:** `192.168.0.18:3671` (UDP, enabled — reads/writes bus-only GAs without ETS).

### Physical Devices

| Physical Address | Device / Role |
|---|---|
| `1.1.1` | Heating / floor controller (periodic floor temp, Vannituba setpoint mirror/valve) |
| `1.1.2` | KNX IP BAOS 777 (IP interface / Web UI / REST server) |
| `1.1.11` | **Vannituba** (Bathroom) wall controller |
| `1.1.12` | **Elutuba** (Living room) wall controller |
| `1.1.13` | **Magamistuba** (Bedroom) wall controller |

### KNX Group Addresses

#### Apartment-wide (`5/0/x`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/0/1` | — | 1-bit | Apartment status/flag | `1.1.1` / `1.1.2` | Bus-only (not in BAOS Web UI); read `1` |
| `5/0/2` | `1`, `2` | `1.002` | **Mugavusrežiim** (Comfort mode) | `1.1.2` | Global Comfort ON/OFF in BAOS Web UI; not triggered by individual room toggles |
| `5/0/3` | `19`, `20` | `1.002` | **Ventilatsioon** (Away / Home) | `1.1.2` | Only KNX ventilation control; switches unit between Away and Home (speeds/target temp are not on KNX) |

#### Vannituba / Bathroom (`5/1/x`, controller `1.1.11`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/1/5` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.11` | Bus-only; independent of `5/0/2` |
| `5/1/7` | `5` | `9.001` | Temperature setpoint (°C) | `1.1.11` | Exposed in BAOS Web UI & REST |
| `5/1/9` | `4` | `9.001` | Current room temperature (°C) | `1.1.11` | Exposed in BAOS Web UI & REST |
| `5/1/0` | — | `9.001` | Setpoint mirror / sync (°C) | `1.1.1` | Bus-only; mirrors `5/1/7` |
| `5/1/1` | — | 1-bit | Status/object on `1.1.11` | `1.1.11` | Bus-only; observed `0` in `GroupValueResponse` |
| `5/1/6` | — | `9.001` | Floor temperature sensor (°C) | `1.1.1` | Bus-only; broadcast every ~10s (`~25.3 °C`) |
| `5/1/8` | — | 1-bit | Heating demand / valve state | `1.1.1` | Bus-only; observed `0` |

#### Elutuba / Living room (`5/2/x`, controller `1.1.12`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/2/3` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.12` | Bus-only; independent of `5/0/2` |
| `5/2/2` | `8` | `9.001` | Temperature setpoint (°C) | `1.1.12` | Exposed in BAOS Web UI & REST |
| `5/2/1` | `7` | `9.001` | Current room temperature (°C) | `1.1.12` | Exposed in BAOS Web UI & REST |
| `5/2/0` | — | 1-bit | Heating demand / valve state (inferred) | `1.1.12` | Bus-only; observed `0` after setpoint/mode change |

#### Magamistuba / Bedroom (`5/3/x`, controller `1.1.13`)

| Group Address | BAOS DP | DPT | Meaning | Observed Source | Notes |
|---|---|---|---|---|---|
| `5/3/3` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.13` | Bus-only; independent of `5/0/2` |
| `5/3/2` | `11` | `9.001` | Temperature setpoint (°C) | `1.1.13` | Exposed in BAOS Web UI & REST |
| `5/3/1` | `10` | `9.001` | Current room temperature (°C) | `1.1.13` | Exposed in BAOS Web UI & REST |
| `5/3/0` | — | 1-bit | Heating demand / valve state (inferred) | `1.1.13` | Bus-only; observed `0` after setpoint/mode change |

### Key Findings

1. **Per-room Away / Home is independent (`5/1/5`, `5/2/3`, `5/3/3`):** `1` = Home, `0` = Away; wall toggles do not trigger `5/0/2`. Never send `GroupValueRead` to `5/0/2` — a stale `0` response from BAOS can overwrite Bathroom (`1.1.11`) back to Away. Read `5/0/2` only via BAOS REST.
2. **BAOS 777 ETS Limit vs. Tunnelling:** BAOS only exposes its 10 ETS-configured datapoints (`1, 2, 4, 5, 7, 8, 10, 11, 19, 20`) out of `1,200` slots; adding new datapoints requires ETS. Bus-only addresses are accessed directly over KNXnet/IP UDP port `3671`.
3. **BAOS Timers:** Target writable BAOS datapoints (`DP 1, 5, 8, 11, 19`) via `/rest/timers`. Simultaneous triggers (0–1s apart) can drop a telegram, hence the `≥ 5s` stagger per GA. Device clock is `manual` (`Europe/Berlin`, adjustable via REST).
4. **BAOS `"Korter"` Label:** Comes from ETS Room `1` parameter bytes (`GET /rest/parameters` → `[1, 75, 111, 114, 116, 101, 114, ...]`), exposed read-only at `/rest/structured/views/rooms` and only renamable via ETS.

---

## Vallox 096 MV L (`192.168.0.193`) — Protocol Reference

Firmware SW **`2.0.14`**.

### 1. Interfaces & KNX Relationship

- **LAN (`192.168.0.193:80`):** Serves MyVallox Web UI and a **binary WebSocket API** at `ws://192.168.0.193:80/`. No HTTP/JSON REST API and no native Modbus TCP (`502`).
- **Serial (Hardware):** Modbus RTU only via internal RS-485 `X102` terminals (`19200` baud, Even parity, `1` stop bit, slave ID `1`).
- **KNX Link (`5/0/3`):** Drives **Digital Input 1** (`A_CYC_DIGITAL_INPUT_1_MODE = 2`, `home_away_switch`). **Digital Input 2** (`A_CYC_DIGITAL_INPUT_2_MODE = 0`, `web_none`) is a dry-contact terminal unreachable from BAOS without a KNX relay channel.
- **`EXTRA` Profile (Cooling):** On SW `2.0.14` (`>= 2.0.0`), `Profile.EXTRA` can be triggered directly via `A_CYC_EXTRA_TIMER` (`4614`) even though the built-in web UI only exposes profiles `0–3` (Home, Away, Boost, Fireplace). Its registers (`A_CYC_EXTRA_*`) override supply/extract fan `%`, supply target temp, and duration (`HH:MM`), reverting automatically when `A_CYC_EXTRA_TIMER_ENABLED = 1`.

### 2. WebSocket Transport & Flash-Wear Rules

- **Minimal RFC 6455 handshake:** Send only `Host`, `Upgrade: websocket`, `Connection: Upgrade`, `Sec-WebSocket-Key`, `Sec-WebSocket-Version: 13`, and **no** `permessage-deflate` or extra headers (some modern HTTP clients trigger `ECONNRESET` / non-101).
- **Single-request lifecycle:** Open socket → send one request → read binary reply → close immediately. Never hold idle or concurrent sockets.
- **Flash-wear safety:** `READ_TABLES` is non-destructive (Vallox UI enforces a `20s` minimum; `30–300s` recommended). Write runtime `g_cyclone_sw_state` registers (`4612`–`4614`) for temporary overrides instead of polling writes to persistent `g_cyclone_settings` (`20xxx`).

### 3. Binary Wire Protocol

All payloads are binary frames (`opcode = 0x02`) of `uint16` words:

- **Outgoing (little-endian `uint16`):** `[wordCountMinus1, command, ...args, checksum]` where `checksum = sum(words[0..n-2]) & 0xffff`.
  - `WS_WEB_UI_COMMAND_READ_TABLES` (`246` / `0xF6`): fixed 8 bytes `[3, 246, 0, 249]` → `03 00 F6 00 00 00 F9 00`.
  - `WS_WEB_UI_COMMAND_READ_DATA` (`250` / `0xFA`): `[2 + N, 250, addr_0, ..., addr_{N-1}, checksum]`.
  - `WS_WEB_UI_COMMAND_WRITE_DATA` (`249` / `0xF9`): `[2 + 2*N, 249, addr_0, val_0, ..., addr_{N-1}, val_{N-1}, checksum]`.
- **Incoming `READ_TABLES` (big-endian `uint16`):** `1410` bytes (`705` words). Short control replies (`<= 4` words) cover `WS_WEB_UI_ACK` (`245`), `WS_WEB_UI_DATA_SEND_REPLY` (`248`), and error codes `251`–`255` (checksum / invalid command / boundary / length).

### 4. `READ_TABLES` Offset Mapping (`705`-word buffer)

Mirrors `IoGlobal.calculateOffset()` in `bundle.js` (each block starts at the prior block's cumulative `sum`):

| Table Block | Addr Range (`start < addr <= end`) | Word Count | `sum` | Index in `uint16[705]` |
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

### 5. Key Registers & Conversions

Temperatures are centi-Kelvin (`uint16`): `°C = (raw / 100.0) - 273.15` and `raw = Math.round((celsius + 273.15) * 100)`.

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
| `A_CYC_RH_VALUE` | `4363` | `% RH` | Active humidity (`4372` = internal sensor; `4373..4378` = `65535` if no external RS-485 RH sensors) |
| `A_CYC_CO2_VALUE` | `4364` | `ppm` | Active CO₂ (`0` if no unit CO₂ sensor) |
| `A_CYC_STATE` | `4609` | `0` = Home, `1` = Away | Controlled by `5/0/3` via Digital Input 1 |
| `A_CYC_BOOST_TIMER` | `4612` | `minutes` | Remaining Boost timer (`0` = inactive, `65535` = indefinite) |
| `A_CYC_FIREPLACE_TIMER` | `4613` | `minutes` | Remaining Fireplace timer (`0` = inactive) |
| `A_CYC_EXTRA_TIMER` | `4614` | `minutes` | Remaining `EXTRA` timer (`0` = inactive) |
| `A_CYC_CELL_STATE` | `4616` | `0..3` | `0` = Heat recovery, `1` = Cool recovery, `2` = Bypass, `3` = Defrosting |
| `A_CYC_IO_HEATER` | `4868` | `uint16` | Live post-heater output state (`4869` = extra/pre-heater) |
| `A_CYC_FIREPLACE_EXTR_FAN` / `SUPP_FAN` | `20487` / `20488` | `%` | Fireplace extract / supply fan speed settings |
| `A_CYC_EXTRA_AIR_TEMP_TARGET` | `20493` | centi-Kelvin | `EXTRA` supply air target temp |
| `A_CYC_EXTRA_EXTR_FAN` / `SUPP_FAN` | `20494` / `20495` | `%` | `EXTRA` extract / supply fan speed settings |
| `A_CYC_EXTRA_TIME` | `20496` | `minutes` | Configured `EXTRA` duration (`HH * 60 + MM`) |
| `A_CYC_AWAY_SPEED_SETTING` / `TEMP` | `20501` / `20502` | `%` / centi-Kelvin | Away fan speed & target temp |
| `A_CYC_HOME_SPEED_SETTING` / `TEMP` | `20507` / `20508` | `%` / centi-Kelvin | Home fan speed & target temp |
| `A_CYC_BOOST_SPEED_SETTING` / `TEMP` | `20513` / `20514` | `%` / centi-Kelvin | Boost fan speed & target temp |
| `A_CYC_DIGITAL_INPUT_1_MODE` / `2` | `20518` / `20519` | enum (`0..8`) | `0` = None, `2` = Home/Away, `8` = Programmable input |
| `A_CYC_FIREPLACE_TIME` | `20545` | `minutes` | Configured Fireplace duration |
| `A_CYC_PARTIAL_BYPASS` | `20551` | `0` / `1` / `2` | `0` = Off, `1` = On (auto above ~`+3 °C`), `2` = Special premises |
| `A_CYC_POST_HEATER_WINTER_SETPOINT` | `20554` | centi-Kelvin | Outdoor temp limit (`-20..20 °C`) for post-heater winter activation |
| `A_CYC_EXTRA_TIMER_ENABLED` | `21772` | `0` / `1` | `1` = use `A_CYC_EXTRA_TIME` countdown |

---

## Workspace Scripts

- `scripts/inspect_baos.py` — Lists BAOS 777 rooms, functions, datapoint IDs, KNX group addresses, DPTs, and current values.
- `scripts/baos_rest.py` — Inspects REST API state (`status`, `timers`) and reads/writes/logs the 10 BAOS datapoints (`read-dp`, `set-dp`, `history`).
- `scripts/knx_sniff.py` — Passive KNX bus sniffer over KNXnet/IP Tunnelling (`192.168.0.18:3671`).
- `scripts/inspect_vallox.py` — Read-only Vallox 096 MV L inspector over WebSocket `READ_TABLES` (`ws://192.168.0.193:80/`).
- `scripts/vallox_ctl.py` — CLI for Vallox status, RAM timer overrides (`cooling`, `boost`, `fireplace`, `profile`), `extra-config`, `faults`, and register read/write.
- `scripts/vallox_watch.py` — Read-only live Vallox telemetry watcher (temps, cell/bypass mode, RPM, RH, efficiency %, timer countdowns) with optional CSV logging (`>= 20s` poll interval).
