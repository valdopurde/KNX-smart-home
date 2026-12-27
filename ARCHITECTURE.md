# Architecture Overview

Quick orientation map for human developers and AI agents working on **KNX Apartment Control** (zero-dependency Java 21 + strict TypeScript ES-module frontend for Raspberry Pi 3 B).

## High-Level Data Flow

```text
Devices / LAN                                Core App                                  Clients
─────────────                                ────────                                  ───────
BAOS 777 REST API  ──► BaosPoller ─────────┐
KNXnet/IP UDP      ──► KnxTunnelClient ────┤
Vallox 096 WS      ──► ValloxService ──────┼──► ApartmentController ──► SnapshotBuilder ──► WebServer / SseHub ──► Browser UI
Shelly Plug HTTP   ──► FireplaceMonitor ───┤         │  ▲                                     (REST + SSE)
SCD30 I²C Sensor   ──► Co2SensorService ───┤         ▼  │
Open-Meteo HTTPS   ──► OpenMeteoClient ────┘    Per-domain JSON stores
                                                (bus, timers, settings, heating, finetune, temp-log)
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
| `ee.knx.weather` | Open-Meteo daytime weather & vertical south solar irradiance client & demo client | `WeatherClient`, `OpenMeteoClient`, `DemoWeatherClient` |
| `ee.knx.service` | Wiring/lifecycle root, 10-min disk flusher, snapshot assembler, settings & Vacation Mode | `ApartmentController` (`.Builder`), `PeriodicDiskFlusher`, `SnapshotBuilder`, `SettingsStore`, `VacationModeService` (+ package-private `MinuteSampler`, `StateBroadcaster`, `SideEffectExecutor`) |
| `ee.knx.service.vallox` | Vallox ventilation facade + package-private control & snapshot helpers | `ValloxService` (facade) |
| `ee.knx.service.timer` | BAOS & local weekly/cooling/Vallox temp timers + timer store/snapshots | `TimerService`, `CoolingTimerService`, `ValloxTempTimerService`, `LocalTimerStore`, `WeeklySchedule`, `TimerSnapshotBuilder` |
| `ee.knx.service.co2` | SCD30 CO₂ polling, snapshots & automatic Away/Home/Boost control | `Co2SensorService`, `Co2AutoControlService` |
| `ee.knx.service.finetune` | Elutuba Heating Finetune engine (Bayesian Ridge model, schedule-area solver, store) | `HeatingFinetuneService`, `HeatingFinetuneStore` (+ package-private `HeatingFinetuneModel`, `ScheduleAreaCalculator`) |
| `ee.knx.service.knx` | BAOS REST polling, KNX write routing, incoming frame handling, bus state store & KNX snapshots | `BaosPoller`, `KnxWriteRouter`, `KnxBusHandler`, `KnxBusStateStore`, `KnxSnapshotBuilder` |
| `ee.knx.service.history` | 7-day 10-minute room temperature/CO₂ history & monthly heating stats store | `RoomTemperatureLogService`, `HeatingStatsStore` |
| `ee.knx.web` | Embedded `jdk.httpserver` router, SSE fan-out & package-private domain route/static handlers | `WebServer`, `SseHub` (+ `KnxRoutes`, `ValloxRoutes`, `TimerRoutes`, `StaticAssetHandler`, `HttpIO`) |
| `ee.knx.logging` | Bounded thread-safe in-memory event & JUL log buffers | `AppLog`, `TelegramLog`, `ValloxEventLog`, `Co2EventLog` |
| `ee.knx.util` | Shared non-domain utilities, persistence contracts & host telemetry | `RingLog`, `AtomicJsonFile`, `FlushableStore`, `LocalAddressResolver`, `SystemMetricsReader` |
| `ee.knx.demo` | Simulated KNX bus, BAOS gateway & demo fireplace heater for `--demo` mode | `DemoSimulator`, `DemoFireplaceHeater` |
| `ee.knx.http` | Shared bounded `java.net.http.HttpClient` factory | `HttpClients` |
| `ee.knx.json` | Zero-dependency JSON parser/serializer & record annotations | `Json`, `JsonMap`, `JsonList`, `JsonObject`, `JsonProperty`, `JsonIgnore` |

### `ee.knx.service.*` Breakdown

- **Root (`ee.knx.service`)**
  - `ApartmentController` — lean wiring & lifecycle root (`ApartmentController.builder(...)`), manages poll/timer schedulers, `start()`/`close()`, and exposes domain facades directly to `WebServer` routes.
  - `PeriodicDiskFlusher` — **single 10-minute disk writer** (`FLUSH_INTERVAL_SECONDS = 600L`) owning the sole I/O lock (`ioLock`) and performing all atomic file writes for registered dirty `FlushableStore`s (`KnxBusStateStore`, `HeatingStatsStore`, `HeatingFinetuneStore`, `RoomTemperatureLogService`) on `:00/:10/:20/:30/:40/:50` UTC boundaries and synchronously on shutdown (`close()` waits for any in-flight flush to release `ioLock` before writing remaining dirty state). Enforced by `PersistenceGuardTest`.
  - `MinuteSampler` (package-private) — 1-minute sampler accumulating monthly heating counters, 10-minute room-temp history, Heating Finetune minute ticks, cached Pi host metrics & server endpoint (`LocalAddressResolver`), and ticking `PeriodicDiskFlusher`.
  - `SideEffectExecutor` (package-private) — bounded single-threaded executor for coalesced disk flushes, safety checks, and SSE notifications.
  - `StateBroadcaster` (package-private) — dirty-flag section-level `statePatch` diffing, incremental 7-day room-temperature delta broadcasts, and unified 60-second SSE heartbeat maintenance over `SseHub` (per-section coalescing slots, no separate heartbeat thread).
  - `SnapshotBuilder` — lightweight top-level assembler composing domain snapshot builders and incremental log snapshots.
  - `SettingsStore` — crash-safe persistence for automation toggles and schedules (`knx-settings.json`: Auto CO₂, Automatic Fireplace, Vacation Mode, Heating Finetune config).
  - `VacationModeService` — stateful one-shot Vacation Mode scheduler (`OFF` / `SCHEDULED` / `ACTIVE`): sets all rooms Away, enables Auto CO₂, and pauses Heating Finetune at `startAt`; sets Vannituba & Elutuba Home and restores prior Auto CO₂ / Heating Finetune states at `endAt` or manual disable.
- **KNX / BAOS Coordination (`ee.knx.service.knx`)**
  - `BaosPoller` — periodic BAOS REST refresh and datapoint discovery.
  - `KnxWriteRouter` — routes room/apartment/GA writes to BAOS REST, KNXnet/IP tunnel, or `DemoSimulator`.
  - `KnxBusHandler` — handles incoming KNXnet/IP cEMI frames (logging, state updates, persistence, Vallox sync, safety stop, and immediate SSE broadcasts on room heating flag changes).
  - `KnxBusStateStore` — crash-safe persistence for bus-only KNX states (`knx-bus-state.json`), flushed on the 10-minute bucket rollover only when dirty (and on shutdown).
  - `KnxSnapshotBuilder` — builds BAOS, KNX tunnel, rooms, and group-address snapshot sections.
- **Vallox Ventilation (`ee.knx.service.vallox`)**
  - `ValloxService` — sole `public` facade in this package (including Fireplace auto-mode toggle/API gating), coordinating package-private helpers:
    - `ValloxGatewayService` (connection, polling, table reads/writes)
    - `ValloxEvaluator` (mode/cooling/boost/efficiency calculations)
    - `ValloxSnapshot` (Vallox & Shelly connection snapshot sections)
    - `CoolingControlService` (timed Cooling / `EXTRA` mode & safety checks)
    - `BoostControlService` (Boost mode & auto-CO₂ Away/Home/Boost integration)
    - `FireplaceMonitorService` (Fireplace mode + Shelly Plug power supervision)
- **Timers & Schedules (`ee.knx.service.timer`)**
  - `TimerService` — BAOS weekly timers + local weekly timer coordination (using package-private `LocalWeeklyTimerService`).
  - `CoolingTimerService` — app-managed Vallox Cooling timers (`cooling-timers.json`).
  - `ValloxTempTimerService` — app-managed Vallox Home/Away target temp timers (`vallox-temp-timers.json`).
  - `LocalTimerStore` — generic crash-safe JSON persistence for local weekly timers.
  - `WeeklySchedule` — shared weekly day/time validation and normalization.
  - `TimerSnapshotBuilder` — builds BAOS/local timer lists and timer-target metadata snapshots.
- **CO₂ Automation (`ee.knx.service.co2`)**
  - `Co2SensorService` — periodic SCD30 polling, reading history & CO₂ connection snapshot.
  - `Co2AutoControlService` — automatic Vallox Away/Home/Boost control based on CO₂ ppm.
- **Heating Finetune (`ee.knx.service.finetune`)**
  - `HeatingFinetuneService` — daily `05:29` train + predict cycle & `22:59` evening snapshot for Elutuba floor heating (Observe and Control modes, automatic Away cutoff in Control mode, Auto CO₂ Boost day exclusion).
  - `HeatingFinetuneModel` (package-private) — pure-Java physics-informed Bayesian Ridge Regression predicting daytime `ΔT = T_23:00 - T_05:30` and solving required Elutuba heating area.
  - `ScheduleAreaCalculator` (package-private) — integrates BAOS weekly heating schedules into degree-hour demand areas (`°C·h`) and maps required area back to a cutoff minute.
  - `HeatingFinetuneStore` — `FlushableStore` persisting active day/prediction state (`knx-finetune-state.json`) and append-only daily training records (`knx-finetune-history.jsonl`).
- **History (`ee.knx.service.history`)**
  - `RoomTemperatureLogService` — 7-day 10-minute history (`knx-temp-log-YYYY-MM-DD.jsonl`) for room temps, Vallox bypass/heater/fan, and CO₂ ppm, with delta revisions for SSE.
  - `HeatingStatsStore` — thread-safe monthly KNX heating minutes and Vallox post-heater watt-minutes accumulator & persistence (`knx-heating-stats.json`).

## Frontend Map (`src/main/resources/static/` & `src/main/ts/`)

TypeScript 7.1 (strict mode) sources live under `src/main/ts/` and are compiled by `tsc` into `target/classes/static/js/` during Maven's `compile` phase (`exec-maven-plugin`), while `index.html`, `favicon.svg`, PWA assets (`manifest.webmanifest`, `sw.js`, `icon-192.png`, `icon-512.png`, `icon-maskable-512.png`), and `css/` live in `src/main/resources/static/`.

- **Entry & Core:** `index.html`, `sw.js` (navigation offline fallback), `main.ts` (app bootstrap, store subscriptions, topbar badges), `core/store.ts` (lightweight pub/sub state store with selective section notifications), `core/api.ts` (HTTP/EventSource helpers, cursor URL builders & `mergeStatePatch`), `core/sse-lifecycle.ts` (150s SSE staleness watchdog, wake recovery & `bootId`/`tempRev` reconnect cursor), `core/dom.ts` (DOM/formatting/theme/tabs/room colors), `core/time.ts` (apartment timezone formatting & zoned date-time helpers), `core/tooltips.ts`, `core/touch-guard.ts`, `core/ui-update.ts`, `core/mech-font.ts`.
- **Views:**
  - `dashboard/` — `ventilation.ts` (Vallox Cooling/Boost/Fireplace controls, mode buttons, banners, telemetry), `room-cards.ts` (room cards & setpoint debounce state machine), `room-svg.ts` (7-segment LCD, presence & 3D jog/mode SVGs).
  - `schedule/` — `schedule-data.ts` (pure weekly schedule, 7-day log series/domains & cursor-aware `mergeStateRoomTempLog`/`applyRoomTempLogEvent`), `schedule-svg.ts` (SVG grid/axes/series/now renderers), `schedule-tooltip.ts` (hover snap, crosshair & touch scrubbing), `schedule-chart.ts` (chart coordinator, day pills & legend).
  - `settings/` — `settings.ts` (coordinator), `vallox-modes.ts` (Vallox mode settings cards), `auto-toggles.ts` (CO₂ Auto & Fireplace Auto toggles), `heating-finetune.ts` (Heating Finetune card), `vacation-mode.ts` (Vacation Mode scheduling & validation).
  - `timers/` — `timers.ts`, `timer-modal.ts`, `timer-kinds.ts` (weekly/cooling/Vallox temp timers CRUD & grouping).
  - `views/` — `gateway-info.ts` (BAOS, Vallox, CO₂, Shelly & Pi metrics), `cost-chart.ts` (monthly heating cost series & stacked SVG bar chart), `bus-monitor.ts` (live KNX, Vallox, CO₂ & server logs).
- **Styles:** `css/tokens.css`, `css/base.css`, `css/components.css`, `css/dashboard.css`, `css/schedule.css`, `css/views.css`, `css/info.css`.
- **Static Asset Serving & Caching (`StaticAssetHandler` / `HttpIO`):** Allowlisted files are cached gzip-only in memory (`~111 KiB`, streaming `GZIPInputStream` only for non-gzip clients) with distinct `-gzip` ETags and `Vary: Accept-Encoding`. Startup rewrites inject `?v=<uiHash>` into `index.html` asset links and relative `/js/*.js` ES imports so versioned CSS/JS serve `Cache-Control: public, max-age=31536000, immutable` (`/index.html`, `/manifest.webmanifest`, and `/sw.js` stay `no-cache`; unversioned `/favicon.svg` and `.png` icons use `max-age=86400`), while JSON REST responses `>= 1 KB` gzip on demand. Any new static file under `static/` or `.ts` module under `src/main/ts/` **must** also be added to `StaticAssetHandler.STATIC_ALLOWLIST`.

## Where to Hook In a New Feature

1. **New hardware/client integration:** Add an interface + live/demo implementations under `ee.knx.<device>` (following `ee.knx.shelly`, `ee.knx.co2`, or `ee.knx.weather`).
2. **New business rule or automation:** Add a focused service in `ee.knx.service.<domain>` (keep helpers package-private behind the domain facade), wire it in `ApartmentController`, and expose state via the domain's snapshot builder.
3. **New persisted telemetry/state or user setting:**
   - **Periodic state/telemetry (Tier 1):** Implement `FlushableStore` (`isDirty()`, `prepareWrite()`, `markFlushed(token)`) in the owning domain package and register it with `diskFlusher.register(...)` in `ApartmentController`. Periodic stores never touch disk or hold file locks — `PeriodicDiskFlusher` serializes all writes under a single `ioLock`, enforced by `PersistenceGuardTest` in `mvn test`.
   - **Rare explicit user setting (Tier 2):** Add a field in `SettingsStore` (`knx-settings.json`).
4. **New HTTP endpoint:** Add route handling to the matching handler in `ee.knx.web` (`KnxRoutes`, `ValloxRoutes`, or `TimerRoutes`) and API helper in `src/main/ts/core/api.ts`.
5. **New UI view or card:** Update `src/main/resources/static/index.html`, the matching `src/main/ts/<feature>/*.ts` module (and `src/main/ts/types.d.ts`), and `StaticAssetHandler.STATIC_ALLOWLIST` if adding a new file.

## Build & Test Commands

```bash
# Fast inner loop (skips Checkstyle, PMD & FE tests while iterating)
mvn test -Pfast -Dtest=ValloxServiceTest

# Full Java lint (Checkstyle + PMD)
mvn validate

# Full build: lint, Java 21 + NullAway + TypeScript compile, all Java & FE tests, JAR
mvn clean package

# Frontend TypeScript compile / typecheck / watch / tests standalone
npm run build
npm run typecheck
npm run watch
npm test
```
