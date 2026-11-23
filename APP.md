# KNX Apartment Control (Java 21)

A lightweight, zero-runtime-dependency Java 21 web application designed for a **Raspberry Pi 3 B** on the same LAN as the Weinzierl **KNX IP BAOS 777** (`192.168.0.18`).

## Architecture

- **Zero external runtime dependencies** — uses only the Java 21 standard library (`jdk.httpserver`, `java.net.http`, `DatagramSocket`, virtual threads). Single ~60 KB JAR, ~35–50 MB RAM on Raspberry Pi 3 B.
- **Hybrid KNX communication** (covering all 18 group addresses in `Readme.md`):
  - **BAOS 777 REST API** (`http://192.168.0.18/rest/`, authenticated with `secret.json`) — reads/writes the 10 ETS-configured datapoints (air temperatures, setpoints, Ventilation `5/0/3`, Comfort mode `5/0/2`), device status, and configured BAOS cron timers.
  - **KNXnet/IP Tunnelling** (`192.168.0.18:3671`, UDP) — real-time bus listener + active reads/writes for bus-only group addresses (per-room Away/Home `5/1/5`, `5/2/3`, `5/3/3`; Bathroom floor temperature `5/1/6`; heating demand/valve states `5/1/8`, `5/2/0`, `5/3/0`; setpoint mirror `5/1/0`; status flags `5/0/1`, `5/1/1`), plus automatic fallback if BAOS REST is unavailable.
- **Live Web UI** — offline-ready HTML/CSS/JS with Server-Sent Events (`/api/events`) for instant updates whenever a wall controller, floor sensor, or heating valve changes.

## Build

Requires JDK 21+ and Maven:

```bash
mvn clean package
```

Produces `target/knx-control.jar` compiled with `--release 21`.

## Run Locally

### Live mode (on the apartment network with `secret.json` in current directory)

```bash
java -Xms16m -Xmx64m -XX:+UseSerialGC -jar target/knx-control.jar
```

Open `http://localhost:8080` (or `http://<raspberry-pi-ip>:8080` from any phone/laptop on the LAN).

### Demo / Simulation mode (test UI without connecting to BAOS 777)

```bash
java -jar target/knx-control.jar --demo --port 8080
```

## CLI Options & Environment Variables

| Flag | Env Var | Default | Description |
|---|---|---|---|
| `--host` | `KNX_HOST` | `192.168.0.18` | BAOS 777 IP address |
| `--knx-port` | `KNX_TUNNEL_PORT` | `3671` | KNXnet/IP Tunnelling UDP port |
| `--baos-url` | `KNX_BAOS_URL` | `http://<host>` | BAOS 777 REST base URL |
| `--secret` | `KNX_SECRET_FILE` | `./secret.json` | Credentials JSON (`username`, `password`) |
| `--bind` | `HTTP_BIND` | `0.0.0.0` | HTTP server bind address |
| `--port` | `HTTP_PORT` | `8080` | HTTP web UI port |
| `--poll-seconds` | `KNX_POLL_SECONDS` | `300` | BAOS REST background refresh interval |
| `--demo` | `KNX_DEMO` | `false` | Simulated KNX bus & BAOS gateway |

## Deploy on Raspberry Pi 3 B

1. Install Java 21 on the Pi (Raspberry Pi OS Bookworm / Debian 12+):
   ```bash
   sudo apt update && sudo apt install -y openjdk-21-jre-headless
   ```
2. Copy the JAR and `secret.json` to the Pi:
   ```bash
   ssh pi@<pi-ip> "sudo mkdir -p /opt/knx-control && sudo chown pi:pi /opt/knx-control"
   scp target/knx-control.jar secret.json pi@<pi-ip>:/opt/knx-control/
   ssh pi@<pi-ip> "chmod 600 /opt/knx-control/secret.json"
   ```
3. Install and enable the `systemd` service (`deploy/knx-control.service`):
   ```bash
   scp deploy/knx-control.service pi@<pi-ip>:/tmp/
   ssh pi@<pi-ip> "sudo mv /tmp/knx-control.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now knx-control"
   ```
4. Check status/logs:
   ```bash
   sudo systemctl status knx-control
   journalctl -u knx-control -f
   ```
