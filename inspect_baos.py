#!/usr/bin/env python3
"""Inspect functions, rooms, datapoints, group addresses, and values on a KNX IP BAOS 777."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import urllib.request


DEFAULT_HOST = "http://192.168.0.18"
DEFAULT_SECRET_PATH = Path(__file__).resolve().parent / "secret.json"


def api_get(url: str, headers: dict[str, str] | None = None) -> dict:
    """Perform a GET request and decode the JSON response."""
    req = urllib.request.Request(url, headers=headers or {})
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def login(base_url: str, secret_path: Path) -> str:
    """Authenticate against /rest/login and return the session token."""
    creds = json.loads(secret_path.read_text(encoding="utf-8"))
    req = urllib.request.Request(
        f"{base_url}/rest/login",
        data=json.dumps(creds).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        return resp.read().decode("utf-8").strip().strip('"')


def logout(base_url: str, headers: dict[str, str]) -> None:
    """Best-effort logout from /rest/logout so BAOS session slots are freed."""
    try:
        req = urllib.request.Request(f"{base_url}/rest/logout", headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=5):
            pass
    except Exception:
        pass


def get_datapoint_value(base_url: str, dp_id: int) -> dict | None:
    """Fetch the current value of a single datapoint via the BAOS JSON endpoint."""
    url = f"{base_url}/baos/GetDatapointValue?DatapointStart={dp_id}&DatapointCount=1&Format=Default"
    data = api_get(url)
    if data.get("Result") and data.get("Data"):
        return data["Data"][0]
    return None


def main() -> None:
    parser = argparse.ArgumentParser(description="Inspect KNX IP BAOS 777 configuration and values.")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Base URL of the BAOS 777 (default: {DEFAULT_HOST})")
    parser.add_argument("--secret", type=Path, default=DEFAULT_SECRET_PATH, help="Path to secret.json")
    args = parser.parse_args()

    base_url = args.host.rstrip("/")
    token = login(base_url, args.secret)
    headers = {"Authorization": f"Token token={token}"}

    try:
        rooms = {
            r["id"]: r["name"]
            for r in api_get(f"{base_url}/rest/structured/views/rooms", headers).get("groups", [])
        }
        functions = api_get(f"{base_url}/rest/structured/functions", headers).get("functions", [])
        descriptions = {
            d["id"]: d
            for d in api_get(f"{base_url}/rest/datapoints/descriptions", headers).get("datapoints_descriptions", [])
        }
        addresses = {
            a["id"]: a.get("addresses", [])
            for a in api_get(f"{base_url}/rest/datapoints/addresses", headers).get("datapoints_addresses", [])
        }

        print("Functions & Datapoints:")
        seen_dps: set[int] = set()
        for fn in functions:
            room_name = rooms.get(fn.get("room"), f"Room {fn.get('room')}")
            print(f"\n[{fn['id']}] {fn['name']} (room: {room_name}, type: {fn['type']})")
            for dp_id in fn.get("function_datapoints", []):
                seen_dps.add(dp_id)
                desc = descriptions.get(dp_id, {})
                addrs = ", ".join(addresses.get(dp_id, [])) or "-"
                val_info = get_datapoint_value(base_url, dp_id)
                val = val_info.get("Value") if val_info else "?"
                dpt = desc.get("datapoint_type", "?")
                print(f"  DP {dp_id:>2} | GA: {addrs:<8} | DPT: {dpt:<6} | Value: {val}")

        unassigned = sorted(set(descriptions) - seen_dps)
        if unassigned:
            print("\nUnassigned Datapoints:")
            for dp_id in unassigned:
                desc = descriptions[dp_id]
                addrs = ", ".join(addresses.get(dp_id, [])) or "-"
                val_info = get_datapoint_value(base_url, dp_id)
                val = val_info.get("Value") if val_info else "?"
                print(f"  DP {dp_id:>2} | GA: {addrs:<8} | DPT: {desc.get('datapoint_type', '?'):<6} | Value: {val}")
    finally:
        logout(base_url, headers)


if __name__ == "__main__":
    main()
