# KNX Apartment Control (`KNX IP BAOS 777`)

Lightweight, zero-dependency **Java 21** web control application and KNX bus reference for a **Weinzierl KNX IP BAOS 777** (`192.168.0.18`), built to run on a **Raspberry Pi 3 B** on the apartment LAN.

---

## Quick Start

```bash
# Build executable JAR and run Java tests (Java 21)
mvn clean package

# Run frontend JavaScript unit tests (Node.js 20+)
node --test src/test/js/*.mjs

# Run against live BAOS 777 at 192.168.0.18 (Raspberry Pi 3 B / Java 21+)
java -Xms16m -Xmx64m -XX:MaxMetaspaceSize=48m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError \
  -Dsun.net.httpserver.maxReqTime=15 \
  -Djava.net.preferIPv4Stack=true \
  -Djava.awt.headless=true \
  -jar target/knx-control.jar \
  --secret secret.json

# Or preview the UI locally with simulated bus traffic
java -jar target/knx-control.jar --demo --port 80
```

## Deployment

```bash
mvn clean package && rsync -avz target/knx-control.jar valdo@server.local:/opt/knx-control/knx-control.jar.new && ssh -t valdo@server.local 'sudo mv /opt/knx-control/knx-control.jar.new /opt/knx-control/knx-control.jar && sudo systemctl restart knx-control'
```

- **Java 21+ required:** Compiled with `--release 21` (`java -version` on the Raspberry Pi must be 21+).
- **`-XX:MaxMetaspaceSize=48m` & `-XX:+ExitOnOutOfMemoryError`:** Caps native metaspace alongside `-Xmx64m` and exits cleanly on OOM so `systemd` restarts the service automatically.
- **`-Dsun.net.httpserver.maxReqTime=15`:** Limits stalled HTTP request reads to 15 seconds.
- **`-Djava.net.preferIPv4Stack=true`:** Avoids dual-stack socket issues for 4-byte IPv4 KNXnet/IP UDP tunnelling addresses.
- **`-Djava.awt.headless=true`:** Ensures the JVM runs strictly headless with no GUI/WindowServer registration.
- **`--secret <path>` & `--state-file <path>`:** [deploy/knx-control.service](deploy/knx-control.service) runs with `ProtectSystem=strict` (keeping `/opt/knx-control` read-only) and persists `knx-state.json` / `knx-temp-log.json` under `/var/lib/knx-control/` (`StateDirectory=knx-control`). When `--state-file` is omitted, `knx-state.json` defaults to the same directory as `secret.json`.

Open `http://localhost` (or `http://server.local` / `http://192.168.0.72`). For full CLI options and Raspberry Pi 3 B `systemd` setup ([deploy/knx-control.service](deploy/knx-control.service)), see [APP.md](APP.md).

---

## Web Application Features

- **Home (Dashboard):**
  - **Ventilatsioon (`5/0/3` + Vallox 096 MV L)** segmented control (**Home / Away / Cooling 25min / Fireplace**) with live Vallox post-heater status indicator, countdowns, and **extendable Cooling** (**+15 min** increments up to **59 min** via `POST /api/apartment/cooling/extend`, subject to heating/frost safety checks).
  - Per-room cards for **Vannituba**, **Elutuba**, and **Magamistuba** with Away/Home toggle, live **Heating ON / Idle** valve indicator, air temperature, **Vannituba floor sensor (`5/1/6`)**, and setpoint stepper/slider (`18.0–26.0 °C`).
  - **Temperatures:** Interactive 7-day 10-minute chart (`knx-temp-log.json` + weekly timers) plotting room temperatures (higher of air/floor for Vannituba), scheduled setpoints, and Vallox cell bypass / post-heater states. Rooms currently in **Away** mode default to hidden, and post-heater logging is suppressed for **45 seconds** after exiting Cooling to filter brief mode-switch spikes.
- **Timers:**
  - Enable/disable, add, edit, and delete (with confirmation) weekly schedules across three timer types:
    - **BAOS 777 (`/rest/timers`):** Room **Temperature Setpoint** (`DP 5`, `DP 8`, `DP 11`), **All Rooms (`DP 1`, `5/0/2`)**, and **Ventilatsioon (`DP 19`, `5/0/3`)** Away/Home schedules.
    - **Vallox Cooling (app-managed, persisted in `knx-state.json`):** Scheduled Cooling runs (`1–59 min`) with automatic heating/frost safety guards.
    - **Vallox Target Temp (app-managed, persisted in `knx-state.json`):** Scheduled Home/Away supply air target temperatures (`5–18 °C`).
  - **Auto-staggered seconds:** Computes deterministic 5-second slots from the KNX group address (plus collision avoidance within the same `HH:MM`) so simultaneous BAOS timers do not collide on the 9600 bps KNX bus. Displays `HH:MM` in the table with full `HH:MM:SS` on hover.
- **Settings, Logs & Info:**
  - **Settings:** View and update Vallox per-mode settings (Home, Away, Cooling, Fireplace fan speeds and supply air target temperatures).
  - **Logs:** Live KNX bus telegrams, Vallox WebSocket exchanges, and Java application server logs polled incrementally via `GET /api/logs` every **5 seconds** only while the Logs tab is active and visible. Live UI state and temperature log deltas stream over Server-Sent Events (`/api/events`) and automatically unregister (`POST /api/events/close`) when the browser tab loses focus.
  - **Info:** Live **Vallox 096 MV L**, **Shelly Smart Plug**, **Server** (active SSE clients), **BAOS 777 REST**, and **KNXnet/IP Tunnelling** diagnostics (with BAOS / KNX / Vallox / Shelly status badges in the header).
- **Bus Safety & State Caching (`knx-state.json`, `knx-temp-log.json`):**
  - **Startup:** Restores cached bus-only states, local Cooling/Vallox timers, and 7-day room temperature history from disk. Strictly **passive** on the KNX bus — never sends automatic `GroupValueRead` frames at startup or on reconnects.
  - **Runtime:** Listens passively to KNXnet/IP Tunnelling (`UDP 3671`), polls BAOS REST via HTTP `GET` every **5 minutes** (`300s` default via `--poll-seconds` / `KNX_POLL_SECONDS`), polls Vallox via WebSocket `READ_TABLES` every **60 seconds** (`--vallox-poll-seconds` / `VALLOX_POLL_SECONDS`), and runs passive **4-hour Shelly health pings** while Fireplace is idle. Automatically persists bus-only state changes to `knx-state.json`.
  - **Protected GAs:** Never sends `GroupValueRead` to `5/0/2` (Comfort mode), BAOS-exposed GAs, `5/1/5` (Vannituba Away/Home), or `5/1/1` (Vannituba status object) — including on manual bus read requests.

---

## Fireplace Mode API (Shelly Plug S Gen3)

Designed for **Shelly Plug S Gen3** (`http://192.168.0.190/`, configurable via `--shelly-url` / `SHELLY_PLUG_URL`). Both `GET` and `POST` are supported for Shelly **Actions ("Hit URL")** against `server.local` (`192.168.0.72`):

- **Enable (59 min + 1-min plug polling):** `http://server.local/api/fireplace/on`
- **Disable (stop & restore previous Home/Away profile):** `http://server.local/api/fireplace/off`
- **Status / JSON toggle:** `GET /api/fireplace` or `POST /api/fireplace` with `{"enabled": true|false}`

Whenever Fireplace is active (whether started via API, Web UI, or externally on Vallox), the app polls `http://192.168.0.190/rpc/Switch.GetStatus?id=0` every minute: if `apower <= 100 W` — or after **2 consecutive failed/unreachable polls** — Fireplace exits and restores Vallox to its previous Home/Away profile; if `> 100 W` when `<= 3 min` remains without an `/off` call, a new 59-min session starts automatically. While Fireplace is idle, passive health pings run every **4 hours** (and on manual refresh) to keep the Shelly status badge and Info card current without altering Fireplace state.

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

## Planned: Automatic CO₂ Mode Control (SCD30)

Planned automatic ventilation mode control (**`Away ↔ Home ↔ Boost`**) driven by a Living Room **Sensirion SCD30** sensor connected to the Raspberry Pi 3 B, tuned for the **`55 m²` × `2.7 m` (`148.5 m³`)** apartment volume. Rather than modifying `20xxx` fan `%` settings, Auto CO₂ switches strictly between existing Vallox profiles using RAM registers — resulting in **zero Vallox flash/EEPROM wear**.

- **Sensor & Transport:**
  - **Placement:** Living room wall opposite the supply vents (~2–4 min natural room mixing lag).
  - **Raspberry Pi 3 B I²C:** Use software bit-banged I²C (`dtoverlay=i2c-gpio,bus=3,i2c_gpio_sda=2,i2c_gpio_scl=3,i2c_gpio_delay_us=5`) to avoid the Pi 3 B hardware I²C clock-stretching bug.
  - **Sampling & Calibration:** **20-second** measurement interval on SCD30 (reduces IR lamp self-heating and extends sensor life); verify whether Automatic Self-Calibration (ASC) gets regular ~400 ppm baseline exposure or use manual Forced Recalibration (FRC).
  - **Bridge:** Java app **polls** a lightweight local Python I²C bridge script (or Linux `scd30_i2c` IIO sysfs if enabled on Pi OS) to keep the Java app zero-dependency and portable.
- **Vallox Mode Switching (RAM-Only, Zero Flash Wear):**
  - **Away:** `A_CYC_BOOST_TIMER = 0` (`4612`), `A_CYC_STATE = 1` (`4609`).
  - **Home:** `A_CYC_BOOST_TIMER = 0` (`4612`), `A_CYC_STATE = 0` (`4609`).
  - **Boost:** `A_CYC_STATE = 0` (`4609`), `A_CYC_BOOST_TIMER = 25` min (`4612`), renewed when `≤ 5 min` remain while still needed. Using a finite timer (rather than `65535` indefinite) guarantees Vallox safely drops back to **Home** if the Pi crashes or the sensor disconnects.
  - **KNX `5/0/3` Relationship:** KNX `5/0/3` (Digital Input 1) only supports `Home` / `Away` (cannot trigger `Boost`). Auto CO₂ drives `Away ↔ Home ↔ Boost` directly via Vallox RAM registers (`4609` / `4612`) without wearing out KNX relays (verify on the live unit that DI1 is edge-triggered so `4609` holds cleanly).
- **3-State Control Algorithm (Target ppm + Trend + Hysteresis):**
  - **Smoothing & Trend:** EMA-smoothed CO₂ (`co2Smooth`) paired with a **4–6 minute** rise-only slope (`dCO2/dt`, ignoring noise `< 2 ppm/min`) to compute effective upward demand `co2Eff = co2Smooth + k_d * max(0, slope - noise)`. Catches sudden occupancy jumps (2 people arriving / 3 guests joining) early, with zero integral windup when summer windows are open.
  - **Thresholds (anchored to configurable `targetPpm`, e.g. `650–750 ppm`):**
    - **`Away → Home`:** `co2Eff ≥ targetPpm - 100` **or** rapid rise (`slope ≥ +6 ppm/min` above baseline) — evaluated every **2 min** for fast response.
    - **`Home → Boost`:** `co2Eff ≥ targetPpm + 100` **or** steep rise (`slope ≥ +12 ppm/min` above ~`600 ppm`) — evaluated every **2 min**.
    - **`Boost → Home`:** `co2Smooth ≤ targetPpm` **and** `slope ≤ 0`, after a minimum **10–15 min** Boost dwell time.
    - **`Home → Away`:** `co2Smooth ≤ targetPpm - 170` **and** `slope ≤ +1 ppm/min`, after a minimum **15–20 min** Home dwell time (naturally settles in **Away** when empty or when summer windows are open).
- **Night Mode, Priority & Failsafes:**
  - **Night Floor (`23:00–09:30`):** Hardcoded minimum profile of **`Home`** overnight (never steps down to `Away`) so the bedroom stays ventilated while the single living-room sensor sees low CO₂; may still promote to `Boost` if living-room CO₂ exceeds target.
  - **Mode Priority:** `Fireplace > Cooling > CO₂ Auto`. Pauses completely whenever **Fireplace** or **Cooling** is active, and waits a brief settle window after they end before resuming.
  - **Manual Override:** Manually selecting **Home / Away / Boost** (or a KNX `5/0/3` change) pauses Auto CO₂ for a grace period (or until re-enabled) so automation never fights user actions.
  - **Stale / Faulty Sensor Fallback:** If SCD30 readings are missing, `0`, or stale (`> 5–10 min`), stop renewing Boost, fall back to **`Home`**, and mark the sensor Offline in **Info**.
- **UI, Settings, Chart & Rollout:**
  - **Settings Tab:** Add a dedicated **Boost Mode** card (`20513` fan `%` and `20514` supply air target temp `°C` — currently `74% @ 15.0 °C` on the unit, allowing one-time tuning e.g. to `65% @ 18.0 °C`) plus a **CO₂ Auto** card (`Enabled` toggle and `Target ppm`).
  - **Dashboard & Info:** Display live `CO₂ (ppm)` and active `Boost` state on the Ventilation card; show live CO₂, slope, and controller state (`Away` / `Home` / `Boost` / `Paused`) in **Info**.
  - **Temperatures Chart:** Log `co2Ppm` in the 10-minute rolling 7-day `knx-temp-log.json` and plot **`CO₂`** as a toggleable series on the **Temperatures** chart.
  - **Shadow Mode First:** Log live CO₂ and computed target mode to the 7-day chart before enabling live Vallox mode switching to validate `targetPpm`, hysteresis bands, and room mixing lag.

---

## Workspace Scripts

- `scripts/inspect_baos.py` — Lists BAOS 777 rooms, functions, datapoint IDs, KNX group addresses, DPTs, and current values.
- `scripts/baos_rest.py` — Inspects REST API state (`status`, `timers`) and reads/writes/logs the 10 BAOS datapoints (`read-dp`, `set-dp`, `history`).
- `scripts/knx_sniff.py` — Passive KNX bus sniffer over KNXnet/IP Tunnelling (`192.168.0.18:3671`).
- `scripts/inspect_vallox.py` — Read-only Vallox 096 MV L inspector over WebSocket `READ_TABLES` (`ws://192.168.0.193:80/`).
- `scripts/vallox_ctl.py` — CLI for Vallox status, RAM timer overrides (`cooling`, `boost`, `fireplace`, `profile`), `extra-config`, `faults`, and register read/write.
- `scripts/vallox_watch.py` — Read-only live Vallox telemetry watcher (temperatures, cell/bypass mode, RPM, RH, efficiency %, timer countdowns) with optional CSV logging (`>= 20s` poll interval).
