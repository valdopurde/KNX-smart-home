## Quick Start

# Run against your live BAOS 777 at 192.168.0.18 (reads ./secret.json)
java -Xms16m -Xmx64m -XX:+UseSerialGC -jar target/knx-control.jar
# Or preview the UI locally with simulated bus traffic
java -jar target/knx-control.jar --demo --port 8080

# KNX Apartment Setup (`KNX IP BAOS 777`)

Reference notes for the KNX bus, **KNX IP BAOS 777** (`http://192.168.0.18/`), REST API, and KNXnet/IP Tunnelling discovered from the device and live bus captures.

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
| `5/1/5` | — | 1-bit | **Away / Home** (`0` = Away, `1` = Home) | `1.1.11` | Bus-only; independent of `5/0/2` (responded both `1` and `0` on read—verify by toggling Bathroom alone if needed) |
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
2. **BAOS 777 Web UI & REST API vs. ETS:**
   - The BAOS 777 only exposes the **10 ETS-configured datapoints** (`1, 2, 4, 5, 7, 8, 10, 11, 19, 20`) in its Web UI and `/rest/datapoints/values`.
   - Adding new boxes/datapoints to the BAOS 777 Web UI requires **ETS** (the BAOS 777 has `1,200` total datapoint slots across `400` functions, currently `10` used).
   - **Workaround without ETS:** Because KNXnet/IP Tunnelling (`192.168.0.18:3671`) is enabled, scripts or Home Assistant can read and write **bus-only** addresses (`5/1/5`, `5/2/3`, `5/3/3`, etc.) directly over UDP port `3671`.
3. **Existing BAOS Timers & Timezone Note:**
   - Configured cron timers in BAOS (`Vannituba_Day`/`Night` on DP `5`, `Elutuba_Day`/`Night` on DP `8`).
   - Device time mode is `manual` and timezone is currently `Europe/Berlin` (adjustable via REST without ETS).
4. **BAOS Web UI `"Korter"` Label (ETS Room Metadata):**
   - The BAOS Web UI's `"Korter"` room/dashboard name comes from Room `1` programmed via ETS, exposed read-only at `GET /rest/structured/views/rooms` (all 5 boxes sit under `room: 1` in `GET /rest/structured/functions`).
   - It is stored in the ETS parameter bytes (`GET /rest/parameters`, starting with `[1, 75, 111, 114, 116, 101, 114, ...]` = ASCII `"Korter"`) and can only be renamed via ETS.

---

## Workspace Scripts

- `inspect_baos.py` — Lists BAOS 777 rooms, functions, datapoint IDs, KNX group addresses, DPTs, and current values.
- `baos_rest.py` — Inspects REST API state (`status`, `timers`) and reads/writes/logs the 10 BAOS datapoints (`read-dp`, `set-dp`, `history`).
- `knx_sniff.py` — Passive KNX bus sniffer over KNXnet/IP Tunnelling (`192.168.0.18:3671`).
