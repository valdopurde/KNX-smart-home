#!/usr/bin/env python3
"""Read-only inspector for Vallox 096 MV L via WebSocket READ_TABLES (ws://192.168.0.193:80/)."""

from __future__ import annotations

import argparse
import base64
import json
import os
import socket
import struct


DEFAULT_HOST = "192.168.0.193"
DEFAULT_PORT = 80

READ_TABLES_WORD_COUNT = 705
READ_TABLES_BYTE_LEN = READ_TABLES_WORD_COUNT * 2

# Contiguous table blocks: (start_exclusive, end_inclusive, base_offset)
TABLE_BLOCKS: tuple[tuple[int, int, int], ...] = (
    (0, 35, 0),
    (256, 282, 36),
    (4352, 4394, 63),
    (4608, 4632, 106),
    (4848, 4854, 131),
    (4864, 4870, 138),
    (5120, 5126, 145),
    (8192, 8221, 152),
    (20480, 20555, 182),
    (21760, 21782, 258),
    (32768, 32783, 281),
    (36864, 37063, 297),
    (40960, 41128, 497),
)

STATE_NAMES = {0: "Home", 1: "Away"}
CELL_STATE_NAMES = {
    0: "Heat recovery",
    1: "Cool recovery",
    2: "Bypass",
    3: "Defrosting",
}
DI_MODE_NAMES = {
    0: "None",
    1: "Boost",
    2: "Home / Away switch",
    8: "Programmable input (EXTRA)",
}


def calculate_offset(addr: int) -> int:
    """Map a Vallox Modbus-style register address to its index in the 705-word buffer."""
    for start, end, base in TABLE_BLOCKS:
        if start < addr <= end:
            return (addr - start) + base
    raise KeyError(f"Unsupported Vallox register address: {addr}")


def ck_to_c(raw: int) -> float:
    """Convert centi-Kelvin uint16 to Celsius."""
    return round((raw / 100.0) - 273.15, 2)


def decode_sw_version(words: tuple[int, ...]) -> str:
    """Decode A_CYC_APPL_SW_VERSION_1..9 (registers 2..10, byte-swapped, leading zeros dropped)."""
    parts = [((words[calculate_offset(r)] & 0xFF) << 8) | (words[calculate_offset(r)] >> 8) for r in range(2, 11)]
    while len(parts) > 1 and parts[0] == 0:
        parts.pop(0)
    return ".".join(str(p) for p in parts)


def _recv_exact(sock: socket.socket, length: int, prebuf: bytearray | None = None) -> bytes:
    buf = bytearray()
    if prebuf:
        take = min(length, len(prebuf))
        buf.extend(prebuf[:take])
        del prebuf[:take]
    while len(buf) < length:
        chunk = sock.recv(length - len(buf))
        if not chunk:
            raise EOFError(f"Unexpected EOF from Vallox after {len(buf)}/{length} bytes")
        buf.extend(chunk)
    return bytes(buf)


def _send_masked_frame(sock: socket.socket, opcode: int, payload: bytes) -> None:
    mask = os.urandom(4)
    masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
    length = len(payload)
    if length <= 125:
        header = bytes([0x80 | (opcode & 0x0F), 0x80 | length])
    else:
        header = bytes([0x80 | (opcode & 0x0F), 0x80 | 126]) + struct.pack(">H", length)
    sock.sendall(header + mask + masked)


def ws_exchange(host: str, port: int, req_payload: bytes, timeout: float = 5.0) -> bytes:
    """Open a single WebSocket connection, send one binary frame, read the reply, and close cleanly."""
    ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
    host_hdr = host if port == 80 else f"{host}:{port}"
    handshake = (
        "GET / HTTP/1.1\r\n"
        f"Host: {host_hdr}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {ws_key}\r\n"
        "Sec-WebSocket-Version: 13\r\n\r\n"
    ).encode("ascii")

    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(handshake)

        resp_hdr = bytearray()
        while b"\r\n\r\n" not in resp_hdr:
            chunk = sock.recv(1024)
            if not chunk:
                raise EOFError("Vallox closed socket during WebSocket handshake")
            resp_hdr.extend(chunk)
            if len(resp_hdr) > 8192:
                raise RuntimeError("Vallox HTTP handshake header too large")

        hdr_end = resp_hdr.index(b"\r\n\r\n") + 4
        prebuf = bytearray(resp_hdr[hdr_end:])
        status_line = resp_hdr[:hdr_end].split(b"\r\n", 1)[0].decode("ascii", errors="replace")
        if " 101 " not in status_line:
            raise RuntimeError(f"WebSocket upgrade failed: {status_line}")

        _send_masked_frame(sock, 0x02, req_payload)

        message = bytearray()
        collecting = False
        while True:
            b0, b1 = _recv_exact(sock, 2, prebuf)
            fin = bool(b0 & 0x80)
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            plen = b1 & 0x7F
            if plen == 126:
                plen = struct.unpack(">H", _recv_exact(sock, 2, prebuf))[0]
            elif plen == 127:
                plen = struct.unpack(">Q", _recv_exact(sock, 8, prebuf))[0]

            mask_key = _recv_exact(sock, 4, prebuf) if masked else None
            payload = _recv_exact(sock, plen, prebuf)
            if mask_key is not None:
                payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))

            if opcode == 0x08:
                raise EOFError("Vallox closed WebSocket before sending reply")
            if opcode == 0x09:  # Ping -> Pong
                _send_masked_frame(sock, 0x0A, payload)
                continue
            if opcode == 0x0A:  # Pong -> ignore
                continue
            if opcode == 0x02 or (opcode == 0x00 and collecting):
                collecting = True
                message.extend(payload)
                if fin:
                    break
            else:
                raise RuntimeError(f"Unexpected WebSocket opcode from Vallox: 0x{opcode:x}")

        try:
            _send_masked_frame(sock, 0x08, b"")
        except OSError:
            pass

    return bytes(message)


def read_tables(host: str, port: int, timeout: float = 5.0) -> tuple[int, ...]:
    """Perform a single read-only WS_WEB_UI_COMMAND_READ_TABLES exchange and close cleanly."""
    # WS_WEB_UI_COMMAND_READ_TABLES: little-endian uint16 words [3, 246, 0, 249]
    req_payload = struct.pack("<4H", 3, 246, 0, 249)
    message = ws_exchange(host, port, req_payload, timeout=timeout)
    if len(message) < READ_TABLES_BYTE_LEN:
        raise RuntimeError(f"Expected {READ_TABLES_BYTE_LEN} bytes, got {len(message)}")
    return struct.unpack(f">{READ_TABLES_WORD_COUNT}H", message[:READ_TABLES_BYTE_LEN])


def build_summary(words: tuple[int, ...], extra_addrs: list[int]) -> dict:
    def reg(a: int) -> int:
        return words[calculate_offset(a)]

    state_raw = reg(4609)
    cell_raw = reg(4616)
    di1_raw = reg(20518)
    di2_raw = reg(20519)

    summary: dict = {
        "sw_version": decode_sw_version(words),
        "state": {
            "base_profile": STATE_NAMES.get(state_raw, f"Unknown ({state_raw})"),
            "base_state_raw": state_raw,
            "cell_state": CELL_STATE_NAMES.get(cell_raw, f"Unknown ({cell_raw})"),
            "cell_state_raw": cell_raw,
            "boost_timer_min": reg(4612),
            "fireplace_timer_min": reg(4613),
            "extra_timer_min": reg(4614),
        },
        "airflow_and_sensors": {
            "fan_speed_pct": reg(4353),
            "extract_fan_rpm": reg(4361),
            "supply_fan_rpm": reg(4362),
            "rh_pct": reg(4363),
            "co2_ppm": reg(4364),
        },
        "temperatures_c": {
            "outdoor_air": ck_to_c(reg(4356)),
            "supply_cell_air": ck_to_c(reg(4357)),
            "supply_air": ck_to_c(reg(4358)),
            "extract_air": ck_to_c(reg(4354)),
            "exhaust_air": ck_to_c(reg(4355)),
        },
        "profiles": {
            "home": {"fan_pct": reg(20507), "target_temp_c": ck_to_c(reg(20508))},
            "away": {"fan_pct": reg(20501), "target_temp_c": ck_to_c(reg(20502))},
            "boost": {"fan_pct": reg(20513), "target_temp_c": ck_to_c(reg(20514))},
            "extra": {
                "extract_fan_pct": reg(20494),
                "supply_fan_pct": reg(20495),
                "target_temp_c": ck_to_c(reg(20493)),
                "configured_duration_min": reg(20496),
                "timer_enabled": bool(reg(21772)),
            },
        },
        "digital_inputs": {
            "di1_mode": f"{di1_raw} ({DI_MODE_NAMES.get(di1_raw, 'Other')})",
            "di2_mode": f"{di2_raw} ({DI_MODE_NAMES.get(di2_raw, 'Other')})",
        },
    }
    if extra_addrs:
        summary["queried_registers"] = {
            str(a): {"offset": calculate_offset(a), "raw": reg(a), "as_temp_c": ck_to_c(reg(a))}
            for a in extra_addrs
        }
    return summary


def _fmt_timer(val: int) -> str:
    return "indefinite" if val == 65535 else str(val)


def print_human(host: str, port: int, summary: dict) -> None:
    st = summary["state"]
    af = summary["airflow_and_sensors"]
    tm = summary["temperatures_c"]
    pr = summary["profiles"]
    di = summary["digital_inputs"]

    print(f"Vallox 096 MV L ({host}:{port}) — SW {summary['sw_version']}")
    print(f"  Base Profile : {st['base_profile']} (raw={st['base_state_raw']}) | Cell: {st['cell_state']} (raw={st['cell_state_raw']})")
    print(
        f"  Timers (min) : Extra={_fmt_timer(st['extra_timer_min'])}, Boost={_fmt_timer(st['boost_timer_min'])}, "
        f"Fireplace={_fmt_timer(st['fireplace_timer_min'])}"
    )
    print(
        f"  Fans & Air   : Speed={af['fan_speed_pct']}% "
        f"(Supply={af['supply_fan_rpm']} RPM, Extract={af['extract_fan_rpm']} RPM) | "
        f"RH={af['rh_pct']}% | CO2={af['co2_ppm']} ppm"
    )
    print("\nTemperatures:")
    print(f"  Outdoor [4356] : {tm['outdoor_air']:>5.2f} °C")
    print(f"  Cell    [4357] : {tm['supply_cell_air']:>5.2f} °C")
    print(f"  Supply  [4358] : {tm['supply_air']:>5.2f} °C")
    print(f"  Extract [4354] : {tm['extract_air']:>5.2f} °C")
    print(f"  Exhaust [4355] : {tm['exhaust_air']:>5.2f} °C")

    print("\nConfigured Profiles & Inputs:")
    print(f"  Home  [20507/20508] : {pr['home']['fan_pct']}% @ {pr['home']['target_temp_c']:.1f} °C")
    print(f"  Away  [20501/20502] : {pr['away']['fan_pct']}% @ {pr['away']['target_temp_c']:.1f} °C")
    print(f"  Boost [20513/20514] : {pr['boost']['fan_pct']}% @ {pr['boost']['target_temp_c']:.1f} °C")
    ex = pr["extra"]
    print(
        f"  Extra [20493..496]  : {ex['supply_fan_pct']}%/{ex['extract_fan_pct']}% @ {ex['target_temp_c']:.1f} °C "
        f"(default={ex['configured_duration_min']} min, timer_enabled={ex['timer_enabled']})"
    )
    print(f"  Digital Inputs      : DI1={di['di1_mode']} | DI2={di['di2_mode']}")

    if "queried_registers" in summary:
        print("\nQueried Registers:")
        for addr, info in summary["queried_registers"].items():
            print(f"  [{addr:>5}] (idx={info['offset']:>3}) = {info['raw']} ({info['as_temp_c']:.2f} °C if temp)")


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Read-only Vallox 096 MV L inspector over WebSocket READ_TABLES."
    )
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Vallox IP (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Vallox WS port (default: {DEFAULT_PORT})")
    parser.add_argument("--json", action="store_true", help="Output decoded registers as JSON")
    parser.add_argument("--addr", type=int, nargs="*", default=[], help="Additional register addresses to inspect")
    args = parser.parse_args()

    words = read_tables(args.host, args.port)
    summary = build_summary(words, args.addr)
    if args.json:
        print(json.dumps(summary, indent=2))
    else:
        print_human(args.host, args.port, summary)


if __name__ == "__main__":
    main()
