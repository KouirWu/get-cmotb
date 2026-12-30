#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""End-to-end smoke run for the CMOTB Capture quality tools.

IMPORTANT: every sequence used here is SYNTHETIC (generated with ffmpeg by
``helpers.make_dataset``).  This is *not* real-device evidence.  The run is
kept under tests/tools/_results so the real evidence tree is never touched.

Usage (from CMOTB-Capture):
    python tests/tools/e2e_smoke.py

Exit code 0 when every smoke assertion holds, 1 otherwise.
"""

from __future__ import annotations

import json
import os
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import helpers  # noqa: E402

RESULTS_DIR = HERE / "_results"
LINES = []
CHECKS = []


def out(line=""):
    print(line)
    LINES.append(line)


def check(label, cond, detail=""):
    CHECKS.append(bool(cond))
    out("[%s] %s%s" % ("PASS" if cond else "FAIL", label, (" -- " + detail) if detail else ""))
    return bool(cond)


def run_json(script, *args):
    proc, doc = helpers.run_tool_json(script, *args, timeout=300)
    return proc.returncode, doc, proc


def main():
    tmp = Path(tempfile.mkdtemp(prefix="cmotb_e2e_"))
    try:
        ds = tmp / "SYNTHETIC_ONLY_DATASET"
        out("== CMOTB Capture quality-tools end-to-end smoke ==")
        out("NOTE: all sequences below are synthetic ffmpeg fixtures; NOT real-device evidence.")
        out("tmp: %s" % tmp)
        out("python: %s" % sys.version.split()[0])
        out("ffmpeg: %s" % helpers.ffmpeg_bin())
        out("ffprobe: %s" % helpers.ffprobe_bin())
        out("")

        names = ["CM_000001", "CM_000002", "CM_000003", "CM_000004", "CM_000005"]
        variants = ["normal", "frozen", "pts_gap", "switch", "h265"]
        out("== 1. generate synthetic dataset (normal, frozen, pts_gap, switch, h265) ==")
        helpers.make_dataset(ds, list(zip(names, variants)))
        out("sequence dirs: %s" % ", ".join(sorted(p.name for p in ds.iterdir() if p.is_dir())))

        out("")
        out("== 2. validate_dataset.py <dataset> --json ==")
        rc, vdoc, _ = run_json("validate_dataset.py", str(ds), "--json")
        out("exit=%d valid=%s errors=%d warnings=%d sequences=%s"
            % (rc, vdoc.get("valid"), len(vdoc.get("errors", [])), len(vdoc.get("warnings", [])),
               [(s["sequence_id"], s["valid"]) for s in vdoc.get("sequences", [])]))
        check("schema validation passes on the synthetic dataset", rc == 0 and vdoc.get("valid") is True)

        out("")
        out("== 3. verify_dataset.py <dataset> --format json (decode-level) ==")
        rc, verify, _ = run_json("verify_dataset.py", str(ds), "--format", "json")
        (RESULTS_DIR / "e2e_verify_dataset.json").write_text(
            json.dumps(verify, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        statuses = {s["sequence_id"]: s["status"] for s in verify.get("sequences", [])}
        out("exit=%d overall_passed=%s summary=%s"
            % (rc, verify.get("overall_passed"), json.dumps(verify.get("summary", {}), ensure_ascii=False)))
        out("statuses: %s" % json.dumps(statuses, ensure_ascii=False))
        for s in verify.get("sequences", []):
            dec = s.get("decode", {})
            out("  %s status=%s frames=%s fps=%s duration_s=%s frozen=%s decode_errors=%s gaps=%s"
                % (s["sequence_id"], s["status"], dec.get("frame_count"), dec.get("actual_average_fps"),
                   dec.get("duration_s"), dec.get("frozen_frames"), dec.get("decode_errors"),
                   dec.get("pts_gap_count", len(dec.get("pts_gaps", [])))))
        check("verify exits 0 (only needs_check warnings)", rc == 0 and verify.get("overall_passed") is True)
        check("normal/switch/h265 are ok; frozen/pts_gap are needs_check",
              statuses == {"CM_000001": "ok", "CM_000002": "needs_check", "CM_000003": "needs_check",
                           "CM_000004": "ok", "CM_000005": "ok"}, str(statuses))
        by_id = {s["sequence_id"]: s for s in verify.get("sequences", [])}
        check("frozen frames measured from ffmpeg framemd5 (not from report)",
              (by_id["CM_000002"]["decode"].get("frozen_frames") or 0) >= 2,
              "frozen_frames=%s" % by_id["CM_000002"]["decode"].get("frozen_frames"))
        check("PTS gap measured from decoded PTS",
              len(by_id["CM_000003"]["decode"].get("pts_gaps", [])) >= 1,
              "gaps=%s" % json.dumps(by_id["CM_000003"]["decode"].get("pts_gaps", []), ensure_ascii=False)[:200])

        out("")
        out("== 4. verify_dataset.py <switch sequence> --write --format json ==")
        switch_dir = ds / "CM_000004"
        rc, sw, _ = run_json("verify_dataset.py", str(switch_dir), "--write", "--format", "json")
        w = sw.get("write", {})
        out("exit=%d status=%s write=%s" % (rc, sw.get("status"),
                                            json.dumps({k: w.get(k) for k in ("written", "backup_preexisting")},
                                                       ensure_ascii=False)))
        out("written path: %s" % w.get("path"))
        out("backup path:  %s" % w.get("backup_path"))
        rep = json.loads((switch_dir / "quality_report.json").read_text(encoding="utf-8"))
        out("report keys: %s" % ", ".join(sorted(rep.keys())))
        out("report.provenance: generator=%s verification_level=%s on_device_report=%s"
            % (rep.get("generator"), rep.get("verification_level"),
               type(rep.get("on_device_report")).__name__))
        check("--write produced decode_verified report with provenance + on_device_report",
              rep.get("generator") == "cmotb-capture-tools"
              and rep.get("verification_level") == "decode_verified"
              and isinstance(rep.get("on_device_report"), dict)
              and (switch_dir / "quality_report.on_device.json").exists())
        check("measured frozen/decode_errors are real numbers",
              isinstance(rep.get("frozen_frames"), int) and isinstance(rep.get("decode_errors"), int))
        rc, vdoc2, _ = run_json("validate_dataset.py", str(ds), "--json")
        out("validate after --write: exit=%d valid=%s" % (rc, vdoc2.get("valid")))
        check("validator still accepts the rewritten report", rc == 0 and vdoc2.get("valid") is True)

        out("")
        out("== 5. negative: missing video.mp4 ==")
        neg_missing = tmp / "neg_missing"
        helpers.clone_sequence(switch_dir, neg_missing, "CM_000004")
        (neg_missing / "CM_000004" / "video.mp4").unlink()
        rc_v, vdoc3, _ = run_json("validate_dataset.py", str(neg_missing / "CM_000004"), "--json")
        out("validate: exit=%d valid=%s error_codes=%s"
            % (rc_v, vdoc3.get("valid"), sorted({e.get("code") for e in vdoc3.get("errors", [])})))
        check("validator reports missing video.mp4 as an error", rc_v == 1 and vdoc3.get("valid") is False)
        proc = helpers.run_tool("verify_dataset.py", str(neg_missing / "CM_000004"), "--format", "json")
        vd = json.loads(proc.stdout)
        out("verify: exit=%d status=%s errors=%s"
            % (proc.returncode, vd.get("status"), [e.get("code") for e in vd.get("errors", [])][:6]))
        check("verify reports missing video explicitly without crashing",
              proc.returncode != 0 and vd.get("status") == "failed"
              and any(e.get("code") == "E_VIDEO_MISSING" for e in vd.get("errors", []))
              and not vd.get("decode"))

        out("")
        out("== 6. negative: forged verified switch event (no actual frames) ==")
        neg_forged = tmp / "neg_forged"
        helpers.clone_sequence(switch_dir, neg_forged, "CM_000004")
        forged_dir = neg_forged / "CM_000004"

        def _forge(doc):
            ev = doc["events"][0]
            ev["verification_status"] = "verified"
            ev["actual_transition_start_frame"] = None
            ev["actual_transition_end_frame"] = None
            return doc

        helpers.mutate_json(forged_dir / "switch_events.json", _forge)
        rc_f, vdoc4, _ = run_json("validate_dataset.py", str(forged_dir), "--json")
        codes = sorted({e.get("code") for e in vdoc4.get("errors", [])})
        out("validate: exit=%d valid=%s error_codes=%s" % (rc_f, vdoc4.get("valid"), codes))
        check("forged 'verified' event without actual frames is rejected",
              rc_f == 1 and vdoc4.get("valid") is False and any("VERIFIED" in c or "ACTUAL" in c for c in codes))

        out("")
        out("== 7. build_dataset_index.py --check ==")
        rc, idx, _ = run_json("build_dataset_index.py", str(ds), "--check", "--json")
        out("exit=%d status=%s sequence_count=%s changed=%s" % (rc, idx.get("status"), idx.get("sequence_count"),
                                                               idx.get("changed")))
        check("dataset_index.csv is up to date", rc == 0 and idx.get("status") == "up_to_date")

        out("")
        out("== 8. export_dataset.py --format zip --verify + extract + validate + verify ==")
        out_zip = tmp / "export" / "dataset.zip"
        rc, exp, _ = run_json("export_dataset.py", str(ds), "-o", str(out_zip), "--verify", "--json")
        out("exit=%d ok=%s format=%s files=%s bytes=%s verified=%s"
            % (rc, exp.get("ok"), exp.get("format"), exp.get("files"), exp.get("bytes"),
               json.dumps(exp.get("verified"), ensure_ascii=False)))
        check("zip export succeeds and verifies", rc == 0 and exp.get("ok") is True
              and (exp.get("verified") or {}).get("ok") is True and out_zip.exists())
        with zipfile.ZipFile(out_zip) as zf:
            znames = zf.namelist()
            zbad = [n for n in znames if n.startswith("/") or ".." in n.replace("\\", "/").split("/")]
        out("zip entries: %d; bad path entries: %d; has dataset_index.csv: %s"
            % (len(znames), len(zbad), "dataset_index.csv" in znames))
        check("zip keeps CM_XXXXXX/... layout with dataset_index.csv", not zbad
              and all(any(n.startswith(nm + "/") for nm in names) for n in znames if n != "dataset_index.csv"))
        extract = tmp / "extracted"
        with zipfile.ZipFile(out_zip) as zf:
            zf.extractall(extract)
        rc, vdoc5, _ = run_json("validate_dataset.py", str(extract), "--json")
        out("validate extracted: exit=%d valid=%s" % (rc, vdoc5.get("valid")))
        check("extracted dataset validates", rc == 0 and vdoc5.get("valid") is True)
        rc, v6, _ = run_json("verify_dataset.py", str(extract), "--format", "json")
        st6 = {s["sequence_id"]: s["status"] for s in v6.get("sequences", [])}
        out("verify extracted: exit=%d summary=%s" % (rc, json.dumps(v6.get("summary", {}), ensure_ascii=False)))
        check("extracted dataset verifies with the same statuses",
              rc == 0 and st6 == statuses, str(st6))

        out("")
        out("== summary ==")
        passed = sum(1 for c in CHECKS if c)
        out("checks: %d/%d passed" % (passed, len(CHECKS)))
        return 0 if passed == len(CHECKS) else 1
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    rc = 1
    try:
        rc = main()
    except Exception:
        import traceback
        traceback.print_exc()
        LINES.append(traceback.format_exc())
    (RESULTS_DIR / "e2e_smoke.txt").write_text("\n".join(LINES) + "\n", encoding="utf-8")
    sys.exit(rc)
