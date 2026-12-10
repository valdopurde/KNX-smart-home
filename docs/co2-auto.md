# Planned: Automatic CO₂ Mode Control (SCD30)

Planned automatic ventilation mode control (**`Away ↔ Home ↔ Boost`**) driven by a Living Room **Sensirion SCD30** sensor connected to the Raspberry Pi 3 B, tuned for the **`55 m²` × `2.7 m` (`148.5 m³`)** apartment volume. Rather than modifying `20xxx` fan `%` settings, Auto CO₂ switches strictly between existing Vallox profiles using RAM registers — resulting in **zero Vallox flash/EEPROM wear**.

> **Already implemented:** Manual **Boost** mode (`25 min`, extendable by `+15 min` up to `59 min`), the Ventilation card's Boost state/button, and the Settings tab **Boost Mode** card (`20513` fan `%`, `20514` supply air target temp `°C`) are already shipped.

## Sensor & Transport

- **Hardware & Placement:** Bare **Sensirion SCD30** 7-pin module (`2886672` / `U-1416976`), placed on the living room wall opposite the supply vents (~2–4 min natural room mixing lag), spaced away from Pi CPU heat with the top white membrane unobstructed.
- **Wiring (SCD30 → Raspberry Pi 3 B 40-pin header):**
  - `1: VIN` → **Pin 1 (`3.3V`)** *(verified working on 3.3 V; `5V` Pin 2 is also safe on the bare module if `SEL` is `GND`/floating and `RDY`/`PWM` are unconnected, since SCD30 I²C pins pull up internally to 3 V)*
  - `2: GND` → **Pin 6 (`GND`)**
  - `3: TX/SCL` → **Pin 5 (`GPIO 3 / SCL1`)**
  - `4: RX/SDA` → **Pin 3 (`GPIO 2 / SDA1`)** *(note the `SCL`/`SDA` order flips between SCD30 pins 3–4 and Pi pins 3/5)*
  - `5: RDY`, `6: PWM` → unconnected
  - `7: SEL` → **Pin 9 (`GND`)** (or floating) for I²C mode
  - **Pull-ups & Soldering:** No external pull-ups needed on `GPIO 2/3` (Pi 3 B has onboard 1.8 kΩ pull-ups to 3.3 V; SCD30 has internal 45 kΩ pull-ups to 3 V). Solder joints must wet both the pin and copper ring—because SCD30 pulls `SCL`/`SDA` to ~3 V internally, a cold joint can pass idle voltage checks while failing I²C; verify `< 2 Ω` continuity (power off) from Pi pins 3/5/6 to the SCD30 PCB pads.
- **Raspberry Pi 3 B I²C Configuration:**
  - **Primary (verified):** Broadcom hardware I²C (`/dev/i2c-1`) slowed to **10 kHz** in `/boot/firmware/config.txt` (or `/boot/config.txt` on older OS) to accommodate SCD30 clock stretching (up to ~30 ms normal, ~150 ms during calibration):
    ```ini
    dtparam=i2c_arm=on,i2c_arm_baudrate=10000
    ```
  - **Fallback (if transient clock-stretch `OSError`s occur):** Comment out `dtparam=i2c_arm=...` and switch to software bit-banged I²C (`dtoverlay=i2c-gpio,bus=3,i2c_gpio_sda=2,i2c_gpio_scl=3,i2c_gpio_delay_us=10`), which moves the sensor to `/dev/i2c-3`.
- **Verification Commands:**
  - `pinctrl get 2,3` (confirm `GPIO2 = SDA1`, `GPIO3 = SCL1`, both `hi`)
  - `i2cdetect -y -r 1` (**`-r` is required**: default quick-write probing misses SCD30 at `0x61`, whereas `-r` shows `61`)
  - `i2ctransfer -y 1 w2@0x61 0xd1 0x00 && i2ctransfer -y 1 r3@0x61` (reads firmware version + CRC)
- **Python Driver & Bridge Notes:**
  - Tested with `scd30-i2c` (install via `pip3 install --user --break-system-packages scd30-i2c` if `python3 -m venv` stalls in `ensurepip` on the Pi 3 B).
  - Discard the initial `0.0 ppm` sample right after `start_periodic_measurement()` and wrap `get_data_ready()` / `read_measurement()` in `try/except OSError` to ride out rare clock-stretch glitches.
  - **Sampling & Calibration:** **20-second** measurement interval on SCD30 (reduces IR lamp self-heating and extends sensor life); verify whether Automatic Self-Calibration (ASC) gets regular ~400 ppm baseline exposure or use manual Forced Recalibration (FRC).
  - **Bridge:** Java app **polls** a lightweight local Python I²C bridge script (or Linux `scd30_i2c` IIO sysfs if enabled on Pi OS) to keep the Java app zero-dependency and portable.

## Vallox Mode Switching (RAM-Only, Zero Flash Wear)

- **Away:** `A_CYC_BOOST_TIMER = 0` (`4612`), `A_CYC_STATE = 1` (`4609`).
- **Home:** `A_CYC_BOOST_TIMER = 0` (`4612`), `A_CYC_STATE = 0` (`4609`).
- **Boost:** `A_CYC_STATE = 0` (`4609`), `A_CYC_BOOST_TIMER = 25` min (`4612`), renewed when `≤ 5 min` remain while still needed. Using a finite timer (rather than `65535` indefinite) guarantees Vallox safely drops back to **Home** if the Pi crashes or the sensor disconnects.
- **KNX `5/0/3` Relationship:** KNX `5/0/3` (Digital Input 1) only supports `Home` / `Away` (cannot trigger `Boost`). Auto CO₂ drives `Away ↔ Home ↔ Boost` directly via Vallox RAM registers (`4609` / `4612`) without wearing out KNX relays (verify on the live unit that DI1 is edge-triggered so `4609` holds cleanly).

## 3-State Control Algorithm (Target ppm + Trend + Hysteresis)

- **Smoothing & Trend:** EMA-smoothed CO₂ (`co2Smooth`) paired with a **4–6 minute** rise-only slope (`dCO2/dt`, ignoring noise `< 2 ppm/min`) to compute effective upward demand `co2Eff = co2Smooth + k_d * max(0, slope - noise)`. Catches sudden occupancy jumps (2 people arriving / 3 guests joining) early, with zero integral windup when summer windows are open.
- **Thresholds (anchored to configurable `targetPpm`, e.g. `650–750 ppm`):**
  - **`Away → Home`:** `co2Eff ≥ targetPpm - 100` **or** rapid rise (`slope ≥ +6 ppm/min` above baseline) — evaluated every **2 min** for fast response.
  - **`Home → Boost`:** `co2Eff ≥ targetPpm + 100` **or** steep rise (`slope ≥ +12 ppm/min` above ~`600 ppm`) — evaluated every **2 min**.
  - **`Boost → Home`:** `co2Smooth ≤ targetPpm` **and** `slope ≤ 0`, after a minimum **10–15 min** Boost dwell time.
  - **`Home → Away`:** `co2Smooth ≤ targetPpm - 170` **and** `slope ≤ +1 ppm/min`, after a minimum **15–20 min** Home dwell time (naturally settles in **Away** when empty or when summer windows are open).

## Night Mode, Priority & Failsafes

- **Night Floor (`23:00–09:30`):** Hardcoded minimum profile of **`Home`** overnight (never steps down to `Away`) so the bedroom stays ventilated while the single living-room sensor sees low CO₂; may still promote to `Boost` if living-room CO₂ exceeds target.
- **Mode Priority:** `Fireplace > Cooling > CO₂ Auto`. Pauses completely whenever **Fireplace** or **Cooling** is active, and waits a brief settle window after they end before resuming.
- **Manual Override:** Manually selecting **Home / Away / Boost** (or a KNX `5/0/3` change) pauses Auto CO₂ for a grace period (or until re-enabled) so automation never fights user actions.
- **Stale / Faulty Sensor Fallback:** If SCD30 readings are missing, `0`, or stale (`> 5–10 min`), stop renewing Boost, fall back to **`Home`**, and mark the sensor Offline in **Info**.

## Remaining UI, Settings, Chart & Rollout Work

- **Settings Tab:** Add a **CO₂ Auto** card (`Enabled` toggle and `Target ppm`), alongside the existing **Boost Mode** card (`20513` / `20514`).
- **Dashboard & Info:** Display live `CO₂ (ppm)` on the Ventilation card; show live CO₂, slope, and controller state (`Away` / `Home` / `Boost` / `Paused`) in **Info**.
- **Temperatures Chart:** Log `co2Ppm` in the 10-minute rolling 7-day `knx-temp-log.json` and plot **`CO₂`** as a toggleable series on the **Temperatures** chart.
- **Shadow Mode First:** Log live CO₂ and computed target mode to the 7-day chart before enabling live Vallox mode switching to validate `targetPpm`, hysteresis bands, and room mixing lag.
