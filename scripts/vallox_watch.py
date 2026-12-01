#!/usr/bin/env python3
"""Read-only live telemetry watcher & CSV logger for Vallox 096 MV L.

Enforces >= 20s polling interval (default 30s) and uses open -> single READ_TABLES -> close
on every sample, matching the Vallox embedded WebSocket server's design.
"""

from __future__ import annotations

import argparse
import csv
from pathlib import Path
import time

from inspect_vallox import (
    CELL_STATE_NAMES,
    DEFAULT_HOST,
    DEFAULT_PORT,
    STATE_NAMES,
    calculate_offset,
    ck_to_c,
    read_tables,
)

MIN_POLL_SECONDS = 20.0

CSV_COLUMNS = [
    "timestamp",
    "profile",
    "cell_state",
    "fan_pct",
    "supply_rpm",
    "extract_rpm",
    "outdoor_c",
    "supply_cell_c",
    "supply_c",
    "extract_c",
    "exhaust_c",
    "rh_pct",
    "efficiency_pct",
    "extra_timer_min",
    "boost_timer_min",
    "fireplace_timer_min",
]


def extract_sample(words: tuple[int, ...]) -> dict:
    def reg(a: int) -> int:
        return words[calculate_offset(a)]

    state_raw = reg(4609)
    cell_raw = reg(4616)
    extra_min = reg(4614)
    boost_min = reg(4612)
    fp_min = reg(4613)

    if extra_min > 0:
        profile = "Extra(inf)" if extra_min == 65535 else f"Extra({extra_min}m)"
    elif boost_min > 0:
        profile = "Boost(inf)" if boost_min == 65535 else f"Boost({boost_min}m)"
    elif fp_min > 0:
        profile = "Fire(inf)" if fp_min == 65535 else f"Fire({fp_min}m)"
    else:
        profile = STATE_NAMES.get(state_raw, f"State({state_raw})")

    t_out = ck_to_c(reg(4356))
    t_cell = ck_to_c(reg(4357))
    t_sup = ck_to_c(reg(4358))
    t_ext = ck_to_c(reg(4354))
    t_exh = ck_to_c(reg(4355))
    denom = t_ext - t_out
    eff = round(((t_cell - t_out) / denom) * 100.0, 1) if abs(denom) >= 1.0 else None

    return {
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "time_short": time.strftime("%H:%M:%S"),
        "profile": profile,
        "cell_state": CELL_STATE_NAMES.get(cell_raw, str(cell_raw)),
        "fan_pct": reg(4353),
        "supply_rpm": reg(4362),
        "extract_rpm": reg(4361),
        "outdoor_c": t_out,
        "supply_cell_c": t_cell,
        "supply_c": t_sup,
        "extract_c": t_ext,
        "exhaust_c": t_exh,
        "rh_pct": reg(4363),
        "efficiency_pct": eff,
        "extra_timer_min": extra_min,
        "boost_timer_min": boost_min,
        "fireplace_timer_min": fp_min,
    }


def has_notable_change(prev: dict | None, cur: dict) -> bool:
    if prev is None:
        return True
    for k in ("profile", "cell_state", "fan_pct", "rh_pct", "extra_timer_min", "boost_timer_min", "fireplace_timer_min"):
        if prev[k] != cur[k]:
            return True
    for k in ("outdoor_c", "supply_c", "extract_c", "exhaust_c"):
        if abs(prev[k] - cur[k]) >= 0.2:
            return True
    return False


def format_header() -> str:
    return (
        f"{'Time':<8} | {'Profile':<11} | {'Cell Mode':<13} | {'Fan':>4} | "
        f"{'Sup/Ext RPM':<11} | {'Out':>6} | {'Cell':>6} | {'Sup':>6} | {'Ext':>6} | {'Exh':>6} | "
        f"{'RH':>3} | {'Eff':>5}"
    )


def format_row(s: dict) -> str:
    eff_str = f"{s['efficiency_pct']:>4.0f}%" if s["efficiency_pct"] is not None else "   —"
    rpm_str = f"{s['supply_rpm']:>4}/{s['extract_rpm']:<4}"
    return (
        f"{s['time_short']:<8} | {s['profile']:<11} | {s['cell_state']:<13} | "
        f"{s['fan_pct']:>3}% | {rpm_str:<11} | "
        f"{s['outdoor_c']:>5.1f}° | {s['supply_cell_c']:>5.1f}° | {s['supply_c']:>5.1f}° | "
        f"{s['extract_c']:>5.1f}° | {s['exhaust_c']:>5.1f}° | "
        f"{s['rh_pct']:>2}% | {eff_str:>5}"
    )


def append_csv(csv_path: Path, sample: dict) -> None:
    write_header = not csv_path.exists() or csv_path.stat().st_size == 0
    with csv_path.open("a", newline="", encoding="utf-8") as fh:
        writer = csv.DictWriter(fh, fieldnames=CSV_COLUMNS)
        if write_header:
            writer.writeheader()
        writer.writerow({k: sample.get(k, "") for k in CSV_COLUMNS})


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Watch live Vallox 096 MV L telemetry (temperatures, bypass/cell state, timers, efficiency)."
    )
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Vallox IP (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Vallox WS port (default: {DEFAULT_PORT})")
    parser.add_argument(
        "--interval",
        type=float,
        default=30.0,
        help="Poll interval in seconds, clamped to >= 20s (default: 30)",
    )
    parser.add_argument("--count", type=int, default=None, help="Stop after N samples (default: run until Ctrl+C)")
    parser.add_argument("--only-changes", action="store_true", help="Only print rows when state/temps change")
    parser.add_argument("--csv", type=Path, default=None, help="Optional CSV file path to append samples to")
    args = parser.parse_args()

    interval = max(MIN_POLL_SECONDS, args.interval)
    print(format_header(), flush=True)
    print("-" * len(format_header()), flush=True)

    prev: dict | None = None
    samples = 0
    try:
        while True:
            try:
                words = read_tables(args.host, args.port)
                sample = extract_sample(words)
                if not args.only_changes or has_notable_change(prev, sample):
                    print(format_row(sample), flush=True)
                    prev = sample
                if args.csv is not None:
                    append_csv(args.csv, sample)
            except Exception as exc:
                ts = time.strftime("%H:%M:%S")
                print(f"{ts} | [ERROR] {exc}", flush=True)

            samples += 1
            if args.count is not None and samples >= args.count:
                break
            time.sleep(interval)
    except KeyboardInterrupt:
        print("\nStopped.")


if __name__ == "__main__":
    main()
