#!/usr/bin/env python3
"""Read-only local service discovery: SADP, SSDP, mDNS, WS-Discovery.

All packets are discovery probes only. No activation/password/login/set
requests are sent. Serial numbers and MAC addresses are redacted in output.
"""
import datetime
import hashlib
import json
import os
import random
import re
import select
import socket
import struct
import urllib.request
import uuid
import xml.etree.ElementTree as ET

HOST = "169.254.31.179"
IFACE_IP = "169.254.31.178"
BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
OUT = os.path.join(BASE, "discovery_probes.json")
SENSITIVE_VALUES = set()


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def scrub(text):
    if isinstance(text, bytes):
        text = text.decode("utf-8", "replace")
    for v in sorted(SENSITIVE_VALUES, key=len, reverse=True):
        if v:
            text = text.replace(v, "<redacted>")
    text = re.sub(r"(?i)<(DeviceSN|MAC|SerialNo|SerialNumber|serialNumber|Serial|devicesn|mac|sn)\b[^>]*>[^<]*<",
                  r"<\1><redacted><", text)
    text = re.sub(r"(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b", "<MAC>", text)
    text = re.sub(r"\b[A-Z0-9]{20,}\b", "<ID>", text)
    text = re.sub(r"\b[a-fA-F0-9]{16,}\b", "<HEX>", text)
    return text


def new_udp(bind_ip=IFACE_IP, ttl=2):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if hasattr(socket, "SO_BROADCAST"):
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.bind((bind_ip, 0))
    try:
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(bind_ip))
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, ttl)
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 0)
    except OSError:
        pass
    return s


def collect(sock, seconds):
    out = []
    end = datetime.datetime.now().timestamp() + seconds
    while True:
        rem = end - datetime.datetime.now().timestamp()
        if rem <= 0:
            break
        r, _, _ = select.select([sock], [], [], rem)
        if not r:
            break
        try:
            data, addr = sock.recvfrom(65536)
        except OSError:
            break
        out.append((addr, data))
    return out


def strip_ns(tag):
    return tag.split("}", 1)[1] if "}" in tag else tag


def elem_to_dict(e):
    return {strip_ns(c.tag): (c.text or "").strip() for c in list(e)}


def sadp_probe():
    rec = {"protocol": "Hikvision SADP (XML over UDP)", "port": 37020, "started_at_utc": now()}
    u = str(uuid.uuid4()).upper()
    xml = ('<?xml version="1.0" encoding="UTF-8"?><Probe><Uuid>%s</Uuid><Types>inquiry</Types></Probe>' % u).encode()
    rec["request_uuid"] = u
    rec["request"] = xml.decode()
    sock = new_udp()
    dests = [("239.255.255.250", 37020), ("169.254.31.255", 37020), (HOST, 37020)]
    sent = []
    for dest in dests:
        try:
            sock.sendto(xml, dest)
            sent.append("%s:%d" % dest)
        except OSError as e:
            sent.append("%s:%d ERR %r" % (dest[0], dest[1], e))
    rec["sent_to"] = sent
    replies = collect(sock, 4.0)
    sock.close()
    rec["raw_reply_count"] = len(replies)
    rec["replies"] = []
    for addr, data in replies:
        item = {"from": "%s:%d" % addr, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        text = data.decode("utf-8", "replace")
        # record sensitive values in memory for scrubbing all outputs
        for m in re.finditer(r"<(DeviceSN|MAC|SerialNo|SerialNumber|serialNumber|Serial|sn|mac)\b[^>]*>([^<]+)<", text, re.I):
            val = m.group(2).strip()
            if val:
                SENSITIVE_VALUES.add(val)
                if m.group(1).lower() == "mac":
                    SENSITIVE_VALUES.add(val.replace("-", ":").lower())
                    SENSITIVE_VALUES.add(val.replace("-", "").upper())
        try:
            root = ET.fromstring(data.decode("utf-8-sig"))
            matches = [elem_to_dict(e) for e in root.iter() if strip_ns(e.tag).lower() == "probematch"]
            item["parsed_probe_matches"] = []
            for m in matches:
                clean = {}
                for k, v in m.items():
                    if k.lower() in ("devicesn", "mac", "serialno", "serialnumber", "serial", "sn"):
                        clean[k] = "<redacted len=%d>" % len(v)
                    else:
                        clean[k] = scrub(v)
                item["parsed_probe_matches"].append(clean)
            if not matches and root is not None:
                item["parsed"] = {strip_ns(c.tag): scrub(c.text or "") for c in list(root)}
        except Exception as e:
            item["parse_error"] = repr(e)[:200]
        item["sanitized_text"] = scrub(text)
        rec["replies"].append(item)
    rec["completed_at_utc"] = now()
    rec["sensitive_values_collected"] = len(SENSITIVE_VALUES)
    return rec


def ssdp_probe():
    rec = {"protocol": "SSDP/UPnP M-SEARCH", "port": 1900, "started_at_utc": now()}
    msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n"
           "MX: 2\r\nST: ssdp:all\r\nUSER-AGENT: CMOTB-readonly-probe/1.0\r\n\r\n").encode()
    rec["request"] = msg.decode()
    sock = new_udp()
    sent = []
    for dest in [("239.255.255.250", 1900), (HOST, 1900)]:
        try:
            sock.sendto(msg, dest)
            sent.append("%s:%d" % dest)
        except OSError as e:
            sent.append("%s:%d ERR %r" % (dest[0], dest[1], e))
    rec["sent_to"] = sent
    replies = collect(sock, 3.0)
    sock.close()
    rec["reply_count"] = len(replies)
    rec["replies"] = []
    locations = []
    for addr, data in replies:
        text = data.decode("latin-1", "replace")
        headers = {}
        for line in text.split("\r\n")[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().upper()] = v.strip()
        item = {"from": "%s:%d" % addr, "bytes": len(data), "headers": {k: scrub(v) for k, v in headers.items()},
                "sanitized_text": scrub(text), "sha256": hashlib.sha256(data).hexdigest()}
        rec["replies"].append(item)
        loc = headers.get("LOCATION")
        if loc:
            locations.append(loc)
    # Read-only GET of public UPnP description, if advertised.
    rec["description_fetches"] = []
    for loc in sorted(set(locations)):
        f = {"location": scrub(loc)}
        try:
            req = urllib.request.Request(loc, headers={"User-Agent": "CMOTB-readonly-probe/1.0"})
            with urllib.request.urlopen(req, timeout=4) as r:
                body = r.read(262144)
                f["status"] = r.status
                f["content_type"] = r.headers.get("Content-Type")
                f["bytes"] = len(body)
                txt = body.decode("utf-8", "replace")
                # collect serial-like text from common XML fields, then scrub
                for m in re.finditer(r"<(serialNumber|SerialNumber|serial|Serial|UDN)\b[^>]*>([^<]+)<", txt, re.I):
                    if m.group(1).lower() != "udn":
                        SENSITIVE_VALUES.add(m.group(2).strip())
                f["sanitized_text"] = scrub(txt[:131072])
        except Exception as e:
            f["error"] = repr(e)[:300]
        rec["description_fetches"].append(f)
    rec["completed_at_utc"] = now()
    return rec


def dns_read_name(data, off):
    labels = []
    jumped = False
    ret = off
    for _ in range(128):
        if off >= len(data):
            break
        l = data[off]
        if l == 0:
            if not jumped:
                ret = off + 1
            break
        if (l & 0xC0) == 0xC0:
            if off + 1 >= len(data):
                break
            ptr = ((l & 0x3F) << 8) | data[off + 1]
            if not jumped:
                ret = off + 2
            jumped = True
            off = ptr
            continue
        labels.append(data[off + 1:off + 1 + l].decode("utf-8", "replace"))
        off += 1 + l
    return ".".join(labels), ret


def dns_query(name, qtype, tid):
    q = struct.pack("!HHHHHH", tid, 0, 1, 0, 0, 0)
    for lab in name.rstrip(".").split("."):
        b = lab.encode()
        q += bytes([len(b)]) + b
    q += b"\x00" + struct.pack("!HH", qtype, 0x8001)  # QU bit set: unicast response
    return q


def parse_dns(data):
    out = {"answers": [], "authorities": []}
    if len(data) < 12:
        return out
    tid, flags, qd, an, ns, ar = struct.unpack("!HHHHHH", data[:12])
    out.update({"id": tid, "flags": "0x%04x" % flags, "qd": qd, "an": an, "ns": ns, "ar": ar})
    off = 12
    for _ in range(qd):
        try:
            nm, off = dns_read_name(data, off)
        except Exception:
            break
        off += 4
    for sec, count in (("answers", an), ("authorities", ns)):
        for _ in range(count):
            try:
                nm, off = dns_read_name(data, off)
                if off + 10 > len(data):
                    break
                typ, cls, ttl, rdlen = struct.unpack("!HHIH", data[off:off + 10])
                off += 10
                rd = data[off:off + rdlen]
                r = {"name": scrub(nm), "type": typ, "ttl": ttl}
                if typ == 12:
                    r["ptr"] = scrub(dns_read_name(data, off)[0])
                elif typ == 33 and len(rd) >= 6:
                    prio, weight, port = struct.unpack("!HHH", rd[:6])
                    tgt = dns_read_name(data, off + 6)[0]
                    r.update({"priority": prio, "weight": weight, "port": port, "target": scrub(tgt)})
                elif typ == 16:
                    parts = []
                    i = 0
                    while i < len(rd):
                        ln = rd[i]
                        parts.append(rd[i + 1:i + 1 + ln].decode("utf-8", "replace"))
                        i += 1 + ln
                    r["txt"] = [scrub(p) for p in parts]
                elif typ == 1 and len(rd) == 4:
                    r["a"] = socket.inet_ntoa(rd)
                elif typ == 28 and len(rd) == 16:
                    r["aaaa"] = socket.inet_ntop(socket.AF_INET6, rd)
                elif typ == 47 and len(rd) > 1:
                    npos = 1
                    names = []
                    for _i in range(rd[0] if rd else 0):
                        nm2, npos = dns_read_name(rd, npos)
                        names.append(scrub(nm2))
                    r["ns"] = names
                out[sec].append(r)
                off += rdlen
            except Exception as e:
                out.setdefault("errors", []).append(repr(e)[:120])
                break
    return out


def mdns_probe():
    rec = {"protocol": "mDNS (DNS-SD PTR, QU unicast)", "port": 5353, "started_at_utc": now(),
           "note": "QU bit set; multicast-only replies may not be observed by an ephemeral-port socket.",
           "queries": []}
    sock = new_udp()
    names = ["_services._dns-sd._udp.local", "_rtsp._tcp.local", "_onvif._tcp.local", "_http._tcp.local"]
    for i, nm in enumerate(names):
        q = dns_query(nm, 12, 0x7000 + i)
        sock.sendto(q, ("224.0.0.251", 5353))
        rec["queries"].append({"name": nm, "qtype": "PTR", "bytes": len(q)})
    replies = collect(sock, 3.5)
    sock.close()
    rec["reply_count"] = len(replies)
    rec["replies"] = []
    for addr, data in replies:
        item = {"from": "%s:%d" % addr, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        try:
            item["parsed"] = parse_dns(data)
        except Exception as e:
            item["parse_error"] = repr(e)[:200]
        rec["replies"].append(item)
    rec["completed_at_utc"] = now()
    return rec


def ws_discovery_probe():
    rec = {"protocol": "WS-Discovery (SOAP Probe for NetworkVideoTransmitter)", "port": 3702, "started_at_utc": now()}
    mid = "uuid:" + str(uuid.uuid4())
    xml = ('''<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<e:Header><w:MessageID>%s</w:MessageID><w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
</e:Envelope>''' % mid).encode()
    rec["message_id"] = mid
    rec["request"] = xml.decode()
    sock = new_udp()
    sent = []
    for dest in [("239.255.255.250", 3702), (HOST, 3702)]:
        try:
            sock.sendto(xml, dest)
            sent.append("%s:%d" % dest)
        except OSError as e:
            sent.append("%s:%d ERR %r" % (dest[0], dest[1], e))
    rec["sent_to"] = sent
    replies = collect(sock, 3.0)
    sock.close()
    rec["reply_count"] = len(replies)
    rec["replies"] = []
    for addr, data in replies:
        text = data.decode("utf-8", "replace")
        item = {"from": "%s:%d" % addr, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        # pull common fields before scrubbing
        for tag in ("XAddrs", "Types", "Scopes", "Address", "MetadataVersion"):
            vals = re.findall(r"<(?:\w+:)?%s[^>]*>([^<]+)<" % tag, text)
            if vals:
                item[tag] = [scrub(v.strip()) for v in vals]
        rec["replies"].append(item)
        rec["replies"][-1]["sanitized_text"] = scrub(text[:32768])
    rec["completed_at_utc"] = now()
    return rec


def main():
    out = {"host": HOST, "interface_ip": IFACE_IP, "started_at_utc": now(), "probes": []}
    for fn in (sadp_probe, ssdp_probe, mdns_probe, ws_discovery_probe):
        try:
            r = fn()
        except Exception as e:
            r = {"protocol": fn.__name__, "exception": repr(e)[:500]}
        out["probes"].append(r)
        # progress print (scrubbed)
        print("===", fn.__name__, "===")
        print(json.dumps(r, ensure_ascii=False)[:3000])
    out["completed_at_utc"] = now()
    out["sensitive_values_redacted"] = len(SENSITIVE_VALUES)
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("wrote", OUT, "sensitive_values=", len(SENSITIVE_VALUES))


if __name__ == "__main__":
    main()
