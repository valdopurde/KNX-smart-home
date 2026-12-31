# KNX Apartment Control

[![CI](https://github.com/valdopurde/KNX-smart-home/actions/workflows/ci.yml/badge.svg)](https://github.com/valdopurde/KNX-smart-home/actions/workflows/ci.yml)

A production home-automation web application running 24/7 on a **Raspberry Pi 3 B**, built in **Java 21** and strict **TypeScript 7.1** with **zero runtime dependencies** (`~725 KB` JAR, `-Xmx64m`). It unifies a KNX heating bus, a reverse-engineered Vallox ventilation unit, Stovetop via Shelly smart plug, an I²C CO₂ sensor, and Open-Meteo solar/weather forecasts into a real-time installable PWA.

`Java 21` · `Zero Runtime Deps` · `~725 KB JAR` · `64 MB Heap (Pi 3 B)` · `Strict TypeScript 7.1` · `378 In-Memory Tests`

---

## Screenshots

### Dashboard & Ventilation
![Dashboard & Ventilation](screenshots/dash_and_ventilation.png)

### 7-Day Telemetry & Heating Finetune Chart
![7-Day Telemetry Chart](screenshots/graph.png)

### Mobile PWA
<img src="screenshots/mobile_pwa.png" alt="Mobile PWA" width="300" />

---

## Try It Locally (No Hardware Required)

Demo mode simulates the KNX bus, BAOS gateway, Vallox unit, Shelly plug, SCD30 CO₂ sensor, and Open-Meteo weather end-to-end:

```bash
npm install && mvn clean package
java -jar target/knx-control.jar --demo --port 8080
```

Open `http://localhost:8080`. Requires JDK 21+, Maven, and Node.js 20+ (build/test only; runtime needs only Java 21).

---

## Key Capabilities

- **KNX Floor Heating Control:** Combines Weinzierl BAOS 777 REST with passive UDP KNXnet/IP tunnelling (`3671`) to read and control all 18 apartment group addresses — including bus-only room Away/Home toggles, valve states, and floor sensors not exposed in BAOS.
- **Vallox 096 MV L Ventilation & CO₂ Automation:** Speaks Vallox's undocumented binary WebSocket protocol for live telemetry, per-mode settings, extendable Boost/Cooling (`EXTRA`), and hysteresis-driven `Away ↔ Home ↔ Boost` control from an I²C Sensirion SCD30 CO₂ sensor.
- **Shelly Plug Stovetop Supervision:** Exposes `/api/fireplace/*` webhooks for a Shelly Plug S Gen3, gating activation on outdoor temperature and polling live wattage every minute to auto-extend or safely exit Fireplace mode.
- **Machine Learning Heating Finetune:** Daily `05:29` online Bayesian Ridge Regression in pure Java combining Open-Meteo outdoor temperature, relative humidity, and vertical south-facing solar irradiance with heating schedule degree-hour integrals to predict and control living-room floor-heating cutoffs.
- **Interactive Telemetry & Installable PWA:** 7-day 10-minute SVG chart (room temps, setpoints, Vallox bypass/post-heater/fan %, CO₂ ppm, heating cutoff), monthly heating cost chart, weekly schedules with automatic 5-second KNX bus collision staggering, Vacation Mode, and offline LAN detection.

---

## System Overview

```text
Devices / LAN                                Core App                                  Clients
─────────────                                ────────                                  ───────
BAOS 777 REST API  ──► BaosPoller ─────────┐
KNXnet/IP UDP      ──► KnxTunnelClient ────┤
Vallox 096 WS      ──► ValloxService ──────┼──► ApartmentController ──► SnapshotBuilder ──► WebServer / SseHub ──► Web UI
Shelly Plug HTTP   ──► FireplaceMonitor ───┤         │  ▲                                     (REST + SSE)
SCD30 I²C Sensor   ──► Co2SensorService ───┤         ▼  │
Open-Meteo HTTPS   ──► OpenMeteoClient ────┘    Per-domain JSON stores
                                                (bus, timers, settings, heating, finetune, temp-log)
```

---

## Engineering Strengths

- **Zero-Runtime-Dependency & Raspberry Pi Optimization:** Built strictly on the Java 21 stdlib and vanilla TypeScript ES modules (`~725 KB` JAR, `~35–50 MB` RAM). Includes a custom RFC 8259 JSON codec with nesting depth limits ([`Json.java`](src/main/java/ee/knx/json/Json.java)), pre-gzipped in-memory allowlisted static assets (`~111 KiB`) with SHA-256 `?v=<hash>` cache busting ([`StaticAssetHandler.java`](src/main/java/ee/knx/web/StaticAssetHandler.java)), bounded buffers everywhere ([`RingLog.java`](src/main/java/ee/knx/util/RingLog.java), `BoundedBytesSubscriber` in [`HttpClients.java`](src/main/java/ee/knx/http/HttpClients.java), coalesced per-section slots in [`SseHub.java`](src/main/java/ee/knx/web/SseHub.java)), and hardened `systemd` sandboxing ([`deploy/knx-control.service`](deploy/knx-control.service): `ProtectSystem=strict`, `NoNewPrivileges=true`, `MemoryMax=192M`, `MALLOC_ARENA_MAX=2`).
- **Custom Protocols & Pure-Java ML:** Hand-written KNXnet/IP UDP tunnelling and cEMI/DPT codecs ([`KnxTunnelClient.java`](src/main/java/ee/knx/knx/KnxTunnelClient.java), [`CemiFrame.java`](src/main/java/ee/knx/knx/CemiFrame.java), [`DptCodec.java`](src/main/java/ee/knx/knx/DptCodec.java)), a minimal RFC 6455 binary WebSocket client with `uint16` checksums and 705-word table mapping for Vallox ([`ValloxWebSocketClient.java`](src/main/java/ee/knx/vallox/ValloxWebSocketClient.java), [`ValloxProtocol.java`](src/main/java/ee/knx/vallox/ValloxProtocol.java)), and pure-Java Bayesian Ridge Regression + degree-hour schedule integration ([`HeatingFinetuneModel.java`](src/main/java/ee/knx/service/finetune/HeatingFinetuneModel.java), [`ScheduleAreaCalculator.java`](src/main/java/ee/knx/service/finetune/ScheduleAreaCalculator.java)).
- **Concurrency, Lock Hierarchies & Crash-Safe Persistence:** Lock-free `AtomicReference<Snapshot>` bus state ([`GaValueState.java`](src/main/java/ee/knx/knx/GaValueState.java)) with CAS staleness checks in [`BaosPoller.java`](src/main/java/ee/knx/service/knx/BaosPoller.java), strict documented lock ordering and generation counters preventing stale async callbacks in [`ValloxGatewayService.java`](src/main/java/ee/knx/service/vallox/ValloxGatewayService.java) and [`FireplaceMonitorService.java`](src/main/java/ee/knx/service/vallox/FireplaceMonitorService.java), and crash-safe atomic JSON/NDJSON writes ([`AtomicJsonFile.java`](src/main/java/ee/knx/util/AtomicJsonFile.java)) batched on 10-minute UTC rollovers through a single-writer [`PeriodicDiskFlusher.java`](src/main/java/ee/knx/service/PeriodicDiskFlusher.java) — verified by [`PersistenceGuardTest.java`](src/test/java/ee/knx/service/PersistenceGuardTest.java) to minimize SD-card wear.
- **SSE Efficiency, XSS & PWA Hygiene:** Section-level `statePatch` diffs and `{ bootId, tempRev }` cursor reconnects ([`sse-lifecycle.ts`](src/main/ts/core/sse-lifecycle.ts)) avoid resending 7 days of logs; backgrounded tabs unregister cleanly. All HTML sinks sanitize via [`escapeHtml()`](src/main/ts/core/dom.ts) / [`safeClassToken()`](src/main/ts/views/bus-monitor.ts), and a minimal Cache-Storage-free [`sw.js`](src/main/resources/static/sw.js) provides offline LAN fallback without stale-asset PWA bugs.
- **Strict Static Gates & Sandbox-Safe In-Memory Testing:** Every build enforces Checkstyle, PMD, NullAway (JSpecify mode), `javac -Xlint:all` with `-Werror`, and strict TypeScript 7.1 (`erasableSyntaxOnly`, `verbatimModuleSyntax`). All **378 automated tests** (227 Java JUnit 5 + 151 Node/TS) run 100% in-memory with zero real sockets or bound ports ([`InMemoryHttpClient.java`](src/test/java/ee/knx/http/InMemoryHttpClient.java), piped WebSocket streams, [`WebRouter.java`](src/main/java/ee/knx/web/WebRouter.java) + [`InMemoryHttpExchange.java`](src/test/java/ee/knx/web/InMemoryHttpExchange.java)) in under 9 seconds.

---

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — Backend package map, frontend TypeScript module layout, static-asset caching, and feature hook-in guide.
- [DEVGUIDE.md](DEVGUIDE.md) — Build/test commands, JVM tuning, CLI flags, Raspberry Pi `systemd` deployment, KNX group address table, and Vallox binary protocol reference.
- [LICENSE](LICENSE) — MIT License.
