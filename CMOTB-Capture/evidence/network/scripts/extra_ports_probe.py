#!/usr/bin/env python3
"""Read-only probes for newly discovered TCP ports: 8200, 9010, 9020, 50100.

Only connect, read a banner, send HTTP GET, RTSP OPTIONS or a TLS ClientHello.
No credentials, no auth, no configuration or streaming commands.
"""
import datetime
import hashlib
import json
import os
import socket
import ssl
import time

HOST = "169.254.31.179"
BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
OUT = os.path.join(BASE, "extra_ports_probes.json")
PORTS = [8200, 9010, 9020, 50100]


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def scrub(text):
    import re
    text = re.sub(r'(?i)(nonce|opaque|realm)="[^"]*"', r'\1="<redacted>"', text)
    text = re.sub(r'(?i)(nonce|opaque|realm)=[^,\s]+', r'\1=<redacted>', text)
    text = re.sub(r'(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b', '<MAC>', text)
    text = re.sub(r'\b[A-Z0-9]{20,}\b', '<ID>', text)
    text = re.sub(r'\b[a-fA-F0-9]{16,}\b', '<HEX>', text)
    return text


def recv_until_idle(sock, idle=0.8, max_total=2.2, max_bytes=131072):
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


def connect_and_read(port, pre_read=1.0):
    rec = {"port": port, "probe": "connect_only_read", "started_at_utc": now()}
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(3.0)
    t0 = time.monotonic()
    try:
        s.connect((HOST, port))
    except OSError as e:
        rec["error"] = "connect:" + repr(e)
        s.close()
        rec["elapsed_ms"] = round((time.monotonic() - t0) * 1000, 1)
        return rec
    rec["connect_ms"] = round((time.monotonic() - t0) * 1000, 1)
    s.settimeout(pre_read)
    pre = b""
    end = None
    try:
        pre = s.recv(65536)
        if not pre:
            end = "peer_closed"
    except socket.timeout:
        end = "no_data_before_timeout"
    except (ConnectionResetError, ConnectionAbortedError, OSError) as e:
        end = "recv_error:" + type(e).__name__
    finally:
        try:
            s.close()
        except OSError:
            pass
    rec["elapsed_ms"] = round((time.monotonic() - t0) * 1000, 1)
    rec["end"] = end
    rec["pre_read_bytes"] = len(pre)
    rec["pre_read_hex"] = pre[:4096].hex()
    rec["pre_read_text"] = scrub(pre[:8192].decode("latin-1", "replace"))
    return rec


def send_probe(port, name, payload, pre_read=0.35, idle=0.8, max_total=2.5):
    rec = {"port": port, "probe": name, "started_at_utc": now(), "pre_read_seconds": pre_read,
           "sent_bytes": len(payload), "sent_first_line": scrub(payload.split(b"\r\n", 1)[0].decode("latin-1", "replace"))}
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(3.0)
    t0 = time.monotonic()
    try:
        s.connect((HOST, port))
    except OSError as e:
        rec["error"] = "connect:" + repr(e)
        s.close()
        return rec
    data, end, pre = b"", None, b""
    try:
        s.settimeout(pre_read)
        try:
            pre = s.recv(65536)
            if not pre:
                end = "peer_closed_before_send"
        except socket.timeout:
            pass
        except (ConnectionResetError, ConnectionAbortedError, OSError) as e:
            end = "pre_read_error:" + type(e).__name__
        rec["pre_read_bytes"] = len(pre)
        rec["pre_read_text"] = scrub(pre[:8192].decode("latin-1", "replace"))
        if not end:
            s.sendall(payload)
            data, end = recv_until_idle(s, idle=idle, max_total=max_total)
    except (ConnectionResetError, ConnectionAbortedError, OSError) as e:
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
    rec["response_text"] = scrub(data[:65536].decode("latin-1", "replace"))
    if data:
        rec["first_line"] = scrub(data.split(b"\r\n", 1)[0].decode("latin-1", "replace"))
    return rec


def tls_probe(port, timeout=2.5):
    rec = {"port": port, "probe": "tls_client_hello", "started_at_utc": now(), "sni": None}
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(timeout)
    t0 = time.monotonic()
    try:
        s.connect((HOST, port))
        ss = ctx.wrap_socket(s, server_hostname=None)
        rec["tls_version"] = ss.version()
        rec["cipher"] = ss.cipher()[0] if ss.cipher() else None
        cert = ss.getpeercert(binary_form=True)
        if cert:
            rec["cert_sha256"] = hashlib.sha256(cert).hexdigest()
            rec["cert_der_bytes"] = len(cert)
        ss.close()
    except (ssl.SSLError, OSError) as e:
        rec["error"] = type(e).__name__ + ":" + str(e)[:300]
        try:
            s.close()
        except OSError:
            pass
    rec["elapsed_ms"] = round((time.monotonic() - t0) * 1000, 1)
    return rec


def main():
    started = now()
    out = {"host": HOST, "ports": PORTS, "started_at_utc": started,
           "note": "Read-only probes only: connect/read, HTTP GET, RTSP OPTIONS, TLS ClientHello without SNI; no credentials/config/write requests.",
           "results": []}
    for port in PORTS:
        out["results"].append(connect_and_read(port, pre_read=1.0))
        out["results"].append(send_probe(port, "http_get_root",
            ("GET / HTTP/1.1\r\nHost: %s:%d\r\nUser-Agent: CMOTB-readonly-probe/1.0\r\nAccept: */*\r\nConnection: close\r\n\r\n" % (HOST, port)).encode()))
        out["results"].append(send_probe(port, "rtsp_options",
            ("OPTIONS rtsp://%s:%d/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CMOTB-readonly-probe/1.0\r\n\r\n" % (HOST, port)).encode()))
        out["results"].append(tls_probe(port))
    # SADP advertised HttpPort=80; retest direct with longer timeout.
    for port in (80, 443):
        out["results"].append(connect_and_read(port, pre_read=0.5))
    out["completed_at_utc"] = now()
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    for r in out["results"]:
        print(r["port"], r["probe"], "end=", r.get("end"), "err=", r.get("error"), "resp=", r.get("response_bytes", r.get("pre_read_bytes")), "first=", repr(r.get("first_line") or r.get("pre_read_text", "")[:80]))
    print("wrote", OUT)


if __name__ == "__main__":
    main()
