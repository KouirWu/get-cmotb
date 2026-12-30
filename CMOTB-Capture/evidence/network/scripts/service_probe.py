#!/usr/bin/env python3
"""Unauthenticated, read-only RTSP and raw TCP service probes.

No credentials are sent. DELETEs/PLAY/SETUP/SET_PARAMETER are never sent.
Only RTSP OPTIONS/DESCRIBE and read-only HTTP GET / ONVIF GetSystemDateAndTime
to port 8000 are attempted. Responses are stored after scrubbing likely
identifiers and all challenge nonces/realms.
"""
import datetime
import hashlib
import json
import os
import re
import socket
import time

HOST = "169.254.31.179"
BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def scrub(text):
    # Known sensitive patterns first.
    text = re.sub(r'(?i)(nonce|opaque|realm)="[^"]*"', r'\1="<redacted>"', text)
    text = re.sub(r'(?i)(nonce|opaque|realm)=[^,\s]+', r'\1=<redacted>', text)
    text = re.sub(r'(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b', '<MAC>', text)
    text = re.sub(r'\b[A-Z0-9]{20,}\b', '<ID>', text)
    text = re.sub(r'\b[a-fA-F0-9]{16,}\b', '<HEX>', text)
    return text


def recv_until_idle(sock, idle=0.9, max_total=4.0, max_bytes=131072):
    data = b""
    deadline = time.monotonic() + max_total
    sock.settimeout(idle)
    while len(data) < max_bytes and time.monotonic() < deadline:
        try:
            chunk = sock.recv(65536)
        except socket.timeout:
            break
        except (ConnectionResetError, ConnectionAbortedError, OSError) as e:
            return data, "recv_error:" + type(e).__name__
        if not chunk:
            return data, "peer_closed"
        data += chunk
    return data, None


def rtsp_request(target_path, method, cseq, extra=""):
    url = "rtsp://%s:554%s" % (HOST, target_path)
    req = "%s %s RTSP/1.0\r\nCSeq: %d\r\nUser-Agent: CMOTB-readonly-probe/1.0\r\n%s\r\n" % (method, url, cseq, extra)
    rec = {"method": method, "url": url, "sent_request": req, "started_at_utc": now()}
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(3.0)
    t0 = time.monotonic()
    try:
        s.connect((HOST, 554))
    except OSError as e:
        rec["error"] = "connect:" + repr(e)
        s.close()
        return rec
    try:
        s.sendall(req.encode("ascii"))
        data, end = recv_until_idle(s)
    except OSError as e:
        data, end = b"", "io_error:" + type(e).__name__
    finally:
        try:
            s.close()
        except OSError:
            pass
    rec["elapsed_ms"] = round((time.monotonic() - t0) * 1000, 1)
    rec["end"] = end
    rec["response_bytes"] = len(data)
    rec["response_sha256"] = hashlib.sha256(data).hexdigest()
    rec["response_text"] = scrub(data.decode("latin-1"))
    m = re.match(r"RTSP/\d\.\d\s+(\d+)\s*(.*)", rec["response_text"])
    rec["status_code"] = int(m.group(1)) if m else None
    rec["reason"] = (m.group(2).strip() if m else None)
    rec["auth_schemes"] = re.findall(r"WWW-Authenticate:\s*([A-Za-z]+)", rec["response_text"], re.I)
    rec["public"] = None
    mm = re.search(r"(?im)^Public:\s*([^\r\n]+)", rec["response_text"])
    if mm:
        rec["public"] = mm.group(1).strip()
    return rec


def rtsp_probes():
    paths = ["/", "/h264_stream"]
    out = []
    cseq = 1
    for p in paths:
        out.append(rtsp_request(p, "OPTIONS", cseq))
        cseq += 1
    # Anonymous DESCRIBE attempts against conventional local-stream paths.
    describe_paths = [
        "/h264_stream",
        "/Streaming/Channels/101",
        "/Streaming/Channels/1",
        "/live",
        "/11",
        "/onvif1",
        "/cam/realmonitor?channel=1&subtype=0",
        "/H264",
    ]
    for p in describe_paths:
        out.append(rtsp_request(p, "DESCRIBE", cseq, "Accept: application/sdp\r\n"))
        cseq += 1
    return {
        "host": HOST,
        "port": 554,
        "transport": "plain TCP RTSP/1.0, no auth headers, no write methods",
        "started_at_utc": now(),
        "probes": out,
        "summary": [
            {"method": r["method"], "url": r["url"], "status": r.get("status_code"),
             "auth": r.get("auth_schemes"), "bytes": r.get("response_bytes"), "error": r.get("error")}
            for r in out
        ],
    }


def raw_probe(name, payload, pre_read=0.5, idle=1.0):
    rec = {"name": name, "payload_hex": payload.hex(), "payload_ascii": payload.decode("latin-1"),
           "started_at_utc": now(), "pre_read_seconds": pre_read}
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(3.0)
    t0 = time.monotonic()
    try:
        s.connect((HOST, 8000))
    except OSError as e:
        rec["error"] = "connect:" + repr(e)
        s.close()
        return rec
    s.settimeout(pre_read)
    pre = b""
    end = None
    try:
        try:
            pre = s.recv(65536)
            if not pre:
                end = "peer_closed_before_send"
        except socket.timeout:
            pass
        rec["pre_read_bytes"] = len(pre)
        rec["pre_read_text"] = scrub(pre.decode("latin-1"))
        if not end:
            s.sendall(payload)
            data, end = recv_until_idle(s, idle=idle)
        else:
            data = b""
    except (ConnectionResetError, ConnectionAbortedError, OSError) as e:
        data = b""
        end = "io_error:" + type(e).__name__
    finally:
        try:
            s.close()
        except OSError:
            pass
    rec["elapsed_ms"] = round((time.monotonic() - t0) * 1000, 1)
    rec["end"] = end
    rec["response_bytes"] = len(data)
    rec["response_sha256"] = hashlib.sha256(data).hexdigest()
    rec["response_hex"] = data[:4096].hex()
    rec["response_text"] = scrub(data[:65536].decode("latin-1"))
    if data:
        firstline = data.split(b"\r\n", 1)[0].decode("latin-1", "replace")
        rec["http_status_line"] = scrub(firstline)
    return rec


def port8000_probes():
    host = HOST
    probes = []
    probes.append(raw_probe("connect_only_read", b"", pre_read=1.5))
    probes.append(raw_probe(
        "http_get_root",
        ("GET / HTTP/1.1\r\nHost: %s:8000\r\nUser-Agent: CMOTB-readonly-probe/1.0\r\nAccept: */*\r\nConnection: close\r\n\r\n" % host).encode()))
    probes.append(raw_probe(
        "isapi_deviceInfo",
        ("GET /ISAPI/System/deviceInfo HTTP/1.1\r\nHost: %s:8000\r\nUser-Agent: CMOTB-readonly-probe/1.0\r\nAccept: application/xml\r\nConnection: close\r\n\r\n" % host).encode()))
    soap = '''<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
  <s:Body><tds:GetSystemDateAndTime/></s:Body>
</s:Envelope>'''
    probes.append(raw_probe(
        "onvif_GetSystemDateAndTime",
        ("POST /onvif/device_service HTTP/1.1\r\nHost: %s:8000\r\nContent-Type: application/soap+xml; charset=utf-8\r\nContent-Length: %d\r\nSOAPAction: \"http://www.onvif.org/ver10/device/wsdl/GetSystemDateAndTime\"\r\nConnection: close\r\n\r\n%s" % (host, len(soap.encode()), soap)).encode()))
    probes.append(raw_probe(
        "onvif_GetServices",
        ("POST /onvif/device_service HTTP/1.1\r\nHost: %s:8000\r\nContent-Type: application/soap+xml; charset=utf-8\r\nContent-Length: %d\r\nSOAPAction: \"http://www.onvif.org/ver10/device/wsdl/GetServices\"\r\nConnection: close\r\n\r\n%s" % (host, len(soap.encode()), soap.replace("GetSystemDateAndTime", "GetServices"))).encode()))
    return {
        "host": host,
        "port": 8000,
        "note": "Read-only probes only: no login/auth headers sent, no config/PTZ/control requests.",
        "started_at_utc": now(),
        "probes": probes,
    }


def main():
    started = now()
    rtsp = rtsp_probes()
    rp = os.path.join(BASE, "rtsp_probes.json")
    with open(rp, "w", encoding="utf-8") as f:
        json.dump(rtsp, f, ensure_ascii=False, indent=2)
    print("RTSP summary:")
    for x in rtsp["summary"]:
        print(" ", x)

    p8 = port8000_probes()
    pp = os.path.join(BASE, "port8000_probes.json")
    with open(pp, "w", encoding="utf-8") as f:
        json.dump(p8, f, ensure_ascii=False, indent=2)
    print("8000 summary:")
    for x in p8["probes"]:
        print(" ", x["name"], "pre=", x.get("pre_read_bytes"), "resp=", x.get("response_bytes"),
              "end=", x.get("end"), "status=", x.get("http_status_line"), "err=", x.get("error"), "ms=", x.get("elapsed_ms"))
        print("    first80=", repr(x.get("response_text", "")[:180]))
    print("wrote", rp, pp, "started", started)


if __name__ == "__main__":
    main()
