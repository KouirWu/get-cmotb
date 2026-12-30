#!/usr/bin/env python3
"""Follow up the _smart._tcp.local mDNS answer with PTR/SRV/TXT/A queries."""
import datetime
import hashlib
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import discovery_probe as dp

BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
OUT = os.path.join(BASE, "mdns_smart_followup.json")
SENSITIVE = set()


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def scrub_out(obj):
    if isinstance(obj, str):
        # The _smart instance label embeds a short serial-derived token, e.g.
        # HIKVISION&<model>&<token>&ALARMREPORT. Always redact that label field.
        obj = re.sub(r"(?i)(HIKVISION&[^&]+&)([^&]+)(&ALARMREPORT)", r"\1<redacted>\3", obj)
        for v in sorted(SENSITIVE, key=len, reverse=True):
            if v and v not in ("HIKVISION", "CS-C6CN-3B2WFR", "ALARMREPORT"):
                obj = obj.replace(v, "<redacted>")
        return dp.scrub(obj)
    if isinstance(obj, list):
        return [scrub_out(x) for x in obj]
    if isinstance(obj, dict):
        return {k: scrub_out(v) for k, v in obj.items()}
    return obj


def exchange(name, qtype, tid, timeout=2.0):
    sock = dp.new_udp()
    q = dp.dns_query(name, qtype, tid)
    sock.sendto(q, ("224.0.0.251", 5353))
    replies = dp.collect(sock, timeout)
    sock.close()
    res = {"query": {"name": scrub_out(name), "qtype": qtype}, "replies": []}
    raw_instances = []
    for addr, data in replies:
        item = {"from": "%s:%d" % addr, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        # parse with scrubbing for output, and without for in-memory follow-up names
        try:
            item["parsed"] = dp.parse_dns(data)
        except Exception as e:
            item["parse_error"] = repr(e)[:200]
        sv = set(dp.SENSITIVE_VALUES)
        dp.SENSITIVE_VALUES.clear()
        try:
            raw = dp.parse_dns(data)
            for a in raw.get("answers", []):
                if a.get("type") == 12 and a.get("ptr"):
                    raw_instances.append(a["ptr"])
        finally:
            dp.SENSITIVE_VALUES.clear()
            dp.SENSITIVE_VALUES.update(sv)
        res["replies"].append(item)
    return res, raw_instances


def main():
    out = {"started_at_utc": now(), "steps": []}
    # Obtain serial/MAC values in-memory so scrubbing covers the instance label.
    try:
        dp.sadp_probe()
    except Exception:
        pass
    SENSITIVE.update(dp.SENSITIVE_VALUES)

    p, raw_instances = exchange("_smart._tcp.local", 12, 0x7101)
    out["steps"].append(p)
    non_secret = {"HIKVISION", "CS-C6CN-3B2WFR", "ALARMREPORT", "smart", "tcp", "local", "udp"}
    for inst in raw_instances:
        for tok in re.split(r"[&._]", inst):
            if len(tok) >= 5 and tok not in non_secret:
                SENSITIVE.add(tok)
    out["instances_found"] = sorted(set(scrub_out(x) for x in raw_instances))
    for i, inst in enumerate(sorted(set(raw_instances))[:3]):
        for j, qt in enumerate((33, 16, 1)):
            r, _ = exchange(inst, qt, 0x7200 + i * 10 + j)
            out["steps"].append(r)
    for k, nm in enumerate(["_ezviz._tcp.local", "_easylink._tcp.local"]):
        r, _ = exchange(nm, 12, 0x7300 + k)
        out["steps"].append(r)
    out["sensitive_values_collected"] = len(SENSITIVE)
    out["completed_at_utc"] = now()
    safe = scrub_out(out)
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(safe, f, ensure_ascii=False, indent=2)
    print(json.dumps(safe, ensure_ascii=False)[:8000])
    print("wrote", OUT)


if __name__ == "__main__":
    main()
