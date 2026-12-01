#!/usr/bin/env python3
"""Explore and use KNX IP BAOS 777 REST API capabilities without ETS."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import urllib.request


DEFAULT_HOST = "http://192.168.0.18"
DEFAULT_SECRET_PATH = Path(__file__).resolve().parent.parent / "secret.json"


class BaosRestClient:
    """Minimal client for the Weinzierl KNX IP BAOS 777 REST API."""

    def __init__(self, base_url: str, secret_path: Path) -> None:
        self.base_url = base_url.rstrip("/")
        self.token = self._login(secret_path)

    def _login(self, secret_path: Path) -> str:
        creds = json.loads(secret_path.read_text(encoding="utf-8"))
        req = urllib.request.Request(
            f"{self.base_url}/rest/login",
            data=json.dumps(creds).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.read().decode("utf-8").strip().strip('"')

    def request(self, method: str, path: str, payload: dict | None = None) -> dict:
        data = json.dumps(payload).encode("utf-8") if payload is not None else None
        headers = {"Authorization": f"Token token={self.token}"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            f"{self.base_url}{path}",
            data=data,
            headers=headers,
            method=method,
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            body = resp.read().decode("utf-8").strip()
            return json.loads(body) if body else {}

    def get(self, path: str) -> dict:
        return self.request("GET", path)

    def put(self, path: str, payload: dict) -> dict:
        return self.request("PUT", path, payload)

    def logout(self) -> None:
        try:
            self.request("POST", "/rest/logout")
        except Exception:
            pass


def parse_value(raw: str) -> bool | int | float | str:
    """Parse CLI string into bool, int, float, or string."""
    lower = raw.lower()
    if lower in ("true", "on"):
        return True
    if lower in ("false", "off"):
        return False
    try:
        return int(raw)
    except ValueError:
        pass
    try:
        return float(raw)
    except ValueError:
        return raw


def cmd_status(client: BaosRestClient) -> None:
    """Print an overview of all REST services and live device state."""
    root = client.get("/rest/")
    services = [s["service"] for s in root.get("services", [])]
    print(f"REST API v{root.get('version')}: {', '.join(services)}")

    device = client.get("/rest/device").get("device", {})
    dt = client.get("/rest/device/datetime")
    ntp_enabled = client.get("/rest/device/datetime/ntp/enabled").get("enabled")
    network = client.get("/rest/device/network")
    location = client.get("/rest/device/location").get("geo_location", {})
    user_settings = client.get("/rest/device/user_settings")

    print("\nDevice & Time:")
    print(f"  Name/Build : {device.get('name')} (build {device.get('build_version')})")
    print(f"  Time       : {dt.get('system_time')} | Mode: {dt.get('mode')} | NTP: {ntp_enabled} | TZ: {dt.get('timezone')}")
    print(f"  DNS        : {network.get('dns_ips')} | Location: {location or 'unset'} | UI Lang: {user_settings.get('language')}")

    server_items = client.get("/rest/serveritems/values").get("serveritems_values", [])
    writable = [f"{item['name']}={item['value']}" for item in server_items if not item.get("read_only")]
    bus_ok = next((item["value"] for item in server_items if item["name"] == "BusConnectionState"), None)
    dp_count = next((item["value"] for item in server_items if item["name"] == "ConfiguredDatapoints"), None)
    dp_max = next((item["value"] for item in server_items if item["name"] == "MaxDatapoints"), None)
    print("\nServer Items:")
    print(f"  BusConnectionState={bus_ok}, ConfiguredDatapoints={dp_count}/{dp_max}")
    print(f"  Writable items: {', '.join(writable)}")

    values = {v["id"]: v.get("value") for v in client.get("/rest/datapoints/values").get("datapoints_values", [])}
    addrs = {a["id"]: ", ".join(a.get("addresses", [])) for a in client.get("/rest/datapoints/addresses").get("datapoints_addresses", [])}
    descs = {d["id"]: d for d in client.get("/rest/datapoints/descriptions").get("datapoints_descriptions", [])}
    hist = {h["id"]: h for h in client.get("/rest/datapoints/history/state").get("datapoints_history_state", [])}

    print("\nDatapoints (Values & History):")
    for dp_id in sorted(descs):
        dpt = descs[dp_id].get("datapoint_type", "?")
        ga = addrs.get(dp_id, "-")
        val = values.get(dp_id, "?")
        h = hist.get(dp_id, {})
        print(f"  DP {dp_id:>2} | GA: {ga:<6} | DPT: {dpt:<6} | Value: {str(val):<7} | History active={h.get('active')} (count={h.get('count')})")

    timers = client.get("/rest/timers").get("timers", [])
    print(f"\nTimers ({len(timers)}):")
    for t in timers:
        cfg = t.get("configuration", {})
        job = cfg.get("job", {}).get("parameters", {})
        trig = cfg.get("trigger", {})
        tp = trig.get("parameters", {})
        when = f"{tp.get('hour', 0):02d}:{tp.get('minute', 0):02d}:{tp.get('second', 0):02d} ({tp.get('day_of_week', '*')})"
        print(f"  [{t.get('id')}] {cfg.get('description')} | enabled={t.get('enabled')} | {trig.get('type')} {when} -> DP {job.get('id')} = {job.get('value')}")

    emails = client.get("/rest/emails").get("emails", [])
    email_cfg = client.get("/rest/emails/settings")
    keyvalues = client.get("/rest/keyvalues").get("keyvalues", [])
    print(f"\nEmails: {len(emails)} configured (use_custom_account={email_cfg.get('use_custom_account')})")
    print(f"Key-Value sections: {[kv.get('section') for kv in keyvalues]}")


def cmd_timers(client: BaosRestClient) -> None:
    """Print raw timer configurations."""
    print(json.dumps(client.get("/rest/timers").get("timers", []), indent=2))


def cmd_set_dp(client: BaosRestClient, dp_id: int, raw_value: str) -> None:
    """Write a datapoint value via PUT /rest/datapoints/values (command=3)."""
    val = parse_value(raw_value)
    res = client.put("/rest/datapoints/values", {"datapoints_values": [{"id": dp_id, "value": val}], "command": 3})
    print(f"Set DP {dp_id} = {val!r} -> {res}")


UNSAFE_BUS_READ_DPS = frozenset({1, 2})  # GA 5/0/2 (Comfort mode): bus read can overwrite Bathroom to Away


def cmd_read_dp(client: BaosRestClient, dp_id: int, bus_read: bool) -> None:
    """Read a datapoint value, optionally requesting a KNX bus read (command=4)."""
    if bus_read:
        if dp_id in UNSAFE_BUS_READ_DPS:
            raise ValueError(
                f"Refusing --bus-read on DP {dp_id} (5/0/2 Comfort mode): "
                "BAOS GroupValueResponse can overwrite Bathroom to Away. Read without --bus-read instead."
            )
        client.put("/rest/datapoints/values", {"datapoints_values": [{"id": dp_id, "value": 0}], "command": 4})
    res = client.get(f"/rest/datapoints/values?start={dp_id}&count=1")
    print(json.dumps(res.get("datapoints_values", []), indent=2))


def cmd_history(client: BaosRestClient, dp_id: int, active: bool | None) -> None:
    """View or toggle datapoint history logging."""
    if active is not None:
        client.put("/rest/datapoints/history/state", {"datapoints_history_state": [{"id": dp_id, "active": active}]})
    states = client.get(f"/rest/datapoints/history/state?start={dp_id}&count=1").get("datapoints_history_state", [])
    print("State:", json.dumps(states, indent=2))
    values = client.get(f"/rest/datapoints/history/values?start={dp_id}&count=1").get("datapoints_history_values", [])
    print("Values:", json.dumps(values, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(description="Explore and use KNX IP BAOS 777 REST API capabilities.")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Base URL of the BAOS 777 (default: {DEFAULT_HOST})")
    parser.add_argument("--secret", type=Path, default=DEFAULT_SECRET_PATH, help="Path to secret.json")

    sub = parser.add_subparsers(dest="command")
    sub.add_parser("status", help="Inspect REST API services, device state, datapoints, timers, emails, and keyvalues")
    sub.add_parser("timers", help="Print configured timers as JSON")

    p_set = sub.add_parser("set-dp", help="Write a datapoint value to KNX")
    p_set.add_argument("id", type=int, help="Datapoint ID")
    p_set.add_argument("value", help="Value to write (e.g. true, false, 21.5)")

    p_read = sub.add_parser("read-dp", help="Read a datapoint value")
    p_read.add_argument("id", type=int, help="Datapoint ID")
    p_read.add_argument("--bus-read", action="store_true", help="Send a KNX bus read request (command=4) first")

    p_hist = sub.add_parser("history", help="Inspect or enable/disable datapoint history logging")
    p_hist.add_argument("id", type=int, help="Datapoint ID")
    grp = p_hist.add_mutually_exclusive_group()
    grp.add_argument("--enable", action="store_true", help="Enable history logging for this datapoint")
    grp.add_argument("--disable", action="store_true", help="Disable history logging for this datapoint")

    args = parser.parse_args()
    client = BaosRestClient(args.host, args.secret)
    try:
        if args.command in (None, "status"):
            cmd_status(client)
        elif args.command == "timers":
            cmd_timers(client)
        elif args.command == "set-dp":
            cmd_set_dp(client, args.id, args.value)
        elif args.command == "read-dp":
            cmd_read_dp(client, args.id, args.bus_read)
        elif args.command == "history":
            active = True if args.enable else (False if args.disable else None)
            cmd_history(client, args.id, active)
    finally:
        client.logout()


if __name__ == "__main__":
    main()
