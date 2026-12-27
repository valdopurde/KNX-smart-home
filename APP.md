# KNX Apartment Control (Java 21)

A lightweight, zero-runtime-dependency Java 21 web application designed for a **Raspberry Pi 3 B** on the same LAN as the Weinzierl **KNX IP BAOS 777** (`192.168.0.18`).

## Architecture

- **Zero external runtime dependencies** — uses only the Java 21 standard library (`jdk.httpserver`, `java.net.http`, `DatagramSocket`, `Socket`, virtual threads). Single ~675 KB JAR, ~35–50 MB RAM on Raspberry Pi 3 B (`-Xmx64m`).
- **Hybrid KNX communication** (covering all 18 group addresses in `README.md`):
  - **BAOS 777 REST API** (`http://192.168.0.18/rest/`, authenticated with `secret.json`) — reads/writes the 10 ETS-configured datapoints (air temperatures, setpoints, Ventilation `5/0/3`, Comfort mode `5/0/2`), device status, and configured BAOS cron timers.
  - **KNXnet/IP Tunnelling** (`192.168.0.18:3671`, UDP) — passive real-time bus listener + writes for bus-only group addresses (per-room Away/Home `5/1/5`, `5/2/3`, `5/3/3`; Bathroom floor temperature `5/1/6`; heating demand/valve states `5/1/8`, `5/2/0`, `5/3/0`; setpoint mirror `5/1/0`; status flags `5/0/1`, `5/1/1`), plus fallback if BAOS REST is unavailable.
- **Vallox 096 MV L, Shelly Plug S Gen3, SCD30 CO₂ & Open-Meteo integrations:**
  - Minimal RFC 6455 binary WebSocket client (`ws://192.168.0.193:80/`) for live ventilation telemetry, extendable Boost and Cooling (`EXTRA`), Fireplace, and per-mode settings.
  - Shelly Plug S Gen3 HTTP RPC client (`http://192.168.0.190/rpc/Switch.GetStatus?id=0`) supervising active Fireplace sessions every minute and running passive startup / 4-hour health pings while idle.
  - Sensirion SCD30 I²C sensor reader (`/dev/i2c-<bus>` via bundled zero-dependency Python 3 script `src/main/resources/scripts/scd30_read.py`) powering live CO₂ telemetry and Automatic CO₂ Mode Control (`Away ↔ Home ↔ Boost`).
  - Open-Meteo HTTPS client (`api.open-meteo.com`, Tallinn coordinates) fetching daytime outdoor temperature, RH, and vertical south-facing solar irradiance once daily at `05:29` for the Elutuba **Heating Finetune** engine (plus scheduled **Vacation Mode**).
- **Local persistence:** `--state-file` (defaulting to `<secret-dir>/knx-state.json`) anchors per-domain sibling files in the same directory:
  - **Periodic (Tier 1, serialized by `PeriodicDiskFlusher` on 10-minute UTC rollovers and shutdown):** `knx-bus-state.json` (bus-only KNX states), `knx-heating-stats.json` (monthly KNX heating minutes & Vallox post-heater watt-minutes), `knx-finetune-state.json` / `knx-finetune-history.jsonl` (Heating Finetune model & daily records), and daily append-only `knx-temp-log-YYYY-MM-DD.jsonl` (7-day 10-minute room temperature, Vallox bypass, post-heater with 45s post-cooling spike suppression, effective fan `%`, and SCD30 CO₂ history).
  - **Explicit user settings/timers (Tier 2, atomic write on change):** `knx-settings.json` (Auto CO₂, Automatic Fireplace, Vacation Mode, Heating Finetune toggles), `cooling-timers.json`, and `vallox-temp-timers.json`.
- **Live Web UI & PWA** — strict TypeScript (`src/main/ts/`, compiled to ES modules during `mvn compile`) + offline-ready HTML/CSS/PWA assets (`manifest.webmanifest`, `sw.js` offline fallback, PNG icons) cached gzip-only in memory (`~111 KiB`) with `?v=<uiHash>` versioning on HTML asset links and relative JS module imports (`immutable` 1-year `Cache-Control` for versioned CSS/JS, `max-age=86400` for `/favicon.svg` and `.png` icons, `no-cache` for `/index.html`, `/manifest.webmanifest`, and `/sw.js`), plus on-demand gzip for JSON REST payloads `>= 1 KB`. Live state streams over Server-Sent Events (`/api/events`) via section-level `statePatch` diffs on a unified 60s broadcast/heartbeat timer (skipping redundant pings; immediate on user actions and KNX heating flag changes), cursor-based `roomTempLog` reconnects (`bootId` + `tempRev`), auto-pausing via `POST /api/events/close` when backgrounded, UI build update prompts, and on-demand 5-second `/api/logs` polling (KNX, Vallox, CO₂ & server logs) while the Logs tab is active.

## Build & Test

See [ARCHITECTURE.md](ARCHITECTURE.md) for a quick package map and data-flow overview.

Requires JDK 21+, Maven, and Node.js 20+ (run `npm install` once to install the TypeScript compiler):

```bash
# Fast inner-loop Java test run (skips Checkstyle, PMD & FE tests while iterating)
mvn test -Pfast -Dtest=ValloxServiceTest

# Run pre-build Java lint checks (Checkstyle + PMD) on main & test sources
mvn validate

# Full build: lint, Java 21 + NullAway + TypeScript compile, all Java & FE tests, and executable JAR
mvn clean package

# Frontend TypeScript build / typecheck / unit tests standalone
npm run build
npm run typecheck
npm test
```

Produces `target/knx-control.jar` compiled with `--release 21`.

## Run Locally

### Live mode (on the apartment network with `secret.json` in current directory)

```bash
java -Xms16m -Xmx64m -XX:+UseSerialGC -jar target/knx-control.jar
```

Open `http://localhost` (or `http://<raspberry-pi-ip>` from any phone/laptop on the LAN).

### Demo / Simulation mode (test UI without connecting to BAOS 777)

```bash
java -jar target/knx-control.jar --demo --port 80
```

## CLI Options & Environment Variables

| Flag | Env Var | Default | Description |
|---|---|---|---|
| `--host` | `KNX_HOST` | `192.168.0.18` | BAOS 777 IP address |
| `--knx-port` | `KNX_TUNNEL_PORT` | `3671` | KNXnet/IP Tunnelling UDP port |
| `--baos-url` | `KNX_BAOS_URL` | `http://<host>` | BAOS 777 REST base URL |
| `--secret` | `KNX_SECRET_FILE` | `./secret.json` | Credentials JSON (`username`, `password`) |
| `--state-file` | `KNX_STATE_FILE` | `<secret-dir>/knx-state.json` | Anchor path for per-domain persistence files (`knx-bus-state.json`, `knx-settings.json`, `knx-heating-stats.json`, `knx-finetune-*`, `cooling-timers.json`, `vallox-temp-timers.json`, `knx-temp-log-YYYY-MM-DD.jsonl`) |
| `--bind` | `HTTP_BIND` | `0.0.0.0` | HTTP server bind address |
| `--port`, `--http-port` | `HTTP_PORT` | `80` | HTTP web UI port |
| `--poll-seconds` | `KNX_POLL_SECONDS` | `300` | BAOS REST background refresh interval |
| `--vallox-host` | `VALLOX_HOST` | `192.168.0.193` | Vallox 096 MV L IP address |
| `--vallox-port` | `VALLOX_PORT` | `80` | Vallox WebSocket port |
| `--vallox-poll-seconds` | `VALLOX_POLL_SECONDS` | `60` | Vallox `READ_TABLES` poll interval (minimum 20s) |
| `--shelly-url` | `SHELLY_PLUG_URL` | `http://192.168.0.190` | Shelly Plug S Gen3 base URL for Fireplace supervision |
| `--co2-i2c-bus` | `CO2_I2C_BUS` | `1` | Sensirion SCD30 Linux I²C bus number (`/dev/i2c-<num>`) |
| `--co2-poll-seconds` | `CO2_POLL_SECONDS` | `60` | SCD30 CO₂ poll interval in seconds (minimum 20s) |
| `--demo` | `KNX_DEMO` | `false` | Simulated KNX bus, BAOS gateway, Vallox, Shelly Plug, SCD30 CO₂, and Open-Meteo weather |

## Deploy on Raspberry Pi 3 B

1. Install Java 21 on the Pi (Raspberry Pi OS Bookworm / Debian 12+):
   ```bash
   sudo apt update && sudo apt install -y openjdk-21-jre-headless
   ```
2. Copy the JAR and `secret.json` to the Pi:
   ```bash
   ssh valdo@<pi-ip> "sudo mkdir -p /opt/knx-control && sudo chown valdo:valdo /opt/knx-control"
   scp target/knx-control.jar secret.json valdo@<pi-ip>:/opt/knx-control/
   ssh valdo@<pi-ip> "chmod 600 /opt/knx-control/secret.json"
   ```
3. Install and enable the `systemd` service (`deploy/knx-control.service`), which runs with `TZ=Europe/Tallinn`, `MALLOC_ARENA_MAX=2`, `MemoryMax=192M`, keeps `/opt/knx-control` read-only (`ProtectSystem=strict`), and persists state under `/var/lib/knx-control/` (`StateDirectory=knx-control`). If using the SCD30 CO₂ sensor, ensure `python3` is installed and the service user (`valdo`) is in the `i2c` group with `/dev/i2c-1` enabled (`dtparam=i2c_arm=on,i2c_arm_baudrate=10000` in `/boot/firmware/config.txt`):
   ```bash
   scp deploy/knx-control.service valdo@<pi-ip>:/tmp/
   ssh valdo@<pi-ip> "sudo mv /tmp/knx-control.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now knx-control"
   ```
4. Check status/logs:
   ```bash
   sudo systemctl status knx-control
   journalctl -u knx-control -f
   ```
