#!/usr/bin/env python3
"""Read-only full TCP connect scan of the authorized camera.

Only TCP connect() is used. No application bytes are sent.
Output: tcp_full_scan.json next to the evidence/network directory.
"""
import concurrent.futures
import datetime
import json
import os
import socket
import sys
import threading
import time

HOST = "169.254.31.179"
OUT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "tcp_full_scan.json"))
WORKERS = 256
TIMEOUT = 0.45

counts = {"open": 0, "refused": 0, "timeout": 0, "other": 0}
open_ports = []
other_detail = {}
lock = threading.Lock()


def probe(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(TIMEOUT)
    t0 = time.monotonic()
    try:
        rc = s.connect_ex((HOST, port))
    except OSError as e:
        rc = -1000 - (getattr(e, "winerror", 0) or 0)
    finally:
        try:
            s.close()
        except OSError:
            pass
    dt = time.monotonic() - t0
    if rc == 0:
        with lock:
            counts["open"] += 1
            open_ports.append({"port": port, "connect_ms": round(dt * 1000, 2)})
    elif rc == 10061:
        with lock:
            counts["refused"] += 1
    elif rc in (10060, 10035, 11001):
        with lock:
            counts["timeout"] += 1
    else:
        with lock:
            counts["other"] += 1
            other_detail[str(rc)] = other_detail.get(str(rc), 0) + 1
    return port, rc


def main():
    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    t0 = time.monotonic()
    done = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as ex:
        futures = [ex.submit(probe, p) for p in range(1, 65536)]
        for fut in concurrent.futures.as_completed(futures):
            done += 1
            if done % 5000 == 0:
                elapsed = time.monotonic() - t0
                print("progress %d/65535 elapsed=%.1fs open=%d refused=%d timeout=%d other=%d" % (
                    done, elapsed, counts["open"], counts["refused"], counts["timeout"], counts["other"]), flush=True)
    ended = datetime.datetime.now(datetime.timezone.utc).isoformat()
    open_ports.sort(key=lambda x: x["port"])
    result = {
        "host": HOST,
        "method": "TCP connect() only; no application bytes sent",
        "ports_tested": "1-65535 inclusive",
        "workers": WORKERS,
        "per_port_timeout_seconds": TIMEOUT,
        "started_at_utc": started,
        "completed_at_utc": ended,
        "elapsed_seconds": round(time.monotonic() - t0, 2),
        "counts": counts,
        "open_ports": open_ports,
        "other_error_counts": other_detail,
    }
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
    print(json.dumps({k: result[k] for k in ("counts", "open_ports", "elapsed_seconds")}, ensure_ascii=False))
    print("wrote", OUT)


if __name__ == "__main__":
    main()
