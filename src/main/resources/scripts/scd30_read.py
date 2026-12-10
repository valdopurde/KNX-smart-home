#!/usr/bin/env python3
"""
Zero-dependency Sensirion SCD30 I2C reader for Raspberry Pi Linux (/dev/i2c-*).

Uses only the Python 3 standard library (fcntl/os/struct) so it works inside
hardened systemd units (e.g. ProtectHome=true) without external pip packages.
Outputs a single JSON line: {"co2Ppm": 612.4, "tempC": 22.15, "rhPct": 44.3}
"""

import argparse
import fcntl
import json
import math
import os
import struct
import sys
import time

I2C_SLAVE = 0x0703
SCD30_ADDR = 0x61

CMD_START_PERIODIC = 0x0010
CMD_GET_DATA_READY = 0x0202
CMD_READ_MEASUREMENT = 0x0300
CMD_SET_INTERVAL = 0x4600

MIN_VALID_CO2_PPM = 250.0
MAX_VALID_CO2_PPM = 10000.0


def crc8(data: bytes) -> int:
    crc = 0xFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            if crc & 0x80:
                crc = ((crc << 1) ^ 0x31) & 0xFF
            else:
                crc = (crc << 1) & 0xFF
    return crc


def build_command(cmd: int, arg=None) -> bytes:
    buf = struct.pack(">H", cmd)
    if arg is not None:
        arg_bytes = struct.pack(">H", arg)
        buf += arg_bytes + bytes([crc8(arg_bytes)])
    return buf


def decode_words(raw: bytes, num_words: int):
    expected = num_words * 3
    if len(raw) != expected:
        raise OSError(f"Short I2C read: expected {expected} bytes, got {len(raw)}")
    words = []
    for i in range(num_words):
        chunk = raw[i * 3 : i * 3 + 2]
        checksum = raw[i * 3 + 2]
        if crc8(chunk) != checksum:
            raise OSError(f"SCD30 CRC mismatch at word {i}")
        words.append(chunk)
    return words


def decode_measurement(raw: bytes):
    words = decode_words(raw, 6)
    co2 = struct.unpack(">f", words[0] + words[1])[0]
    temp = struct.unpack(">f", words[2] + words[3])[0]
    rh = struct.unpack(">f", words[4] + words[5])[0]
    return co2, temp, rh


def is_valid_co2(co2: float) -> bool:
    return math.isfinite(co2) and MIN_VALID_CO2_PPM <= co2 <= MAX_VALID_CO2_PPM


class Scd30I2c:
    def __init__(self, bus: int, addr: int = SCD30_ADDR):
        self.device_path = f"/dev/i2c-{bus}"
        self.fd = os.open(self.device_path, os.O_RDWR)
        try:
            fcntl.ioctl(self.fd, I2C_SLAVE, addr)
        except BaseException:
            os.close(self.fd)
            raise

    def close(self):
        if self.fd >= 0:
            os.close(self.fd)
            self.fd = -1

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()

    def _write(self, payload: bytes):
        written = os.write(self.fd, payload)
        if written != len(payload):
            raise OSError(f"Short I2C write: expected {len(payload)}, wrote {written}")

    def _read_words(self, cmd: int, num_words: int):
        # SCD30 requires separate write and read transactions with >=3 ms pause in between.
        self._write(build_command(cmd))
        time.sleep(0.005)
        raw = os.read(self.fd, num_words * 3)
        return decode_words(raw, num_words)

    def set_measurement_interval(self, seconds: int):
        clamped = max(2, min(1800, int(seconds)))
        self._write(build_command(CMD_SET_INTERVAL, clamped))
        time.sleep(0.02)

    def start_periodic_measurement(self, pressure_mbar: int = 0):
        clamped = max(0, min(1400, int(pressure_mbar)))
        self._write(build_command(CMD_START_PERIODIC, clamped))
        time.sleep(0.02)

    def get_data_ready(self) -> bool:
        words = self._read_words(CMD_GET_DATA_READY, 1)
        return struct.unpack(">H", words[0])[0] == 1

    def read_measurement(self):
        self._write(build_command(CMD_READ_MEASUREMENT))
        time.sleep(0.005)
        raw = os.read(self.fd, 18)
        return decode_measurement(raw)


def retry_i2c(fn, attempts: int = 4, delay_sec: float = 0.15):
    last_err = None
    for attempt in range(attempts):
        try:
            return fn()
        except OSError as err:
            last_err = err
            if attempt + 1 < attempts:
                time.sleep(delay_sec)
    raise last_err


def read_sample(bus: int, interval: int, init_sensor: bool, timeout_sec: float):
    deadline = time.monotonic() + timeout_sec
    restarted = False
    last_error = None

    with Scd30I2c(bus) as dev:
        if init_sensor:
            retry_i2c(lambda: dev.set_measurement_interval(interval))
            retry_i2c(lambda: dev.start_periodic_measurement(0))
            restarted = True

        restart_after = time.monotonic() + max(interval + 15, 20)
        poll_sleep = 1.0 if interval >= 60 else 0.5

        while time.monotonic() < deadline:
            try:
                if dev.get_data_ready():
                    co2, temp, rh = dev.read_measurement()
                    if is_valid_co2(co2):
                        return {
                            "co2Ppm": round(co2, 1),
                            "tempC": round(temp, 2) if math.isfinite(temp) else None,
                            "rhPct": round(rh, 1) if math.isfinite(rh) else None,
                        }
                    # Discard initial 0.0 ppm / warm-up sample after start_periodic_measurement().
                    last_error = f"Discarded invalid CO2 reading: {co2:.1f} ppm"
            except OSError as err:
                last_error = str(err)

            if not restarted and time.monotonic() >= restart_after:
                try:
                    retry_i2c(lambda: dev.set_measurement_interval(interval))
                    retry_i2c(lambda: dev.start_periodic_measurement(0))
                    restarted = True
                except OSError as err:
                    last_error = str(err)

            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            time.sleep(min(poll_sleep, remaining))

    detail = f" ({last_error})" if last_error else ""
    raise TimeoutError(f"Timed out waiting for valid SCD30 measurement on /dev/i2c-{bus}{detail}")


def main():
    parser = argparse.ArgumentParser(description="Read a single CO2 measurement from Sensirion SCD30 over I2C")
    parser.add_argument("--bus", type=int, default=1, help="Linux I2C bus number (default: 1)")
    parser.add_argument("--interval", type=int, default=300, help="SCD30 measurement interval in seconds (default: 300)")
    parser.add_argument("--init", action="store_true", help="Configure measurement interval and start periodic measurement")
    parser.add_argument("--timeout", type=float, default=None, help="Maximum seconds to wait for a valid reading")
    args = parser.parse_args()

    interval = max(2, min(1800, args.interval))
    timeout = args.timeout if args.timeout is not None else float(max(interval * 2 + 20, 45))

    try:
        reading = read_sample(args.bus, interval, args.init, timeout)
    except Exception as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)

    print(json.dumps(reading, separators=(",", ":")))


if __name__ == "__main__":
    main()
