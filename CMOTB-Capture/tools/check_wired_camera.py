"""Read-only SADP discovery and service checks on a single directly connected C6CN."""
import argparse
import datetime
import ipaddress
import json
import socket
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path


def normalize_mac(value):
    return value.lower().replace("-", "").replace(":", "")


def discover(interface, expected, mac):
    group = "239.255.255.250"
    interface_bytes = socket.inet_aton(interface)
    probe = f'<?xml version="1.0" encoding="utf-8"?><Probe><Uuid>{str(uuid.uuid4()).upper()}</Uuid><Types>inquiry</Types></Probe>'
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("", 37020))
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, interface_bytes)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 1)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, socket.inet_aton(group) + interface_bytes)
        sock.sendto(probe.encode(), (group, 37020))
        end = time.monotonic() + 5
        while time.monotonic() < end:
            sock.settimeout(max(0.01, end - time.monotonic()))
            try:
                data, peer = sock.recvfrom(16384)
            except socket.timeout:
                break
            if expected is not None and peer[0] != expected:
                continue
            try:
                root = ET.fromstring(data.strip(b"\x00 \r\n"))
            except ET.ParseError:
                continue
            if mac and normalize_mac(root.findtext("MAC", "")) != mac:
                continue
            if expected is None and not ipaddress.IPv4Address(peer[0]).is_link_local:
                continue
            fields = {e.tag: e.text for e in root if e.tag in (
                "DeviceDescription", "IPv4Address", "IPv4SubnetMask", "DHCP",
                "CommandPort", "SoftwareVersion", "Activated")}
            if fields.get("DeviceDescription") == "CS-C6CN-3B2WFR" and fields.get("IPv4Address") == peer[0]:
                return fields
    raise RuntimeError("Target camera not confirmed by SADP")


def check(ip, local, port):
    status = {"tcp": "unknown"}
    try:
        with socket.create_connection((ip, port), timeout=2.5, source_address=(local, 0)) as conn:
            status["tcp"] = "connected"
            if port == 554:
                request = f"DESCRIBE rtsp://{ip}:554/h264_stream RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n"
                conn.sendall(request.encode())
                parts = conn.recv(4096).split(b" ", 2)
                if len(parts) >= 2 and parts[0] == b"RTSP/1.0" and parts[1].isdigit():
                    status["unauthenticated_describe"] = int(parts[1])
    except OSError as exc:
        status["error"] = type(exc).__name__
    return status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--interface", default="192.168.1.100", type=ipaddress.IPv4Address)
    parser.add_argument("--local", default="169.254.31.178", type=ipaddress.IPv4Address)
    parser.add_argument("--camera", type=ipaddress.IPv4Address)
    parser.add_argument("--mac", help="Match this camera's MAC even if its link-local address changes")
    args = parser.parse_args()
    mac = normalize_mac(args.mac) if args.mac else None
    if mac and (len(mac) != 12 or any(char not in "0123456789abcdef" for char in mac)):
        parser.error("Use a six-octet camera MAC address")
    camera = args.camera if args.camera or mac else ipaddress.IPv4Address("169.254.31.179")
    if not all(a.is_private and not a.is_loopback and not a.is_unspecified and not a.is_reserved
               for a in (args.interface, args.local, camera) if a is not None):
        parser.error("Use the authorized private wired link only")
    local = str(args.local)
    sadp = discover(str(args.interface), str(camera) if camera else None, mac)
    ip = sadp["IPv4Address"]
    evidence = {"utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "sadp": sadp, "source": local}
    evidence["services"] = {p: check(ip, local, p) for p in (554, 8000, 80, 443, 8899, 2020)}
    dest = Path(__file__).resolve().parents[1] / "evidence" / "network"
    dest.mkdir(parents=True, exist_ok=True)
    out = dest / datetime.datetime.now().strftime("wired-%Y%m%d-%H%M%S-%f.json")
    result = json.dumps(evidence, indent=2)
    out.write_text(result, encoding="utf-8")
    print(out.name, result)


if __name__ == "__main__":
    main()
