# Architecture Overview

Codebase map for human developers and AI agents working on **KNX Apartment Control** (zero-runtime-dependency Java 21 + strict TypeScript ES-module frontend for Raspberry Pi 3 B). For build/test commands, CLI flags, deployment, and hardware protocol references, see [DEVGUIDE.md](DEVGUIDE.md).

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
| `ee.knx.model` | Domain models & static KNX group address table | `GroupAddressRegistry`, `GroupAddressSpec`, `RoomId`, `DptType`, `WeeklyTimer`, `ValloxTempTimer` |
| `ee.knx.knx` | KNXnet/IP tunnelling protocol, cEMI/DPT codecs, live GA value cache | `KnxTunnelClient`, `CemiFrame`, `DptCodec`, `KnxValueCodec`, `GaValueState`, `GroupAddress`, `PhysicalAddress` |
| `ee.knx.baos` | Weinzierl BAOS 777 REST client, structured view parser, cron timer codec | `BaosRestClient`, `BaosStructuredViewParser`, `BaosTimerCodec` |
| `ee.knx.vallox` | Vallox 096 MV L WebSocket client, binary protocol, demo client | `ValloxClient`, `ValloxWebSocketClient`, `ValloxProtocol`, `DemoValloxClient` |
| `ee.knx.shelly` | Shelly Plug S Gen3 HTTP RPC client (Fireplace power supervision) | `SmartPlugClient`, `ShellyPlugClient`, `DemoSmartPlugClient` |
| `ee.knx.co2` | Sensirion SCD30 I²C sensor client (via `scripts/scd30_read.py`) & demo client | `Co2SensorClient`, `Scd30SensorClient`, `DemoCo2SensorClient` |
| `ee.knx.weather` | Open-Meteo daytime weather & vertical south solar irradiance client & demo client | `WeatherClient`, `OpenMeteoClient`, `DemoWeatherClient` |
| `ee.knx.service` | Wiring/lifecycle root, 10-min disk flusher, snapshot assembler, settings & Vacation Mode | `ApartmentController` (`.Builder`), `PeriodicDiskFlusher`, `SnapshotBuilder`, `SettingsStore`, `VacationModeService` (+ package-private `MinuteSampler`, `StateBroadcaster`, `SideEffectExecutor`) |
| `ee.knx.service.vallox` | Vallox ventilation facade + package-private control & snapshot helpers | `ValloxService` (facade) |
| `ee.knx.service.timer` | BAOS & local weekly/Vallox temp timers + timer store/snapshots | `TimerService`, `ValloxTempTimerService`, `LocalTimerStore`, `WeeklySchedule`, `TimerSnapshotBuilder` |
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
  - `ApartmentController` — wiring & lifecycle root (`ApartmentController.builder(...)`); owns schedulers, `start()`/`close()`, and exposes domain facades to `WebServer` routes.
  - `PeriodicDiskFlusher` — sole 10-minute disk writer (`FLUSH_INTERVAL_SECONDS = 600L`) owning `ioLock`; flushes registered dirty `FlushableStore`s atomically on `:00/:10/...` UTC boundaries and synchronously on `close()`. Enforced by `PersistenceGuardTest`.
  - `MinuteSampler` (package-private) — 1-minute tick accumulating monthly heating stats, 10-minute temp history, Finetune ticks, cached Pi metrics (`LocalAddressResolver`), and ticking `PeriodicDiskFlusher`.
  - `SideEffectExecutor` (package-private) — bounded single-threaded executor for coalesced disk flushes, safety checks, and SSE notifications.
  - `StateBroadcaster` (package-private) — dirty-flag section-level `statePatch` diffing, 7-day temp delta pushes, and unified 60s SSE heartbeats over `SseHub` (per-section coalesced slots, no dedicated heartbeat thread).
  - `SnapshotBuilder` — top-level assembler composing domain and incremental log snapshots.
  - `SettingsStore` — crash-safe persistence for automation toggles/schedules (`knx-settings.json`).
  - `VacationModeService` — one-shot Vacation Mode state machine (`OFF` / `SCHEDULED` / `ACTIVE`) coordinating rooms, Auto CO₂, and Heating Finetune.
- **KNX / BAOS (`ee.knx.service.knx`)**
  - `BaosPoller` — periodic BAOS REST refresh and datapoint discovery.
  - `KnxWriteRouter` — routes writes to BAOS REST, KNXnet/IP tunnel, or `DemoSimulator`.
  - `KnxBusHandler` — handles incoming cEMI frames (logging, state, persistence, Vallox sync, safety stop, immediate SSE pushes on heating flag changes).
  - `KnxBusStateStore` — `FlushableStore` for bus-only KNX states (`knx-bus-state.json`).
  - `KnxSnapshotBuilder` — builds BAOS, KNX tunnel, rooms, and GA snapshot sections.
- **Vallox (`ee.knx.service.vallox`)**
  - `ValloxService` — sole `public` facade in the package, coordinating package-private helpers: `ValloxGatewayService` (polling/reads/writes), `ValloxEvaluator` (mode/efficiency calculations), `ValloxSnapshot`, `CoolingControlService` (`EXTRA` mode & frost/heating checks), `BoostControlService` (Boost & Auto CO₂), and `FireplaceMonitorService` (Fireplace & Shelly supervision).
- **Timers (`ee.knx.service.timer`)**
  - `TimerService` (BAOS + local weekly timers via package-private `LocalWeeklyTimerService`), `ValloxTempTimerService`, `LocalTimerStore`, `WeeklySchedule`, and `TimerSnapshotBuilder`.
- **CO₂ (`ee.knx.service.co2`)**
  - `Co2SensorService` (SCD30 polling, history & snapshot) and `Co2AutoControlService` (Away/Home/Boost automation).
- **Heating Finetune (`ee.knx.service.finetune`)**
  - `HeatingFinetuneService` — daily `05:29` train/predict cycle, `22:59` evening snapshot, and Control-mode Away cutoff.
  - `HeatingFinetuneModel` (package-private) — pure-Java Bayesian Ridge Regression predicting daytime `ΔT = T_23:00 - T_05:30` and solving required heating area.
  - `ScheduleAreaCalculator` (package-private) — integrates BAOS weekly schedules into degree-hour demand (`°C·h`) and maps required area back to a cutoff minute.
  - `HeatingFinetuneStore` — `FlushableStore` for `knx-finetune-state.json` and append-only `knx-finetune-history.jsonl`.
- **History (`ee.knx.service.history`)**
  - `RoomTemperatureLogService` (`FlushableStore` for daily `knx-temp-log-YYYY-MM-DD.jsonl` with SSE revision deltas) and `HeatingStatsStore` (`FlushableStore` for monthly `knx-heating-stats.json`).

## Frontend Map (`src/main/resources/static/` & `src/main/ts/`)

Strict TypeScript 7.1 sources in `src/main/ts/` compile via `tsc` into `target/classes/static/js/` during Maven's `compile` phase; static HTML, CSS, and PWA files (`index.html`, `favicon.svg`, `manifest.webmanifest`, `sw.js`, `icon-*.png`, `css/`) live in `src/main/resources/static/`.

- **Entry & Core:** `index.html`, `sw.js`, `main.ts` (bootstrap & topbar badges), `core/store.ts` (selective section pub/sub), `core/api.ts` (HTTP/SSE helpers, cursor URLs & `mergeStatePatch`), `core/sse-lifecycle.ts` (150s staleness watchdog, wake recovery & `{ bootId, tempRev }` cursor), `core/dom.ts`, `core/time.ts`, `core/tooltips.ts`, `core/touch-guard.ts`, `core/ui-update.ts`, `core/mech-font.ts`.
- **Views:**
  - `dashboard/` — `ventilation.ts`, `room-cards.ts` (with setpoint debounce state machine), `room-svg.ts`.
  - `schedule/` — `schedule-data.ts` (weekly schedule, 7-day series & cursor merge), `schedule-svg.ts`, `schedule-tooltip.ts` (hover/touch scrub), `schedule-chart.ts`.
  - `settings/` — `settings.ts`, `vallox-modes.ts`, `auto-toggles.ts`, `heating-finetune.ts`, `vacation-mode.ts`.
  - `timers/` — `timers.ts`, `timer-modal.ts`, `timer-kinds.ts`.
  - `views/` — `gateway-info.ts`, `cost-chart.ts`, `bus-monitor.ts`.
- **Styles:** `css/tokens.css`, `css/base.css`, `css/components.css`, `css/dashboard.css`, `css/schedule.css`, `css/views.css`, `css/info.css`.
- **Static Asset Caching (`StaticAssetHandler` / `HttpIO`):**
  - Allowlisted files are cached gzip-only in memory (`~111 KiB`, streaming `GZIPInputStream` only for non-gzip clients) with `-gzip` ETags and `Vary: Accept-Encoding`.
  - Startup rewrites inject `?v=<uiHash>` into `index.html` links and relative `/js/*.js` ES imports → versioned CSS/JS serve `Cache-Control: public, max-age=31536000, immutable`; `/index.html`, `/manifest.webmanifest`, and `/sw.js` stay `no-cache`; unversioned `/favicon.svg` and `.png` icons use `max-age=86400`.
  - JSON REST responses `>= 1 KB` gzip on demand.
  - Any new file under `static/` or `.ts` module under `src/main/ts/` **must** be added to `StaticAssetHandler.STATIC_ALLOWLIST`.

## Where to Hook In a New Feature

1. **New hardware/client integration:** Add an interface + live/demo implementations under `ee.knx.<device>` (matching `ee.knx.shelly`, `ee.knx.co2`, or `ee.knx.weather`).
2. **New business rule or automation:** Add a service under `ee.knx.service.<domain>` (keep helpers package-private behind the facade), wire it in `ApartmentController`, and expose state via its snapshot builder.
3. **New persisted state or setting:**
   - **Periodic telemetry/state (Tier 1):** Implement `FlushableStore` (`isDirty()`, `prepareWrite()`, `markFlushed(token)`) and register with `diskFlusher.register(...)` in `ApartmentController`. Periodic stores never touch disk directly (enforced by `PersistenceGuardTest`).
   - **Rare user setting (Tier 2):** Add a field in `SettingsStore` (`knx-settings.json`).
4. **New HTTP endpoint:** Add routing in `ee.knx.web` (`KnxRoutes`, `ValloxRoutes`, or `TimerRoutes`) and a client helper in `src/main/ts/core/api.ts`.
5. **New UI view or card:** Update `src/main/resources/static/index.html`, the matching `src/main/ts/<feature>/*.ts` module (and `src/main/ts/types.d.ts`), and `StaticAssetHandler.STATIC_ALLOWLIST` for any new file.
