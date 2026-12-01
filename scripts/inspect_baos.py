#!/usr/bin/env python3
"""Inspect functions, rooms, datapoints, group addresses, and values on a KNX IP BAOS 777."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import urllib.request

from baos_rest import BaosRestClient, DEFAULT_HOST, DEFAULT_SECRET_PATH


def get_datapoint_value(base_url: str, dp_id: int) -> dict | None:
    """Fetch the current value of a single datapoint via the BAOS JSON endpoint."""
    url = f"{base_url}/baos/GetDatapointValue?DatapointStart={dp_id}&DatapointCount=1&Format=Default"
    with urllib.request.urlopen(urllib.request.Request(url), timeout=10) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    if data.get("Result") and data.get("Data"):
        return data["Data"][0]
    return None


def main() -> None:
    parser = argparse.ArgumentParser(description="Inspect KNX IP BAOS 777 configuration and values.")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Base URL of the BAOS 777 (default: {DEFAULT_HOST})")
    parser.add_argument("--secret", type=Path, default=DEFAULT_SECRET_PATH, help="Path to secret.json")
    args = parser.parse_args()

    base_url = args.host.rstrip("/")
    client = BaosRestClient(base_url, args.secret)

    try:
        rooms = {
            r["id"]: r["name"]
            for r in client.get("/rest/structured/views/rooms").get("groups", [])
        }
        functions = client.get("/rest/structured/functions").get("functions", [])
        descriptions = {
            d["id"]: d
            for d in client.get("/rest/datapoints/descriptions").get("datapoints_descriptions", [])
        }
        addresses = {
            a["id"]: a.get("addresses", [])
            for a in client.get("/rest/datapoints/addresses").get("datapoints_addresses", [])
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
        client.logout()


if __name__ == "__main__":
    main()
