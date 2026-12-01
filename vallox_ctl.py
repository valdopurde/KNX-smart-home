#!/usr/bin/env python3
"""CLI control & diagnostics tool for Vallox 096 MV L (ws://192.168.0.193:80/).

Supports reading status/profiles/faults and triggering temporary RAM overrides
(Cooling/Extra, Boost, Fireplace, Home/Away) without unnecessary flash wear.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import socket
import struct
import sys

from inspect_vallox import (
    CELL_STATE_NAMES,
    DEFAULT_HOST,
    DEFAULT_PORT,
    DI_MODE_NAMES,
    STATE_NAMES,
    _recv_exact,
    _send_masked_frame,
    build_summary,
    calculate_offset,
    ck_to_c,
    print_human,
    read_tables,
)

CMD_WRITE_DATA = 249
REPLY_ACK = 245
REPLY_DATA_SEND = 248

ERROR_NAMES = {
    251: "Invalid checksum",
    252: "Invalid command",
    253: "Address out of bounds",
    254: "Invalid payload length",
    255: "Generic protocol error",
}

# Runtime RAM state registers (flash-safe)
A_CYC_STATE = 4609            # 0 = Home, 1 = Away
A_CYC_BOOST_TIMER = 4612      # minutes (0 = off)
A_CYC_FIREPLACE_TIMER = 4613  # minutes (0 = off)
A_CYC_EXTRA_TIMER = 4614      # minutes (0 = off)

# Persistent EXTRA settings registers (EEPROM/flash — write only when reconfiguring)
A_CYC_EXTRA_AIR_TEMP_TARGET = 20493
A_CYC_EXTRA_EXTR_FAN = 20494
A_CYC_EXTRA_SUPP_FAN = 20495
A_CYC_EXTRA_TIME = 20496
A_CYC_EXTRA_TIMER_ENABLED = 21772


def c_to_ck(celsius: float) -> int:
    """Convert Celsius to centi-Kelvin uint16."""
    return int(round((celsius + 273.15) * 100.0))


def encode_write_request(pairs: list[tuple[int, int]]) -> bytes:
    """Build little-endian WS_WEB_UI_COMMAND_WRITE_DATA (249) payload."""
    if not pairs:
        raise ValueError("At least one (address, value) pair is required")
    words = [2 + 2 * len(pairs), CMD_WRITE_DATA]
    for addr, val in pairs:
        words.append(addr & 0xFFFF)
        words.append(val & 0xFFFF)
    checksum = sum(words) & 0xFFFF
    words.append(checksum)
    return struct.pack(f"<{len(words)}H", *words)


def verify_write_reply(reply: bytes) -> int:
    """Validate short control reply (ACK 245 / DATA_SEND_REPLY 248 vs error 251..255)."""
    if not reply or len(reply) % 2 != 0:
        raise RuntimeError(f"Unexpected Vallox write reply length: {len(reply)} bytes")
    n = len(reply) // 2
    if n < 2:
        return REPLY_ACK
    be = struct.unpack(f">{n}H", reply)
    le = struct.unpack(f"<{n}H", reply)
    if be[0] == n - 1 and (sum(be[:-1]) & 0xFFFF) == be[-1]:
        words = be
    elif le[0] == n - 1 and (sum(le[:-1]) & 0xFFFF) == le[-1]:
        words = le
    else:
        words = be
    code = words[1]
    if 251 <= code <= 255:
        raise RuntimeError(f"Vallox rejected write (code {code}: {ERROR_NAMES.get(code, 'Error')})")
    return code


def write_registers(host: str, port: int, pairs: list[tuple[int, int]], timeout: float = 5.0) -> int:
    """Open single WebSocket connection, send WRITE_DATA, verify ACK, and close cleanly."""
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

    req_payload = encode_write_request(pairs)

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
        status_line = resp_hdr.split(b"\r\n", 1)[0].decode("ascii", errors="replace")
        if " 101 " not in status_line:
            raise RuntimeError(f"WebSocket upgrade failed: {status_line}")

        _send_masked_frame(sock, 0x02, req_payload)

        message = bytearray()
        collecting = False
        while True:
            b0, b1 = _recv_exact(sock, 2)
            fin = bool(b0 & 0x80)
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            plen = b1 & 0x7F
            if plen == 126:
                plen = struct.unpack(">H", _recv_exact(sock, 2))[0]
            elif plen == 127:
                plen = struct.unpack(">Q", _recv_exact(sock, 8))[0]
            mask_key = _recv_exact(sock, 4) if masked else None
            payload = _recv_exact(sock, plen)
            if mask_key is not None:
                payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))

            if opcode == 0x08:
                raise EOFError("Vallox closed WebSocket before write ACK")
            if opcode == 0x09:
                _send_masked_frame(sock, 0x0A, payload)
                continue
            if opcode == 0x02 or (opcode == 0x00 and collecting):
                collecting = True
                message.extend(payload)
                if fin:
                    break

        try:
            _send_masked_frame(sock, 0x08, b"")
        except OSError:
            pass

    return verify_write_reply(bytes(message))


def parse_minutes_or_stop(raw: str, max_minutes: int = 480) -> int:
    val = raw.strip().lower()
    if val in ("stop", "off", "cancel", "0"):
        return 0
    mins = int(val)
    if mins < 0 or mins > max_minutes:
        raise ValueError(f"Minutes must be between 0 and {max_minutes} (or 'stop')")
    return mins


def cmd_status(host: str, port: int, as_json: bool) -> None:
    words = read_tables(host, port)
    summary = build_summary(words, [])
    # Add computed thermal heat-recovery efficiency when meaningful
    t_out = summary["temperatures_c"]["outdoor_air"]
    t_cell = summary["temperatures_c"]["supply_cell_air"]
    t_ext = summary["temperatures_c"]["extract_air"]
    denom = t_ext - t_out
    eff = round(((t_cell - t_out) / denom) * 100.0, 1) if abs(denom) >= 1.0 else None
    summary["thermal_efficiency_pct"] = eff

    if as_json:
        print(json.dumps(summary, indent=2))
    else:
        print_human(host, port, summary)
        if eff is not None:
            print(f"  Cell Efficiency     : {eff:.1f}% ((SupplyCell - Outdoor) / (Extract - Outdoor))")


def cmd_timer(host: str, port: int, reg: int, label: str, raw_arg: str) -> None:
    mins = parse_minutes_or_stop(raw_arg)
    write_registers(host, port, [(reg, mins)])
    words = read_tables(host, port)
    actual = words[calculate_offset(reg)]
    if mins == 0:
        print(f"Stopped {label} timer (register {reg} -> {actual} min).")
    else:
        print(f"Started {label} timer for {mins} min (register {reg} now reads {actual} min).")


def cmd_profile(host: str, port: int, target: str) -> None:
    is_home = target.lower() == "home"
    state_val = 0 if is_home else 1
    # Cancel active temporary timers and set base profile
    pairs = [
        (A_CYC_EXTRA_TIMER, 0),
        (A_CYC_BOOST_TIMER, 0),
        (A_CYC_FIREPLACE_TIMER, 0),
        (A_CYC_STATE, state_val),
    ]
    write_registers(host, port, pairs)
    words = read_tables(host, port)
    cur_state = words[calculate_offset(A_CYC_STATE)]
    print(f"Switched Vallox profile to {STATE_NAMES.get(cur_state, cur_state)} and cleared temporary timers.")


def cmd_extra_config(
    host: str,
    port: int,
    temp_c: float | None,
    supply_fan: int | None,
    extract_fan: int | None,
    duration_min: int | None,
    timer_enabled: bool | None,
) -> None:
    pairs: list[tuple[int, int]] = []
    if temp_c is not None:
        if not (5.0 <= temp_c <= 30.0):
            raise ValueError("--temp must be between 5.0 and 30.0 °C")
        pairs.append((A_CYC_EXTRA_AIR_TEMP_TARGET, c_to_ck(temp_c)))
    if extract_fan is not None:
        if not (10 <= extract_fan <= 100):
            raise ValueError("--extract-fan must be between 10 and 100 %")
        pairs.append((A_CYC_EXTRA_EXTR_FAN, extract_fan))
    if supply_fan is not None:
        if not (10 <= supply_fan <= 100):
            raise ValueError("--supply-fan must be between 10 and 100 %")
        pairs.append((A_CYC_EXTRA_SUPP_FAN, supply_fan))
    if duration_min is not None:
        if not (1 <= duration_min <= 480):
            raise ValueError("--duration must be between 1 and 480 minutes")
        pairs.append((A_CYC_EXTRA_TIME, duration_min))
    if timer_enabled is not None:
        pairs.append((A_CYC_EXTRA_TIMER_ENABLED, 1 if timer_enabled else 0))

    if pairs:
        write_registers(host, port, pairs)
        print(f"Updated {len(pairs)} EXTRA profile setting register(s).")

    words = read_tables(host, port)
    ex = build_summary(words, [])["profiles"]["extra"]
    print(
        f"EXTRA profile config: supply={ex['supply_fan_pct']}%, extract={ex['extract_fan_pct']}%, "
        f"target={ex['target_temp_c']:.1f} °C, default_duration={ex['configured_duration_min']} min, "
        f"timer_enabled={ex['timer_enabled']}"
    )


def cmd_faults(host: str, port: int) -> None:
    words = read_tables(host, port)
    # g_faults block: 200 words (25 slots x 8 words) starting at block base offset 297 (36864..37063)
    base = calculate_offset(36865) - 1
    fault_words = words[base : base + 200]
    non_zero_slots = []
    for slot in range(0, len(fault_words), 8):
        entry = fault_words[slot : slot + 8]
        if any(w != 0 and w != 65535 for w in entry):
            non_zero_slots.append((slot // 8, entry))

    if not non_zero_slots:
        print("No fault records stored in g_faults (all slots clear).")
        return
    print(f"Non-empty fault slots ({len(non_zero_slots)}):")
    for idx, entry in non_zero_slots:
        print(f"  Slot {idx:>2}: {list(entry)}")


def cmd_read_reg(host: str, port: int, addrs: list[int]) -> None:
    words = read_tables(host, port)
    for addr in addrs:
        off = calculate_offset(addr)
        raw = words[off]
        print(f"Register {addr:>5} (idx={off:>3}) = {raw:<6} (0x{raw:04x}, {ck_to_c(raw):.2f} °C if temp)")


def cmd_write_reg(host: str, port: int, addr: int, value: int, confirmed: bool) -> None:
    if not (0 <= value <= 65535):
        print(f"Value {value} out of uint16 range (0..65535).", file=sys.stderr)
        sys.exit(2)
    try:
        offset = calculate_offset(addr)
    except KeyError as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(2)
    if (20480 < addr <= 21782 or 40960 < addr <= 41128) and not confirmed:
        print(
            f"Refusing write to persistent settings register {addr} without --yes (flash-wear guard).",
            file=sys.stderr,
        )
        sys.exit(2)
    if not confirmed:
        print("Pass --yes to confirm raw register write.", file=sys.stderr)
        sys.exit(2)
    write_registers(host, port, [(addr, value)])
    words = read_tables(host, port)
    actual = words[offset]
    print(f"Wrote register {addr} = {value} -> read back {actual}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Control & inspect Vallox 096 MV L over WebSocket.")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Vallox IP (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Vallox WS port (default: {DEFAULT_PORT})")

    sub = parser.add_subparsers(dest="command")

    p_st = sub.add_parser("status", help="Show live state, temperatures, fan speeds, profiles, and cell efficiency")
    p_st.add_argument("--json", action="store_true", help="Emit JSON")

    p_cool = sub.add_parser("cooling", help="Start or stop EXTRA cooling countdown (A_CYC_EXTRA_TIMER, 4614)")
    p_cool.add_argument("minutes", nargs="?", default="25", help="Minutes (default: 25) or 'stop'")

    p_boost = sub.add_parser("boost", help="Start or stop Boost countdown (A_CYC_BOOST_TIMER, 4612)")
    p_boost.add_argument("minutes", nargs="?", default="30", help="Minutes (default: 30) or 'stop'")

    p_fp = sub.add_parser("fireplace", help="Start or stop Fireplace countdown (A_CYC_FIREPLACE_TIMER, 4613)")
    p_fp.add_argument("minutes", nargs="?", default="15", help="Minutes (default: 15) or 'stop'")

    p_prof = sub.add_parser("profile", help="Switch base profile to home or away and clear active timers")
    p_prof.add_argument("target", choices=["home", "away"], help="Target profile")

    p_ex = sub.add_parser("extra-config", help="View or update persistent EXTRA profile parameters")
    p_ex.add_argument("--temp", type=float, default=None, help="Supply air target temperature in °C (5..30)")
    p_ex.add_argument("--supply-fan", type=int, default=None, help="Supply fan speed %% (10..100)")
    p_ex.add_argument("--extract-fan", type=int, default=None, help="Extract fan speed %% (10..100)")
    p_ex.add_argument("--duration", type=int, default=None, help="Default duration in minutes (1..480)")
    grp = p_ex.add_mutually_exclusive_group()
    grp.add_argument("--enable-timer", action="store_true", help="Enable EXTRA timer auto-revert")
    grp.add_argument("--disable-timer", action="store_true", help="Disable EXTRA timer auto-revert")

    sub.add_parser("faults", help="Inspect g_faults register block for stored fault entries")

    p_rr = sub.add_parser("read-reg", help="Read one or more register addresses")
    p_rr.add_argument("addrs", type=int, nargs="+", help="Register address(es)")

    p_wr = sub.add_parser("write-reg", help="Write a single register address (requires --yes)")
    p_wr.add_argument("addr", type=int, help="Register address")
    p_wr.add_argument("value", type=int, help="uint16 value (0..65535)")
    p_wr.add_argument("--yes", action="store_true", help="Confirm register write")

    args = parser.parse_args()
    cmd = args.command or "status"

    if cmd == "status":
        cmd_status(args.host, args.port, getattr(args, "json", False))
    elif cmd == "cooling":
        cmd_timer(args.host, args.port, A_CYC_EXTRA_TIMER, "Cooling (EXTRA)", args.minutes)
    elif cmd == "boost":
        cmd_timer(args.host, args.port, A_CYC_BOOST_TIMER, "Boost", args.minutes)
    elif cmd == "fireplace":
        cmd_timer(args.host, args.port, A_CYC_FIREPLACE_TIMER, "Fireplace", args.minutes)
    elif cmd == "profile":
        cmd_profile(args.host, args.port, args.target)
    elif cmd == "extra-config":
        timer_en = True if args.enable_timer else (False if args.disable_timer else None)
        cmd_extra_config(
            args.host, args.port, args.temp, args.supply_fan, args.extract_fan, args.duration, timer_en
        )
    elif cmd == "faults":
        cmd_faults(args.host, args.port)
    elif cmd == "read-reg":
        cmd_read_reg(args.host, args.port, args.addrs)
    elif cmd == "write-reg":
        cmd_write_reg(args.host, args.port, args.addr, args.value, args.yes)


if __name__ == "__main__":
    main()
