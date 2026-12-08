# Planned: Automatic CO₂ Mode Control (SCD30)

Planned automatic ventilation mode control (**`Away ↔ Home ↔ Boost`**) driven by a Living Room **Sensirion SCD30** sensor connected to the Raspberry Pi 3 B, tuned for the **`55 m²` × `2.7 m` (`148.5 m³`)** apartment volume. Rather than modifying `20xxx` fan `%` settings, Auto CO₂ switches strictly between existing Vallox profiles using RAM registers — resulting in **zero Vallox flash/EEPROM wear**.

> **Already implemented:** Manual **Boost** mode (`25 min`, extendable by `+15 min` up to `59 min`), the Ventilation card's Boost state/button, and the Settings tab **Boost Mode** card (`20513` fan `%`, `20514` supply air target temp `°C`) are already shipped.

## Sensor & Transport

- **Placement:** Living room wall opposite the supply vents (~2–4 min natural room mixing lag).
- **Raspberry Pi 3 B I²C:** Use software bit-banged I²C (`dtoverlay=i2c-gpio,bus=3,i2c_gpio_sda=2,i2c_gpio_scl=3,i2c_gpio_delay_us=5`) to avoid the Pi 3 B hardware I²C clock-stretching bug.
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
