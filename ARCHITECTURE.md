# Architecture Overview

Quick orientation map for human developers and AI agents working on **KNX Apartment Control** (zero-dependency Java 21 + vanilla ES-module frontend for Raspberry Pi 3 B).

## High-Level Data Flow

```text
Devices / LAN                                Core App                                  Clients
─────────────                                ────────                                  ───────
BAOS 777 REST API  ──► BaosPoller ─────────┐
KNXnet/IP UDP      ──► KnxTunnelClient ────┼──► ApartmentController ──► SnapshotBuilder ──► WebServer / SseHub ──► Browser UI
Vallox 096 WS      ──► ValloxService ──────┤         │  ▲                                     (REST + SSE)
Shelly Plug HTTP   ──► FireplaceMonitor ───┤         ▼  │
SCD30 I²C Sensor   ──► Co2SensorService ───┘    StateStore &
                                                RoomTemperatureLogService
                                                (knx-state.json / knx-temp-log.json)
```

## Backend Package Map (`src/main/java/ee/knx/`)

| Package | Role | Key Entry Points |
|---|---|---|
| `ee.knx` | Process bootstrap, logging setup, shutdown hook | `Main` |
| `ee.knx.config` | CLI flags & env var parsing | `AppConfig` |
| `ee.knx.model` | Domain models & static KNX group address table | `GroupAddressRegistry`, `GroupAddressSpec`, `RoomId`, `DptType`, `WeeklyTimer`, `CoolingTimer`, `ValloxTempTimer` |
| `ee.knx.knx` | KNXnet/IP tunnelling protocol, cEMI/DPT codecs, live GA value cache | `KnxTunnelClient`, `CemiFrame`, `DptCodec`, `KnxValueCodec`, `GaValueState`, `GroupAddress`, `PhysicalAddress` |
| `ee.knx.baos` | Weinzierl BAOS 777 REST client, structured view parser, cron timer codec | `BaosRestClient`, `BaosStructuredViewParser`, `BaosTimerCodec` |
| `ee.knx.vallox` | Vallox 096 MV L WebSocket client, binary protocol, demo client | `ValloxClient`, `ValloxWebSocketClient`, `ValloxProtocol`, `DemoValloxClient` |
| `ee.knx.shelly` | Shelly Plug S Gen3 HTTP RPC client (Fireplace power supervision) | `SmartPlugClient`, `ShellyPlugClient`, `DemoSmartPlugClient` |
| `ee.knx.co2` | Sensirion SCD30 I²C sensor client (via `scripts/scd30_read.py`) & demo client | `Co2SensorClient`, `Scd30SensorClient`, `DemoCo2SensorClient` |
| `ee.knx.service` | Core cross-domain orchestration, snapshots, and persisted state | `ApartmentController`, `SnapshotBuilder`, `StateStore` |
| `ee.knx.service.vallox` | Vallox ventilation facade + package-private control helpers | `ValloxService` (facade) |
| `ee.knx.service.timer` | BAOS & local weekly/cooling/Vallox temp timers | `TimerService`, `CoolingTimerService`, `ValloxTempTimerService`, `WeeklySchedule` |
| `ee.knx.service.co2` | SCD30 CO₂ polling & automatic Boost/Away control | `Co2SensorService`, `Co2AutoControlService` |
| `ee.knx.service.knx` | BAOS REST polling & outbound KNX write routing | `BaosPoller`, `KnxWriteRouter` |
| `ee.knx.service.history` | 7-day 10-minute room temperature, Vallox & CO₂ history | `RoomTemperatureLogService` |
| `ee.knx.web` | Embedded `jdk.httpserver` REST API, static asset cache, SSE fan-out | `WebServer`, `SseHub` |
| `ee.knx.logging` | Bounded thread-safe in-memory event & JUL log buffers | `AppLog`, `TelegramLog`, `ValloxEventLog`, `Co2EventLog` |
| `ee.knx.util` | Shared non-domain utilities & host telemetry | `RingLog`, `AtomicJsonFile`, `SystemMetricsReader` |
| `ee.knx.demo` | Simulated KNX bus & BAOS gateway for `--demo` mode | `DemoSimulator` |
| `ee.knx.http` | Shared bounded `java.net.http.HttpClient` factory | `HttpClients` |
| `ee.knx.json` | Zero-dependency JSON parser/serializer & record annotations | `Json`, `JsonObject`, `JsonProperty`, `JsonIgnore` |

### `ee.knx.service.*` Breakdown

- **Root (`ee.knx.service`)**
  - `ApartmentController` — wires all domain services, manages poll/timer/side-effect executors, handles incoming KNX frames, exposes commands to `WebServer`, drives SSE updates.
  - `SnapshotBuilder` — builds `/api/state` and slim SSE JSON snapshots from all live states, devices, timers, and logs.
  - `StateStore` — debounced crash-safe persistence of `knx-state.json` (bus-only states, local timers, feature toggles, monthly heating minutes/watt-minutes).
- **KNX / BAOS Coordination (`ee.knx.service.knx`)**
  - `BaosPoller` — periodic BAOS REST refresh and datapoint discovery.
  - `KnxWriteRouter` — routes writes to BAOS REST, KNXnet/IP tunnel, or `DemoSimulator`.
- **Vallox Ventilation (`ee.knx.service.vallox`)**
  - `ValloxService` — sole `public` facade in this package, coordinating package-private helpers:
    - `ValloxGatewayService` (connection, polling, table reads/writes)
    - `ValloxEvaluator` (mode/cooling/boost/efficiency calculations)
    - `CoolingControlService` (timed Cooling / `EXTRA` mode & safety checks)
    - `BoostControlService` (Boost mode & auto-CO₂ boost integration)
    - `FireplaceMonitorService` (Fireplace mode + Shelly Plug power supervision)
- **Timers & Schedules (`ee.knx.service.timer`)**
  - `TimerService` — BAOS weekly timers + local weekly timer coordination (using package-private `LocalWeeklyTimerService`).
  - `CoolingTimerService` — app-managed Vallox Cooling timers.
  - `ValloxTempTimerService` — app-managed Vallox Home/Away target temp timers.
  - `WeeklySchedule` — shared weekly day/time validation and normalization.
- **CO₂ Automation (`ee.knx.service.co2`)**
  - `Co2SensorService` — periodic SCD30 polling & reading history.
  - `Co2AutoControlService` — automatic Vallox Boost / Away control based on CO₂ ppm.
- **History (`ee.knx.service.history`)**
  - `RoomTemperatureLogService` — 7-day 10-minute history (`knx-temp-log.json`) for room temps, Vallox bypass/heater/fan, and CO₂ ppm, with delta revisions for SSE.

## Frontend Map (`src/main/resources/static/`)

- **Entry & Shell:** `index.html`, `js/main.js` (tabs, SSE lifecycle, log polling), `js/api.js` (HTTP helpers), `js/ui.js` (shared UI/formatting/tooltips).
- **Views:**
  - `js/dashboard.js` — main room cards, Vallox Cooling/Boost/Fireplace controls, mode buttons.
  - `js/timers.js`, `js/timer-modal.js`, `js/timer-kinds.js` — weekly/cooling/Vallox temp timers CRUD & grouping.
  - `js/schedule-chart.js`, `js/schedule-data.js` — 7-day temperature/CO₂/heating chart & schedule visualization.
  - `js/gateway-info.js` — BAOS, Vallox, CO₂, Shelly, and Pi system metrics info cards.
  - `js/settings.js` — Vallox mode settings & automation toggles.
  - `js/bus-monitor.js` — live KNX telegrams, Vallox events, CO₂ events, and server logs.
- **Styles:** `css/base.css`, `css/dashboard.css`, `css/views.css`.
- **Static Asset Allowlist:** Any new static file under `static/` **must** also be added to `WebServer.STATIC_ALLOWLIST`.

## Where to Hook In a New Feature

1. **New hardware/client integration:** Add an interface + live/demo implementations under `ee.knx.<device>` (following `ee.knx.shelly` or `ee.knx.co2`).
2. **New business rule or automation:** Add a focused service in `ee.knx.service.<domain>` (keep helpers package-private behind the domain facade), wire it in `ApartmentController`, and expose state via `SnapshotBuilder`.
3. **New persisted setting or local timer:** Add fields & JSON codec methods in `StateStore` (writes go through `AtomicJsonFile`).
4. **New HTTP endpoint:** Add route handling in `WebServer` and API helper in `static/js/api.js`.
5. **New UI view or card:** Update `index.html`, the matching `static/js/*.js` module, and `WebServer.STATIC_ALLOWLIST` if adding a new file.

## Build & Test Commands

```bash
# Fast inner loop (skips Checkstyle & PMD while iterating)
mvn test -Pfast -Dtest=ValloxServiceTest

# Full Java lint (Checkstyle + PMD)
mvn validate

# Full build: lint, compile (-Xlint as errors), all Java tests, JAR
mvn clean package

# Frontend JavaScript unit tests
node --test src/test/js/*.mjs
```
