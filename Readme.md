# KNX Apartment Control (`KNX IP BAOS 777`)

Lightweight, zero-dependency **Java 21** web control application and KNX bus reference for a **Weinzierl KNX IP BAOS 777** (`192.168.0.18`), built to run on a **Raspberry Pi 3 B** on the apartment LAN.

---

## Quick Start

```bash
# Build executable JAR (Java 21)
mvn clean package

# Run against live BAOS 777 at 192.168.0.18 (Raspberry Pi 3 B / Java 21+)
java -Xms16m -Xmx64m -XX:+UseSerialGC \
  -Djava.net.preferIPv4Stack=true \
  -Djava.awt.headless=true \
  -jar target/knx-control.jar \
  --secret secret.json

# Or preview the UI locally with simulated bus traffic
java -jar target/knx-control.jar --demo --port 8080
```

- **Java 21+ required:** Compiled with `--release 21` (`java -version` on the Raspberry Pi must be 21+).
- **`-Djava.net.preferIPv4Stack=true`:** Avoids dual-stack socket issues for 4-byte IPv4 KNXnet/IP UDP tunnelling addresses.
- **`-Djava.awt.headless=true`:** Ensures the JVM runs strictly headless with no GUI/WindowServer registration.
- **`--secret <path>` (or `--secret=<path>`):** Sets the `secret.json` path explicitly regardless of working directory (recommended under `systemd`). `knx-state.json` defaults to the same directory as `secret.json`, so keep that directory writable by the service user.

Open `http://localhost:8080` (or `http://<raspberry-pi-ip>:8080`). For full CLI options and Raspberry Pi 3 B `systemd` setup ([deploy/knx-control.service](deploy/knx-control.service)), see [APP.md](APP.md).

---

## Web Application Features

- **Dashboard:**
  - **Ventilatsioon (`5/0/3`)** Home / Away control and **All Rooms / Comfort (`5/0/2`)** Home / Away control (displays `Mixed` when rooms differ).
  - Per-room cards for **Vannituba**, **Elutuba**, and **Magamistuba** with Away/Home toggle, live **Heating ON / Idle** valve indicator, air temperature, **Vannituba floor sensor (`5/1/6`)**, and setpoint stepper/slider (`18.0–26.0 °C`).
- **Timers (BAOS 777 `/rest/timers`):**
  - Enable/disable, add, edit, and delete (with confirmation) weekly (`cron`) timers on BAOS 777.
  - Supports **Temperature Setpoint** for each room (`DP 5`, `DP 8`, `DP 11`) and **All Rooms (`DP 1`, `5/0/2`)** / **Ventilatsioon (`DP 19`, `5/0/3`)** Away/Home schedules.
  - **Auto-staggered seconds:** Computes deterministic 5-second slots from the KNX group address (plus collision avoidance within the same `HH:MM`) so simultaneous timers do not collide on the 9600 bps KNX bus. Displays `HH:MM` in the table with full `HH:MM:SS` on hover.
- **KNX Bus & GAs + Gateway Info:**
  - Live view of all 18 group addresses, safe manual bus reads/writes, real-time KNX bus telegram stream over Server-Sent Events (`/api/events`), and BAOS/tunnel diagnostics.
- **Bus Safety & State Caching (`knx-state.json`):**
  - **Startup:** Restores cached bus-only states from `knx-state.json` (`--state-file` / `KNX_STATE_FILE`), then performs a **one-time** staggered `GroupValueRead` for the 3 per-room Away/Home GAs only (`5/1/5` at +2s, `5/2/3` at +5s, `5/3/3` at +8s) to refresh the cache. Never repeated on reconnects or Refresh.
  - **Runtime:** Listens passively to KNXnet/IP Tunnelling (`UDP 3671`) and polls BAOS REST via HTTP `GET` every **5 minutes** (`300s` default via `--poll-seconds` / `KNX_POLL_SECONDS`). Automatically updates `knx-state.json` when wall controllers or the UI change bus-only states.
  - **Protected GAs:** Never sends `GroupValueRead` to `5/0/2` (Comfort mode), BAOS-exposed GAs, or `5/1/1` (Bathroom status object).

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

## Workspace Scripts

- `inspect_baos.py` — Lists BAOS 777 rooms, functions, datapoint IDs, KNX group addresses, DPTs, and current values.
- `baos_rest.py` — Inspects REST API state (`status`, `timers`) and reads/writes/logs the 10 BAOS datapoints (`read-dp`, `set-dp`, `history`).
- `knx_sniff.py` — Passive KNX bus sniffer over KNXnet/IP Tunnelling (`192.168.0.18:3671`).
