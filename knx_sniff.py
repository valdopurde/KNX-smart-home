#!/usr/bin/env python3
"""Passive KNX bus sniffer over KNXnet/IP Tunnelling (UDP port 3671)."""

from __future__ import annotations

import argparse
import socket
import struct
import time


DEFAULT_HOST = "192.168.0.18"
DEFAULT_PORT = 3671

APCI_NAMES = {
    0x000: "GroupValueRead",
    0x040: "GroupValueResponse",
    0x080: "GroupValueWrite",
}


def get_local_ip(remote_host: str, remote_port: int) -> str:
    """Determine the local IP used to reach the KNXnet/IP interface."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.connect((remote_host, remote_port))
        return s.getsockname()[0]


def make_hpai(ip: str, port: int) -> bytes:
    return bytes([0x08, 0x01]) + socket.inet_aton(ip) + struct.pack(">H", port)


def make_header(service_type: int, body_len: int) -> bytes:
    return struct.pack(">BBHH", 0x06, 0x10, service_type, 6 + body_len)


def fmt_pa(raw: bytes) -> str:
    val = struct.unpack(">H", raw)[0]
    return f"{(val >> 12) & 0xF}.{(val >> 8) & 0xF}.{val & 0xFF}"


def fmt_ga(raw: bytes) -> str:
    val = struct.unpack(">H", raw)[0]
    return f"{(val >> 11) & 0x1F}/{(val >> 8) & 0x7}/{val & 0xFF}"


def decode_dpt9(raw: bytes) -> float:
    val = struct.unpack(">H", raw)[0]
    sign = -1 if (val & 0x8000) else 1
    exp = (val >> 11) & 0x0F
    mant = val & 0x07FF
    if sign < 0:
        # Two's complement 11-bit signed mantissa
        mant = (val & 0x07FF) - 2048
    return round(0.01 * mant * (2 ** exp), 2)


def fmt_payload(apci_data: int, data: bytes) -> str:
    if not data:
        return f"small={apci_data} (0x{apci_data:02x})"
    hex_str = data.hex(" ")
    if len(data) == 1:
        return f"1B={data[0]} (0x{data[0]:02x})"
    if len(data) == 2:
        return f"2B=[{hex_str}] (dpt9={decode_dpt9(data)})"
    return f"{len(data)}B=[{hex_str}]"


def parse_cemi(cemi: bytes) -> str | None:
    """Decode cEMI L_Data.ind (0x29) or L_Data.con (0x2E)."""
    if len(cemi) < 11:
        return None
    msg_code = cemi[0]
    if msg_code not in (0x29, 0x2E):
        return f"cEMI msg=0x{msg_code:02x} raw={cemi.hex()}"
    add_len = cemi[1]
    tpdu_offset = 2 + add_len
    if len(cemi) < tpdu_offset + 9:
        return None
    ctrl1 = cemi[tpdu_offset]
    ctrl2 = cemi[tpdu_offset + 1]
    src = fmt_pa(cemi[tpdu_offset + 2 : tpdu_offset + 4])
    dst_raw = cemi[tpdu_offset + 4 : tpdu_offset + 6]
    is_group = bool(ctrl2 & 0x80)
    dst = fmt_ga(dst_raw) if is_group else fmt_pa(dst_raw)
    npdu_len = cemi[tpdu_offset + 6]
    tpci_apci = struct.unpack(">H", cemi[tpdu_offset + 7 : tpdu_offset + 9])[0]
    apci = tpci_apci & 0x03C0
    apci_small = tpci_apci & 0x003F
    apci_name = APCI_NAMES.get(apci, f"APCI(0x{apci:03x})")
    extra = cemi[tpdu_offset + 9 : tpdu_offset + 7 + npdu_len + 1]
    payload = fmt_payload(apci_small, extra) if apci != 0x000 else ""
    kind = "IND" if msg_code == 0x29 else "CON"
    _ = ctrl1
    return f"[{kind}] {src:<8} -> {dst:<9} | {apci_name:<18} {payload}".rstrip()


def sniff(host: str, port: int, duration: float | None) -> None:
    local_ip = get_local_ip(host, port)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    channel: int | None = None
    hpai: bytes | None = None
    disconnected_by_gateway = False
    try:
        sock.settimeout(1.0)
        sock.bind(("0.0.0.0", 0))
        _, local_port = sock.getsockname()
        hpai = make_hpai(local_ip, local_port)

        # CONNECT_REQUEST (0x0205) -> TUNNEL_CONNECTION (0x04), TUNNEL_LINKLAYER (0x02)
        cri = bytes([0x04, 0x04, 0x02, 0x00])
        conn_pkt = make_header(0x0205, len(hpai) * 2 + len(cri)) + hpai + hpai + cri
        sock.sendto(conn_pkt, (host, port))
        resp, _ = sock.recvfrom(1024)
        if len(resp) < 8 or struct.unpack(">H", resp[2:4])[0] != 0x0206 or resp[7] != 0:
            raise RuntimeError(f"KNXnet/IP connect failed: {resp.hex()}")

        channel = resp[6]
        tunnel_pa = fmt_pa(resp[18:20]) if len(resp) >= 20 else "?"
        print(f"Connected to {host}:{port} (channel={channel}, tunnel PA={tunnel_pa}). Listening for KNX telegrams...")

        start = time.monotonic()
        last_hb = start
        last_seq: int | None = None
        while True:
            now = time.monotonic()
            if duration is not None and (now - start) >= duration:
                break
            if (now - last_hb) >= 45.0:
                hb = make_header(0x0207, 2 + len(hpai)) + bytes([channel, 0x00]) + hpai
                sock.sendto(hb, (host, port))
                last_hb = now

            try:
                pkt, addr = sock.recvfrom(2048)
            except socket.timeout:
                continue

            if len(pkt) < 6:
                continue
            svc = struct.unpack(">H", pkt[2:4])[0]
            if svc == 0x0420 and len(pkt) >= 10:
                # TUNNELING_REQUEST: acknowledge immediately, deduplicate retransmissions, then decode cEMI
                req_chan = pkt[7]
                if req_chan != channel:
                    continue
                seq = pkt[8]
                ack = make_header(0x0421, 4) + bytes([0x04, req_chan, seq, 0x00])
                sock.sendto(ack, addr)
                if last_seq is not None and seq == last_seq:
                    continue
                last_seq = seq
                line = parse_cemi(pkt[10:])
                if line:
                    ts = time.strftime("%H:%M:%S")
                    print(f"{ts} {line}", flush=True)
            elif svc == 0x0209 and len(pkt) >= 8 and pkt[6] == channel:
                # DISCONNECT_REQUEST from gateway: reply with DISCONNECT_RESPONSE (0x020A)
                disc_resp = make_header(0x020A, 2) + bytes([channel, 0x00])
                sock.sendto(disc_resp, addr)
                disconnected_by_gateway = True
                break
    except KeyboardInterrupt:
        pass
    finally:
        if channel is not None and hpai is not None and not disconnected_by_gateway:
            try:
                disc = make_header(0x0209, 2 + len(hpai)) + bytes([channel, 0x00]) + hpai
                sock.sendto(disc, (host, port))
            except OSError:
                pass
        sock.close()
        if channel is not None:
            print("Disconnected.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Sniff KNX bus telegrams via BAOS 777 KNXnet/IP Tunnelling.")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"BAOS 777 IP (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"KNXnet/IP port (default: {DEFAULT_PORT})")
    parser.add_argument("--duration", type=float, default=None, help="Stop after N seconds (default: run until Ctrl+C)")
    args = parser.parse_args()
    sniff(args.host, args.port, args.duration)


if __name__ == "__main__":
    main()
