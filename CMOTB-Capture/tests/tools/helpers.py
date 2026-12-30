#!/usr/bin/env python3
"""Synthetic fixture builders for the CMOTB Capture tool tests.

Everything created here is SYNTHETIC test data generated with ffmpeg's lavfi
sources.  Nothing in tests/tools/ is real camera evidence and nothing here may
be copied into evidence/ or a real dataset.

Fixtures are built from the *decoded* PTS/hashes of the generated video so the
valid fixture is internally consistent by construction.  Negative tests then
mutate one thing at a time.
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
CAPTURE_ROOT = TESTS_DIR.parents[1]  # .../CMOTB-Capture
TOOLS_DIR = CAPTURE_ROOT / "tools"
REPO_ROOT = CAPTURE_ROOT.parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import verify_dataset as vd  # noqa: E402

BASE_UTC = datetime(2026, 12, 30, 1, 2, 3, tzinfo=timezone.utc)
CAPTURED_AT = "2026-12-30T01:02:03.000Z"
CAPTURED_AT_LOCAL = "2026-12-30T09:02:03+08:00"
CAPTURE_DATE = "2026-12-30"
TIMEZONE = "Asia/Shanghai"
FPS = 15
WIDTH = 160
HEIGHT = 120

_TOOLS_CACHE = {}


def _find(candidates, env_name):
    for cand in candidates:
        if cand and Path(cand).is_file():
            return str(Path(cand))
    return shutil.which(env_name.lower().replace("ffmpeg", "ffmpeg").replace("ffprobe", "ffprobe"))


def tools():
    """Locate ffmpeg/ffprobe: arguments are not used in tests, we auto-detect.

    Resolution order: FFMPEG/FFPROBE env, repo tools/ffmpeg.exe,
    vendor ffmpeg .../bin, PATH.
    """
    if _TOOLS_CACHE:
        return _TOOLS_CACHE
    ffmpeg = os.environ.get("FFMPEG") or os.environ.get("CMOTB_FFMPEG")
    ffprobe = os.environ.get("FFPROBE") or os.environ.get("CMOTB_FFPROBE")
    cands = [
        ffmpeg,
        REPO_ROOT / "tools" / "ffmpeg.exe",
        REPO_ROOT / "tools" / "ffmpeg" / "bin" / "ffmpeg.exe",
    ]
    ffmpeg_path = next((str(c) for c in cands if c and Path(c).is_file()), None) or shutil.which("ffmpeg")
    pcands = [
        ffprobe,
        REPO_ROOT / "vendor" / "ffmpeg" / "verified-extracted" / "ffmpeg-9.0.2-essentials_build" / "bin" / "ffprobe.exe",
    ]
    # some layouts: <repo>/ffmpeg/... next to ffmpeg.exe's directory
    if ffmpeg_path:
        sib = Path(ffmpeg_path).with_name("ffprobe.exe")
        pcands.append(str(sib))
    ffprobe_path = next((str(c) for c in pcands if c and Path(c).is_file()), None) or shutil.which("ffprobe")
    _TOOLS_CACHE["ffmpeg"] = ffmpeg_path
    _TOOLS_CACHE["ffprobe"] = ffprobe_path
    return _TOOLS_CACHE


def ffmpeg_bin():
    t = tools()
    if not t["ffmpeg"]:
        raise RuntimeError("ffmpeg not found; set FFMPEG or place tools/ffmpeg.exe")
    return t["ffmpeg"]


def ffprobe_bin():
    t = tools()
    if not t["ffprobe"]:
        raise RuntimeError("ffprobe not found; set FFPROBE or vendor ffprobe")
    return t["ffprobe"]


def run(cmd, timeout=180):
    proc = subprocess.run(
        [str(c) for c in cmd],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            "command failed (%s): %s\n%s"
            % (proc.returncode, " ".join(str(c) for c in cmd), proc.stderr.decode("utf-8", "replace")[-2000:])
        )
    return proc


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def dump_json(path, doc):
    Path(path).write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _iso_z(dt):
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (dt.microsecond // 1000)


# ---------------------------------------------------------------------------
# Video generation
# ---------------------------------------------------------------------------


def make_video(video_path, variant="normal", *, fps=FPS, frames=30, width=WIDTH, height=HEIGHT):
    """Generate the small synthetic H.264/H.265 test clip for a variant."""
    video_path = Path(video_path)
    video_path.parent.mkdir(parents=True, exist_ok=True)
    ff = ffmpeg_bin()
    codec = "libx265" if variant == "h265" else "libx264"
    common_tail = [
        "-c:v",
        codec,
        "-preset",
        "ultrafast" if variant == "h265" else "veryfast",
        "-pix_fmt",
        "yuv420p",
        "-bf",
        "0",
        "-video_track_timescale",
        "90000",
        "-movflags",
        "+faststart",
        "-y",
        str(video_path),
    ]
    if variant == "h265":
        # bframes=0 keeps PTS == DTS order as the data contract assumes.
        common_tail = [
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-x265-params",
            "log-level=error:keyint=15:min-keyint=15:scenecut=0:bframes=0",
            "-tag:v",
            "hvc1",
            "-pix_fmt",
            "yuv420p",
            "-video_track_timescale",
            "90000",
            "-movflags",
            "+faststart",
            "-y",
            str(video_path),
        ]
    head = [ff, "-y", "-hide_banner", "-loglevel", "error", "-nostdin"]

    if variant == "frozen":
        # 10 moving frames, 6 nearly-static blue frames (x264 converges to
        # bit-identical frames after 1-2 frames => a frozen run of 4), 14 moving.
        dur = frames / fps
        cmd = head + [
            "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d:duration=%s" % (width, height, fps, dur),
            "-f", "lavfi", "-i", "color=c=blue:size=%dx%d:rate=%d:duration=0.4" % (width, height, fps),
            "-filter_complex",
            "[0:v]trim=start_frame=0:end_frame=10,setpts=PTS-STARTPTS,format=yuv420p[a];"
            "[1:v]trim=end_frame=6,setpts=PTS-STARTPTS,format=yuv420p[b];"
            "[0:v]trim=start_frame=16:end_frame=%d,setpts=PTS-STARTPTS,format=yuv420p[c];"
            "[a][b][c]concat=n=3:v=1:a=0[v]" % frames,
            "-map", "[v]",
            "-g", "15", "-keyint_min", "15", "-sc_threshold", "0",
        ] + common_tail
    elif variant == "pts_gap":
        dur = frames / fps
        # +0.5 s on frames with N>=15 => one visible PTS gap between frames 14 and 15.
        cmd = head + [
            "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d:duration=%s" % (width, height, fps, dur),
            "-vf", "format=yuv420p,setpts=PTS+gte(N\\,15)*0.5/TB",
            "-fps_mode", "passthrough",
            "-enc_time_base", "1/90000",
            "-g", "15", "-keyint_min", "15", "-sc_threshold", "0",
        ] + common_tail
    else:
        dur = frames / fps
        cmd = head + [
            "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d:duration=%s" % (width, height, fps, dur),
            "-vf", "format=yuv420p",
            "-g", "15", "-keyint_min", "15", "-sc_threshold", "0",
        ] + common_tail
    run(cmd)
    if not video_path.is_file() or video_path.stat().st_size == 0:
        raise RuntimeError("ffmpeg did not produce %s" % video_path)
    return video_path


# ---------------------------------------------------------------------------
# Sequence builder
# ---------------------------------------------------------------------------


def _base_metadata(seq_id, n, dur, fps, median, width, height, video_codec, mime, video_size, *, needs_check=False, switch=None):
    meta = {
        "schema_version": "1.0",
        "sequence_id": seq_id,
        "application_version": "0.1.0",
        "camera_model": "CS-C6CN-3B2WFR",
        "firmware_version": None,
        "firmware_source": None,
        "captured_at_utc": CAPTURED_AT,
        "captured_at_local": CAPTURED_AT_LOCAL,
        "capture_date": CAPTURE_DATE,
        "timezone": TIMEZONE,
        "operator_id": "OP01",
        "camera_ip": "169.254.31.179",
        "rtsp_port": 554,
        "stream_profile": "MAIN",
        "stream_path": "/h264_stream",
        "device_connection": "USB_ETHERNET_DIRECT",
        "operator_network": {"interface": "eth0", "local_ipv4": "169.254.31.178", "prefix_length": 16},
        "video_file": "video.mp4",
        "width": width,
        "height": height,
        "resolution": "%dx%d" % (width, height),
        "video_codec": video_codec,
        "video_codec_mime": mime,
        "time_base": "1/90000",
        "target_fps": FPS,
        "actual_average_fps": round(fps, 4),
        "total_frames": n,
        "duration_s": round(dur, 6),
        "frame_interval_median_ms": round(median, 3),
        "record_start_requested_at_utc": "2026-12-30T01:02:03.100Z",
        "first_frame_received_at_utc": "2026-12-30T01:02:04.000Z",
        "recording_stop_requested_at_utc": "2026-12-30T01:02:07.000Z",
        "initial_modality": None,
        "initial_modality_source": "unconfirmed",
        "last_requested_modality": None,
        "switch_count": 0,
        "verified_switch_count": 0,
        "modality_verification_status": "unverified",
        "target_category": "car",
        "scene_type": "outdoor_road",
        "lighting_environment": "night_ir",
        "capture_method": "MANUAL",
        "switching_mode": "MANUAL",
        "auto_plan": None,
        "storage_free_bytes_at_start": 10000000000,
        "storage_free_bytes_at_end": 9980000000,
        "video_size_bytes": video_size,
        "data_quality_status": "needs_check" if needs_check else "ok",
        "recording_integrity": "complete",
        "quality_report_file": "quality_report.json",
        "switch_events_file": "switch_events.json",
        "timestamps_file": "timestamps.csv",
        "capture_log_file": "capture.log",
        "notes": [],
    }
    if switch:
        meta.update(
            {
                "initial_modality": "RGB",
                "initial_modality_source": "operator_confirmed",
                "last_requested_modality": "NIR",
                "switch_count": 1,
                "verified_switch_count": 1,
                "modality_verification_status": "verified",
            }
        )
    return meta


def _switch_event(rel_command_s):
    return {
        "event_id": "SW_0001",
        "source": "MANUAL",
        "from_modality": "RGB",
        "requested_modality": "NIR",
        "user_click_timestamp": "2026-12-30T01:02:04.000Z",
        "user_click_monotonic_ms": 1000,
        "command_timestamp": "2026-12-30T01:02:04.400Z",
        "command_monotonic_ms": 1400,
        "response_timestamp": "2026-12-30T01:02:04.450Z",
        "response_monotonic_ms": 1450,
        "response_status": "OK",
        "response_latency_ms": 50.0,
        "video_frame_at_command": 6,
        "video_relative_command_s": round(rel_command_s, 6),
        "estimated_transition_start": 1.0,
        "estimated_transition_end": 1.4,
        "actual_transition_start_frame": 20,
        "actual_transition_end_frame": 24,
        "verification_status": "verified",
        "notes": "synthetic fixture: frames 20-24 marked verified by the test author (not real evidence)",
    }


def make_sequence(root, name="CM_000001", variant="normal", *, keep_index=False):
    """Create a complete, valid schema-1.0 synthetic sequence under root/name.

    Returns a dict with paths and generated facts.  Variants:
      normal | h265 | frozen | pts_gap | switch
    """
    root = Path(root)
    seq = root / name
    if seq.exists():
        shutil.rmtree(seq)
    seq.mkdir(parents=True)

    frames_n = 60 if variant == "switch" else 30
    make_video(seq / "video.mp4", variant, frames=frames_n)
    probe = vd.probe_video(ffprobe_bin(), seq / "video.mp4", 120)
    if not probe["ok"]:
        raise RuntimeError("fixture probe failed: %s" % probe.get("error"))
    dec = vd.decode_video(ffmpeg_bin(), seq / "video.mp4", 120, freeze_min_frames=2, gap_factor=1.5, nominal_ms=1000.0 / FPS)
    if dec["frame_count"] == 0 or dec["decode_errors"]:
        raise RuntimeError("fixture decode failed: frames=%s errs=%s" % (dec["frame_count"], dec["decode_errors"]))
    frames = dec["frames"]
    n = dec["frame_count"]
    pts = [f["pts_ticks"] for f in frames]
    first = pts[0]
    nominal = 1000.0 / FPS
    median = dec["frame_interval_median_ms"]
    gaps = dec["pts_gaps"]
    gap_to = {g["to_frame"]: g for g in gaps}

    # payload hashes: for frozen runs force repeats to hash like the previous row
    hashes = [f["md5"][:16] for f in frames]
    forced_dup = set()
    for run in dec["frozen_runs"]:
        for i in range(run["start_frame"] + 1, run["end_frame"] + 1):
            hashes[i] = hashes[i - 1]
            forced_dup.add(i)

    # keyframe flags from ffprobe packets (fallback: every 15th frame)
    kf = probe.get("packet_keyframes")
    if not kf or len(kf) != n:
        kf = [(i == 0 or i % 15 == 0) for i in range(n)]

    rows = []
    flags_by_row = []
    anomaly_counts = {}
    recv_base = 1700000000000
    for i in range(n):
        rel = (pts[i] - first) / 90000.0
        toks = []
        if i in gap_to:
            toks.append("pts_gap")
        if i in forced_dup and pts[i] > pts[i - 1]:
            toks.append("payload_duplicate")
        if i > 0 and pts[i] <= pts[i - 1]:
            toks.append("pts_non_monotonic")
            if pts[i] == pts[i - 1]:
                toks.append("pts_duplicate")
        flags_by_row.append(toks)
        for t in toks:
            anomaly_counts[t] = anomaly_counts.get(t, 0) + 1
        recv_ms = recv_base + i * 67
        recv_utc = _iso_z(BASE_UTC + timedelta(seconds=1.0 + i * 0.067))
        rows.append(
            {
                "frame_index": str(i),
                "source_pts": str(pts[i]),
                "source_dts": "",
                "time_base": "1/90000",
                "relative_timestamp": "%.6f" % rel,
                "receive_monotonic_timestamp": str(recv_ms),
                "receive_utc": recv_utc,
                "keyframe": "true" if kf[i] else "false",
                "au_size": str(1000 + i),
                "payload_sha256_16": hashes[i],
                "anomaly_flag": ";".join(toks),
            }
        )
    rel = [(pts[i] - first) / 90000.0 for i in range(n)]

    # timestamps.csv
    buf = io.StringIO(newline="")
    writer = csv.writer(buf, lineterminator="\n")
    import cmotb_common as cc

    writer.writerow(cc.TIMESTAMP_COLUMNS)
    for r in rows:
        writer.writerow([r[c] for c in cc.TIMESTAMP_COLUMNS])
    with open(seq / "timestamps.csv", "w", encoding="utf-8", newline="") as fh:
        fh.write(buf.getvalue())

    # switch_events.json
    events = []
    if variant == "switch":
        events = [_switch_event(rel[6])]
    events_doc = {"schema_version": "1.0", "sequence_id": name, "events": events}
    dump_json(seq / "switch_events.json", events_doc)

    # metadata.json
    codec_label = "H.265" if variant == "h265" else "H.264"
    mime = "video/hevc" if variant == "h265" else "video/avc"
    needs_check = variant in ("frozen", "pts_gap")
    meta = _base_metadata(
        name,
        n,
        dec["duration_s"],
        dec["actual_average_fps"],
        median,
        probe["video"]["width"],
        probe["video"]["height"],
        codec_label,
        mime,
        (seq / "video.mp4").stat().st_size,
        needs_check=needs_check,
        switch=(variant == "switch"),
    )
    dump_json(seq / "metadata.json", meta)

    # quality_report.json (on-device style: decode_errors/frozen_frames null)
    anomaly_details = {k: anomaly_counts.get(k, 0) for k in cc.ANOMALY_DETAIL_KEYS}
    timestamp_anomalies = sum(1 for t in flags_by_row if t)
    gap_rows = [
        {
            "from_frame": g["from_frame"],
            "to_frame": g["to_frame"],
            "gap_ms": round(g["gap_ms"], 3),
            "expected_ms": round(g["expected_ms"], 3),
        }
        for g in gaps
    ]
    if variant == "switch":
        switch_details = {
            "events": 1,
            "commands_sent": 1,
            "commands_ok": 1,
            "verified_switches": 1,
            "failed_or_unsent": 0,
        }
        switch_rate = 1.0
        switch_verification = "verified"
    else:
        switch_details = {"events": 0, "commands_sent": 0, "commands_ok": 0, "verified_switches": 0, "failed_or_unsent": 0}
        switch_rate = None
        switch_verification = "unverified"

    report = {
        "schema_version": "1.0",
        "sequence_id": name,
        "generated_at_utc": "2026-12-30T01:02:08.000Z",
        "generator": "cmotb-capture-android",
        "generator_version": "0.1.0",
        "verification_level": "on_device_stream_metrics",
        "total_frames": n,
        "actual_average_fps": round(dec["actual_average_fps"], 4),
        "duration_s": round(dec["duration_s"], 6),
        "rgb_phase_fps": None,
        "nir_phase_fps": None,
        "transition_phase_fps": None,
        "timestamp_anomalies": timestamp_anomalies,
        "timestamp_anomaly_details": anomaly_details,
        "decode_errors": None,
        "frozen_frames": None,
        "suspected_duplicate_frames": anomaly_counts.get("payload_duplicate", 0),
        "stream_interruptions": 0,
        "video_timestamp_gaps": gap_rows,
        "recording_integrity": "complete",
        "recording_integrity_details": {
            "clean_stop": True,
            "muxer_errors": 0,
            "network_lost": False,
            "storage_error": False,
            "truncated": False,
            "recovered_from_partial": False,
        },
        "modality_switch_command_success_rate": switch_rate,
        "modality_switch_verification": switch_verification,
        "modality_switch_details": switch_details,
        "notes": [
            "frozen_frames/decode_errors are not measured by the on-device receiver; run desktop verifier for decoded-frame analysis."
        ],
    }
    dump_json(seq / "quality_report.json", report)

    # capture.log: one well-formed line per required event class; no secrets.
    log_lines = [
        "2026-12-30T01:02:03.100Z INFO  rtsp        CONNECT eth0 -> 169.254.31.179:554",
        "2026-12-30T01:02:03.500Z INFO  rtsp        DESCRIBE ok: H.264 160x120",
        "2026-12-30T01:02:04.000Z INFO  recording   START wait_for_idr requested",
        "2026-12-30T01:02:04.100Z INFO  recording   first IDR received",
        "2026-12-30T01:02:07.000Z INFO  recording   STOP requested",
        "2026-12-30T01:02:07.900Z INFO  muxer       finalize ok",
    ]
    if variant == "switch":
        log_lines.insert(
            3,
            "2026-12-30T01:02:04.400Z INFO  control     MANUAL switch requested RGB -> NIR",
        )
    (seq / "capture.log").write_text("\n".join(log_lines) + "\n", encoding="utf-8")

    facts = {
        "seq_dir": seq,
        "root": root,
        "variant": variant,
        "sequence_id": name,
        "n": n,
        "fps": dec["actual_average_fps"],
        "duration_s": dec["duration_s"],
        "median_ms": median,
        "frozen_frames": dec["frozen_frames"],
        "frozen_runs": [(r["start_frame"], r["end_frame"]) for r in dec["frozen_runs"]],
        "gaps": [(g["from_frame"], g["to_frame"], g["gap_ms"]) for g in gaps],
        "timestamp_anomalies": timestamp_anomalies,
        "anomaly_counts": anomaly_counts,
        "payload_duplicate": anomaly_counts.get("payload_duplicate", 0),
        "keyframes": kf,
        "rel": rel,
        "pts": pts,
    }
    if not keep_index:
        pass
    return facts


def rebuild_index(root):
    """Build dataset_index.csv for a dataset root using tools/build_dataset_index.py."""
    import build_dataset_index as bdi

    return bdi.build_index(root)


def clone_sequence(src, dst_root, name=None):
    src = Path(src)
    dst_root = Path(dst_root)
    dst_root.mkdir(parents=True, exist_ok=True)
    dst = dst_root / (name or src.name)
    if dst.exists():
        shutil.rmtree(dst)
    shutil.copytree(src, dst)
    return dst


def make_dataset(root, specs):
    """specs: list of (name, variant) tuples.  Returns {name: facts}."""
    root = Path(root)
    if root.exists():
        shutil.rmtree(root)
    root.mkdir(parents=True)
    facts = {}
    for name, variant in specs:
        facts[name] = make_sequence(root, name, variant)
    rebuild_index(root)
    return facts


def mutate_json(path, fn):
    """Load JSON, apply fn(doc) in place, write it back."""
    doc = load_json(path)
    res = fn(doc)
    if res is not None:
        doc = res
    dump_json(path, doc)
    return doc


def run_tool(script, *args, timeout=300, env=None):
    """Run CMOTB-Capture/tools/<script> with the current Python and capture output.

    Uses ``cwd=CAPTURE_ROOT`` so relative tool paths and default ffmpeg/ffprobe
    discovery behave exactly as for a user invoking the tool from the repo.
    """
    import subprocess

    cmd = [sys.executable, str(TOOLS_DIR / script)] + [str(a) for a in args]
    return subprocess.run(
        cmd,
        cwd=str(CAPTURE_ROOT),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        env=env,
    )


def run_tool_json(script, *args, timeout=300, env=None):
    """Like run_tool but parse stdout as JSON.  Returns (CompletedProcess, doc)."""
    proc = run_tool(script, *args, timeout=timeout, env=env)
    try:
        doc = json.loads(proc.stdout)
    except Exception as exc:  # noqa: BLE001 - surface the raw output for debugging
        raise AssertionError(
            "%s did not print valid JSON (%s); exit=%s\\nstdout=%r\\nstderr=%r"
            % (script, exc, proc.returncode, proc.stdout[-2000:], proc.stderr[-2000:])
        )
    return proc, doc


if __name__ == "__main__":
    # tiny manual smoke: python helpers.py <outdir>
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else (TESTS_DIR / "_tmp" / "manual")
    facts = make_dataset(out, [("CM_000001", "normal"), ("CM_000002", "frozen")])
    print(json.dumps({k: {"n": v["n"], "frozen": v["frozen_frames"]} for k, v in facts.items()}, indent=2))
