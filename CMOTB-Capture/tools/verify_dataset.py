#!/usr/bin/env python3
"""CMOTB Capture decode-level dataset verifier.

For each sequence it runs:

  ffprobe  - container/stream facts: codec, width/height, rational frame rate,
             duration, container frame count, nb_read_frames (via -count_frames)
  ffmpeg   - *decodes* video.mp4 to rawvideo and emits per-frame PTS + MD5 via
             `-enc_time_base 1/90000 -fps_mode passthrough -f framemd5 -`
             (`-copyts` is not used, but the 1/90000 output timebase + passthrough
             keeps the original PTS spacing; without -enc_time_base the rawvideo
             muxer silently duplicates frames to fill PTS gaps.)

It then measures:
  actual decoded frame count / average FPS / duration (same formula as the data
  contract: (last_pts - first_pts)/90000 + median adjacent interval)
  frozen frames  = repeated decoded-frame MD5 in a run of >= --freeze-min-frames
                   consecutive frames whose PTS strictly advances ("frozen_frames"
                   counts every repeated frame after the first of each run)
  decode errors  = number of non-empty diagnostic lines ffmpeg wrote at -v error
  PTS gaps       = interval > gap_factor * max(nominal, running median) after at
                   least 3 prior positive intervals (same function as validator)
  non-monotonic / duplicate PTS

and cross-checks decoded PTS against timestamps.csv (relative time), frame counts
against metadata/report/CSV/container, width/height/codec/duration/FPS against
metadata, keyframe flags against ffprobe packet flags (warning only), and the
existing quality_report.

`--write` (only with --write) rewrites quality_report.json as a decode_verified
report: the previous report is first backed up byte-for-byte to
quality_report.on_device.json (never overwritten once present), the original
object is kept in `on_device_report`, and the decoded measurements fill
total_frames/actual_average_fps/duration_s/decode_errors/frozen_frames plus a
`decode_verification` provenance block.  Video and timestamps.csv are never
modified.  Without --write nothing on disk is changed.

Modality evidence (`modality_evidence`): verified switch events / annotations
with actual_transition_start_frame/end_frame are the ONLY boundaries used to
derive phase FPS.  command_timestamp, video_frame_at_command and
estimated_transition_* are never treated as real transition frames.  If no
usable verified frames exist no phase FPS is derived.

Exit codes: 0 = no errors (warnings allowed unless --strict), 1 = verification
errors (or warnings under --strict), 2 = usage error.  A corrupt/truncated
video is reported as a structured status, never a traceback.
"""

from __future__ import annotations

import argparse
import csv
import io
import json
import math
import os
import re
import subprocess
import sys
from pathlib import Path

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from cmotb_common import (  # noqa: E402
    ANOMALY_DETAIL_KEYS,
    ANOMALY_VOCAB,
    CODEC_NAME_TO_LABEL,
    QUALITY_REPORT_REQUIRED_FIELDS,
    SCHEMA_VERSION,
    SEQUENCE_DIR_RE,
    TIMESTAMP_COLUMNS,
    TOOL_GENERATOR,
    TOOL_VERSION,
    VIDEO_CODEC_MIME,
    ToolNotFound,
    analyze_pts,
    atomic_write_bytes,
    atomic_write_text,
    ffmpeg_version,
    is_int,
    is_number,
    is_utc_datetime,
    median_value,
    parse_flag_set,
    parse_iso8601,
    resolve_tool,
    utc_now_iso,
)

TOOL_NAME = "verify_dataset"
DEFAULT_FREEZE_MIN_FRAMES = 2
DEFAULT_GAP_FACTOR = 1.5
DEFAULT_PTS_TOLERANCE_MS = 2.0
DEFAULT_TIMEOUT_S = 300.0
MAX_MESSAGES_PER_CODE = 25

DECODE_NOTE_PREFIX = "decode_verification:"

# Error codes are E_*; warning codes are W_* (the text renderer derives severity
# from the prefix).  See docs/quality-tools.md for the full list.
E_TOOL_MISSING = "E_TOOL_MISSING"
E_TOOL_TIMEOUT = "E_TOOL_TIMEOUT"
E_VIDEO_MISSING = "E_VIDEO_MISSING"
E_METADATA_MISSING = "E_METADATA_MISSING"
E_METADATA_INVALID = "E_METADATA_INVALID"
E_FFPROBE_FAILED = "E_FFPROBE_FAILED"
E_NO_VIDEO_STREAM = "E_NO_VIDEO_STREAM"
E_DECODE_FAILED = "E_DECODE_FAILED"
E_DECODE_ERRORS = "E_DECODE_ERRORS"
E_NO_DECODED_FRAMES = "E_NO_DECODED_FRAMES"
E_FRAMEMD5_PARSE = "E_FRAMEMD5_PARSE"
E_FRAME_COUNT_MISMATCH = "E_FRAME_COUNT_MISMATCH"
E_REPORT_FRAME_COUNT_MISMATCH = "E_REPORT_FRAME_COUNT_MISMATCH"
E_CSV_FRAME_COUNT_MISMATCH = "E_CSV_FRAME_COUNT_MISMATCH"
E_CONTAINER_FRAME_COUNT_MISMATCH = "E_CONTAINER_FRAME_COUNT_MISMATCH"
E_PROBE_FRAME_COUNT_MISMATCH = "E_PROBE_FRAME_COUNT_MISMATCH"
E_RESOLUTION_MISMATCH = "E_RESOLUTION_MISMATCH"
E_CODEC_MISMATCH = "E_CODEC_MISMATCH"
E_METADATA_DURATION_MISMATCH = "E_METADATA_DURATION_MISMATCH"
E_METADATA_FPS_MISMATCH = "E_METADATA_FPS_MISMATCH"
E_REPORT_DURATION_MISMATCH = "E_REPORT_DURATION_MISMATCH"
E_REPORT_FPS_MISMATCH = "E_REPORT_FPS_MISMATCH"
E_VIDEO_SIZE_MISMATCH = "E_VIDEO_SIZE_MISMATCH"
E_CSV_PTS_MISMATCH = "E_CSV_PTS_MISMATCH"
E_CSV_GAP_SET_MISMATCH = "E_CSV_GAP_SET_MISMATCH"
E_TIMESTAMPS_CSV_INVALID = "E_TIMESTAMPS_CSV_INVALID"
E_WRITE_NO_REPORT = "E_WRITE_NO_REPORT"
E_WRITE_INVALID_REPORT = "E_WRITE_INVALID_REPORT"
E_WRITE_NOT_ATTEMPTED = "E_WRITE_NOT_ATTEMPTED"
E_WRITE_FAILED = "E_WRITE_FAILED"
E_INTERNAL = "E_INTERNAL"

W_METADATA_FIELD_NULL = "W_METADATA_FIELD_NULL"
W_QUALITY_REPORT_MISSING = "W_QUALITY_REPORT_MISSING"
W_QUALITY_REPORT_INVALID = "W_QUALITY_REPORT_INVALID"
W_REPORT_GAP_LIST_DIFF = "W_REPORT_GAP_LIST_DIFF"
W_REPORT_FROZEN_DIFF = "W_REPORT_FROZEN_DIFF"
W_REPORT_DECODE_ERRORS_DIFF = "W_REPORT_DECODE_ERRORS_DIFF"
W_KEYFRAME_FLAG_MISMATCH = "W_KEYFRAME_FLAG_MISMATCH"
W_RECORDING_INTEGRITY_INCOMPLETE = "W_RECORDING_INTEGRITY_INCOMPLETE"
W_FROZEN_FRAMES_DETECTED = "W_FROZEN_FRAMES_DETECTED"
W_PTS_GAPS_DETECTED = "W_PTS_GAPS_DETECTED"
W_PTS_NON_MONOTONIC = "W_PTS_NON_MONOTONIC"
W_PTS_DUPLICATE = "W_PTS_DUPLICATE"
W_FRAMEMD5_TIMEBASE = "W_FRAMEMD5_TIMEBASE"
W_FRAMEMD5_HEADER_MISSING = "W_FRAMEMD5_HEADER_MISSING"
W_PROBE_DURATION_DIFF = "W_PROBE_DURATION_DIFF"
W_FFMPEG_VERSION_UNKNOWN = "W_FFMPEG_VERSION_UNKNOWN"
W_EVENT_VERIFIED_WITHOUT_FRAMES_IGNORED = "W_EVENT_VERIFIED_WITHOUT_FRAMES_IGNORED"
W_MODALITY_PHASES_UNDERIVED = "W_MODALITY_PHASES_UNDERIVED"
W_PHASE_FPS_UNVERIFIED = "W_PHASE_FPS_UNVERIFIED"
W_ANNOTATION_IGNORED = "W_ANNOTATION_IGNORED"
W_METADATA_TOTAL_FRAMES_NULL = "W_METADATA_TOTAL_FRAMES_NULL"
W_METADATA_DURATION_NULL = "W_METADATA_DURATION_NULL"
W_METADATA_FPS_NULL = "W_METADATA_FPS_NULL"
W_EXTRA_AUDIO_STREAMS = "W_EXTRA_AUDIO_STREAMS"
W_MESSAGES_SUPPRESSED = "W_MESSAGES_SUPPRESSED"


# ---------------------------------------------------------------------------
# Message collector
# ---------------------------------------------------------------------------


class Messages:
    def __init__(self, sequence_id=None):
        self.sequence_id = sequence_id
        self.errors = []
        self.warnings = []
        self._seen = {}
        self._suppressed = 0

    def _add(self, severity, code, message, **extra):
        key = (severity, code)
        self._seen[key] = self._seen.get(key, 0) + 1
        if self._seen[key] > MAX_MESSAGES_PER_CODE:
            self._suppressed += 1
            return
        item = {"code": code, "message": message}
        if self.sequence_id:
            item["sequence_id"] = self.sequence_id
        for k, v in extra.items():
            if v is not None:
                item[k] = v
        if severity == "error":
            self.errors.append(item)
        else:
            self.warnings.append(item)

    def error(self, code, message, **extra):
        self._add("error", code, message, **extra)

    def warning(self, code, message, **extra):
        self._add("warning", code, message, **extra)

    def finish(self):
        if self._suppressed:
            extra = {"suppressed_count": self._suppressed}
            if self.sequence_id:
                extra["sequence_id"] = self.sequence_id
            self.warnings.append(
                {"code": W_MESSAGES_SUPPRESSED, "message": "同类消息过多，已折叠 %d 条" % self._suppressed, **extra}
            )
            self._suppressed = 0
        return self.errors, self.warnings


# ---------------------------------------------------------------------------
# Small parsers / helpers
# ---------------------------------------------------------------------------


def _num(value):
    if value is None:
        return None
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        return float(value) if math.isfinite(value) else None
    if isinstance(value, str):
        text = value.strip()
        if not text or text.upper() in ("N/A", "NA", "UNKNOWN"):
            return None
        try:
            v = float(text)
        except ValueError:
            return None
        return v if math.isfinite(v) else None
    return None


def _int(value):
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str) and re.fullmatch(r"[+-]?\d+", value.strip()):
        return int(value.strip())
    return None


def _frac(value):
    """Parse an ffprobe rational such as '15/1' or '675/52' to float."""
    if value is None:
        return None
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return float(value)
    text = str(value).strip()
    m = re.fullmatch(r"([+-]?\d+)\s*/\s*(\d+)", text)
    if m:
        den = int(m.group(2))
        if den == 0:
            return None
        return int(m.group(1)) / den
    return _num(text)


def _close(a, b, abs_tol=0.05, rel_tol=0.005):
    try:
        fa, fb = float(a), float(b)
    except (TypeError, ValueError):
        return False
    return abs(fa - fb) <= max(abs_tol, rel_tol * max(abs(fa), abs(fb)))


def _safe_meta_video_name(meta, seq_dir):
    raw = meta.get("video_file") if isinstance(meta, dict) else None
    if not isinstance(raw, str) or not raw.strip():
        return "video.mp4", False
    text = raw.replace("\\", "/")
    p = Path(raw)
    if p.is_absolute() or re.match(r"^[A-Za-z]:", raw) or text.startswith("/") or ".." in p.parts:
        return None, False
    try:
        (seq_dir / raw).resolve().relative_to(seq_dir.resolve())
    except (ValueError, OSError):
        return None, False
    return text, True


def _run_command(cmd, timeout_s):
    """Run a subprocess without raising.  Returns a result dict."""
    started = None
    try:
        import time

        started = time.monotonic()
        proc = subprocess.run(
            cmd,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout_s,
        )
        elapsed = time.monotonic() - started
        return {
            "returncode": proc.returncode,
            "stdout": proc.stdout.decode("utf-8", errors="replace"),
            "stderr": proc.stderr.decode("utf-8", errors="replace"),
            "timed_out": False,
            "timeout_s": timeout_s,
            "duration_s": round(elapsed, 3),
            "spawn_error": None,
        }
    except subprocess.TimeoutExpired as exc:
        out = exc.stdout.decode("utf-8", errors="replace") if isinstance(exc.stdout, bytes) else (exc.stdout or "")
        err = exc.stderr.decode("utf-8", errors="replace") if isinstance(exc.stderr, bytes) else (exc.stderr or "")
        return {
            "returncode": None,
            "stdout": out,
            "stderr": err,
            "timed_out": True,
            "timeout_s": timeout_s,
            "duration_s": None,
            "spawn_error": None,
        }
    except (FileNotFoundError, PermissionError, OSError) as exc:
        return {
            "returncode": None,
            "stdout": "",
            "stderr": "",
            "timed_out": False,
            "timeout_s": timeout_s,
            "duration_s": None,
            "spawn_error": "%s: %s" % (type(exc).__name__, exc),
        }


# ---------------------------------------------------------------------------
# ffprobe
# ---------------------------------------------------------------------------


def probe_video(ffprobe, video_path, timeout_s):
    """Return the probe block.  Never raises."""
    out = {
        "ok": False,
        "ffprobe": str(ffprobe) if ffprobe else None,
        "version": ffmpeg_version(ffprobe) if ffprobe else "",
        "error": None,
        "stderr": "",
        "format": None,
        "video": None,
        "audio_stream_count": 0,
        "container_nb_frames": None,
        "probe_read_frames": None,
        "packet_keyframes": None,
        "packet_count": None,
    }
    if not ffprobe:
        out["error"] = "ffprobe not found"
        return out
    cmd = [
        str(ffprobe),
        "-v",
        "error",
        "-print_format",
        "json",
        "-show_format",
        "-show_streams",
        "-count_frames",
        str(video_path),
    ]
    res = _run_command(cmd, timeout_s)
    if res["timed_out"]:
        out["error"] = "ffprobe timed out after %ss" % timeout_s
        return out
    if res["spawn_error"]:
        out["error"] = res["spawn_error"]
        return out
    out["stderr"] = res["stderr"][:4000]
    if res["returncode"] != 0:
        out["error"] = "ffprobe exit %s" % res["returncode"]
        return out
    try:
        doc = json.loads(res["stdout"])
    except (ValueError, TypeError) as exc:
        out["error"] = "ffprobe JSON parse error: %s" % exc
        return out
    if not isinstance(doc, dict):
        out["error"] = "ffprobe JSON is not an object"
        return out
    streams = doc.get("streams") if isinstance(doc.get("streams"), list) else []
    video = None
    audio_count = 0
    for st in streams:
        if not isinstance(st, dict):
            continue
        if st.get("codec_type") == "video":
            if st.get("disposition", {}).get("attached_pic") == 1:
                continue
            if video is None:
                video = st
        elif st.get("codec_type") == "audio":
            audio_count += 1
    out["audio_stream_count"] = audio_count
    if video is None:
        out["error"] = "no video stream found"
        return out
    fmt = doc.get("format") if isinstance(doc.get("format"), dict) else {}
    out["format"] = {
        "format_name": fmt.get("format_name"),
        "duration_s": _num(fmt.get("duration")),
        "size_bytes": _int(fmt.get("size")),
        "bit_rate": _int(fmt.get("bit_rate")),
        "nb_streams": _int(fmt.get("nb_streams")),
        "start_time_s": _num(fmt.get("start_time")),
    }
    out["video"] = {
        "index": video.get("index"),
        "codec_name": video.get("codec_name"),
        "codec_long_name": video.get("codec_long_name"),
        "profile": video.get("profile"),
        "width": video.get("width") if is_int(video.get("width")) else None,
        "height": video.get("height") if is_int(video.get("height")) else None,
        "coded_width": video.get("coded_width") if is_int(video.get("coded_width")) else None,
        "coded_height": video.get("coded_height") if is_int(video.get("coded_height")) else None,
        "pix_fmt": video.get("pix_fmt"),
        "avg_frame_rate": video.get("avg_frame_rate"),
        "avg_frame_rate_s": _frac(video.get("avg_frame_rate")),
        "r_frame_rate": video.get("r_frame_rate"),
        "r_frame_rate_s": _frac(video.get("r_frame_rate")),
        "time_base": video.get("time_base"),
        "start_time_s": _num(video.get("start_time")),
        "duration_s": _num(video.get("duration")),
        "nb_frames": _int(video.get("nb_frames")),
        "nb_read_frames": _int(video.get("nb_read_frames")),
        "bit_rate": _int(video.get("bit_rate")),
        "has_b_frames": _int(video.get("has_b_frames")),
    }
    out["container_nb_frames"] = out["video"]["nb_frames"]
    out["probe_read_frames"] = out["video"]["nb_read_frames"]
    out["ok"] = True

    # keyframe flags from packet headers (cheap, no extra decode); used only for
    # a warning-level cross-check of timestamps.csv keyframe column.
    try:
        kres = _run_command(
            [
                str(ffprobe),
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "packet=flags",
                "-of",
                "csv=p=0",
                str(video_path),
            ],
            timeout_s,
        )
        if not kres["timed_out"] and not kres["spawn_error"] and kres["returncode"] == 0:
            flags = []
            for line in kres["stdout"].splitlines():
                token = line.strip().split(",")[0].strip()
                if not token:
                    continue
                flags.append("K" in token)
            if flags:
                out["packet_keyframes"] = flags
                out["packet_count"] = len(flags)
    except Exception:
        pass
    return out


# ---------------------------------------------------------------------------
# ffmpeg decode -> per-frame PTS + MD5
# ---------------------------------------------------------------------------


def decode_video(ffmpeg, video_path, timeout_s, freeze_min_frames=2, gap_factor=1.5, nominal_ms=None):
    """Decode the whole video to rawvideo and parse framemd5 output.

    Returns a dict that always has: ran, completed, timed_out, spawn_error,
    returncode, frames, frame_count, decode_errors, decode_error_lines, ...
    """
    out = {
        "ran": False,
        "completed": False,
        "timed_out": False,
        "spawn_error": None,
        "ffmpeg": str(ffmpeg) if ffmpeg else None,
        "version": ffmpeg_version(ffmpeg) if ffmpeg else "",
        "command": None,
        "returncode": None,
        "stderr": "",
        "duration_s_elapsed": None,
        "decode_errors": None,
        "decode_error_lines": [],
        "parse_errors": 0,
        "tb": None,
        "dimensions": None,
        "frames": [],
        "frame_count": 0,
        "first_pts_s": None,
        "last_pts_s": None,
        "span_s": None,
        "duration_s": None,
        "actual_average_fps": None,
        "frame_interval_median_ms": None,
        "pts_gaps": [],
        "non_monotonic_frames": [],
        "duplicate_pts_frames": [],
        "frozen_frames": None,
        "frozen_runs": [],
        "freeze_min_frames": freeze_min_frames,
        "gap_factor": gap_factor,
        "nominal_interval_ms": nominal_ms,
        "median_for_duration_ms": None,
    }
    if not ffmpeg:
        out["spawn_error"] = "ffmpeg not found"
        return out
    cmd = [
        str(ffmpeg),
        "-hide_banner",
        "-nostdin",
        "-nostats",
        "-v",
        "error",
        "-i",
        str(video_path),
        "-map",
        "0:v:0",
        "-an",
        "-sn",
        "-dn",
        "-enc_time_base",
        "1/90000",
        "-fps_mode",
        "passthrough",
        "-f",
        "framemd5",
        "-",
    ]
    out["command"] = " ".join('"%s"' % c if " " in c else c for c in cmd)
    res = _run_command(cmd, timeout_s)
    out["duration_s_elapsed"] = res.get("duration_s")
    if res["spawn_error"]:
        out["spawn_error"] = res["spawn_error"]
        return out
    out["ran"] = True
    out["returncode"] = res["returncode"]
    out["timed_out"] = res["timed_out"]
    out["stderr"] = res["stderr"][:8000]
    out["completed"] = not res["timed_out"]

    stderr_lines = [ln for ln in res["stderr"].splitlines() if ln.strip()]
    out["decode_errors"] = len(stderr_lines)
    out["decode_error_lines"] = stderr_lines[:20]

    # ---- parse framemd5 ----
    tb_num, tb_den = 90000, 1
    tb_parsed = False
    dims = None
    frames = []
    parse_errors = 0
    for raw_line in res["stdout"].splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("#"):
            m = re.match(r"#tb\s+0:\s*(\d+)/(\d+)", line)
            if m and int(m.group(2)) != 0:
                tb_num, tb_den = int(m.group(1)), int(m.group(2))
                tb_parsed = True
            m = re.match(r"#dimensions\s+0:\s*(\d+)x(\d+)", line)
            if m:
                dims = (int(m.group(1)), int(m.group(2)))
            continue
        parts = [p.strip() for p in line.split(",")]
        if len(parts) != 6:
            parse_errors += 1
            continue
        try:
            stream_idx = int(parts[0])
            pts = int(parts[2])
            hash_hex = parts[5].lower()
        except (ValueError, IndexError):
            parse_errors += 1
            continue
        if stream_idx != 0 or not re.fullmatch(r"[0-9a-f]{32}", hash_hex):
            parse_errors += 1
            continue
        pts_s = pts * (tb_num / tb_den)
        ticks = int(round(pts_s * 90000.0))
        frames.append({"frame_index": len(frames), "pts_ticks": ticks, "pts_s": round(pts_s, 6), "md5": hash_hex})

    out["parse_errors"] = parse_errors
    out["tb"] = "%d/%d" % (tb_num, tb_den)
    out["dimensions"] = list(dims) if dims else None
    out["frames"] = frames
    out["frame_count"] = len(frames)

    if frames:
        pts_ticks = [f["pts_ticks"] for f in frames]
        pts_info = analyze_pts(pts_ticks, nominal_interval_ms=nominal_ms, gap_factor=gap_factor)
        out["first_pts_s"] = pts_info["first_pts_s"]
        out["last_pts_s"] = pts_info["last_pts_s"]
        out["span_s"] = pts_info["span_s"]
        out["duration_s"] = pts_info["duration_s"]
        out["actual_average_fps"] = pts_info["actual_average_fps"]
        out["frame_interval_median_ms"] = pts_info["median_interval_ms"]
        out["median_for_duration_ms"] = pts_info["median_for_duration_ms"]
        out["pts_gaps"] = pts_info["gaps"]
        out["non_monotonic_frames"] = pts_info["non_monotonic_frames"]
        out["duplicate_pts_frames"] = pts_info["duplicate_pts_frames"]

    # ---- frozen runs: consecutive identical decoded MD5 with PTS strictly increasing ----
    if frames:
        runs = []
        run_start = 0
        run_len = 1
        for i in range(1, len(frames)):
            same_hash = frames[i]["md5"] == frames[i - 1]["md5"]
            increasing = frames[i]["pts_ticks"] > frames[i - 1]["pts_ticks"]
            if same_hash and increasing:
                run_len += 1
            else:
                if run_len >= freeze_min_frames:
                    runs.append((run_start, run_len))
                run_start = i
                run_len = 1
        if run_len >= freeze_min_frames:
            runs.append((run_start, run_len))
        frozen_runs = []
        frozen_total = 0
        for start, length in runs:
            end = start + length - 1
            frozen_total += length - 1
            frozen_runs.append(
                {
                    "start_frame": start,
                    "end_frame": end,
                    "length": length,
                    "frozen_frames": length - 1,
                    "start_pts_s": frames[start]["pts_s"],
                    "end_pts_s": frames[end]["pts_s"],
                    "duration_ms": round((frames[end]["pts_ticks"] - frames[start]["pts_ticks"]) / 90.0, 3),
                    "md5": frames[start]["md5"],
                }
            )
        out["frozen_runs"] = frozen_runs
        out["frozen_frames"] = frozen_total
        out["freeze_min_frames"] = freeze_min_frames

    return out


# ---------------------------------------------------------------------------
# Lightweight readers (full structural validation belongs to validate_dataset.py)
# ---------------------------------------------------------------------------


def read_metadata(seq_dir: Path):
    path = seq_dir / "metadata.json"
    if not path.is_file():
        return None, "missing"
    try:
        data = path.read_bytes()
        if data.startswith(b"\xef\xbb\xbf"):
            data = data[3:]
        doc = json.loads(data.decode("utf-8"))
    except (OSError, UnicodeDecodeError, ValueError) as exc:
        return None, str(exc)
    if not isinstance(doc, dict):
        return None, "metadata.json is not an object"
    return doc, None


def read_events(seq_dir: Path, meta=None):
    name = "switch_events.json"
    if isinstance(meta, dict) and isinstance(meta.get("switch_events_file"), str):
        raw = meta["switch_events_file"]
        if raw and ".." not in Path(raw).parts and not Path(raw).is_absolute():
            name = raw
    path = seq_dir / name
    if not path.is_file():
        return None, "missing"
    try:
        data = path.read_bytes()
        if data.startswith(b"\xef\xbb\xbf"):
            data = data[3:]
        doc = json.loads(data.decode("utf-8"))
    except (OSError, UnicodeDecodeError, ValueError) as exc:
        return None, str(exc)
    if not isinstance(doc, dict):
        return None, "switch_events.json is not an object"
    return doc, None


def read_annotations(seq_dir: Path):
    path = seq_dir / "annotations.json"
    if not path.is_file():
        return None
    try:
        data = path.read_bytes()
        if data.startswith(b"\xef\xbb\xbf"):
            data = data[3:]
        doc = json.loads(data.decode("utf-8"))
    except (OSError, UnicodeDecodeError, ValueError):
        return None
    return doc if isinstance(doc, dict) else None


def read_timestamps(seq_dir: Path, meta=None):
    """Minimal timestamps.csv parser for cross-checks.  Not a validator."""
    name = "timestamps.csv"
    if isinstance(meta, dict) and isinstance(meta.get("timestamps_file"), str):
        raw = meta["timestamps_file"]
        if raw and ".." not in Path(raw).parts and not Path(raw).is_absolute():
            name = raw
    path = seq_dir / name
    out = {
        "exists": False,
        "ok": False,
        "error": None,
        "rows": [],
        "row_count": 0,
        "anomaly_row_count": 0,
        "anomaly_counts": {},
        "payload_duplicate_count": 0,
        "stream_discontinuity_count": 0,
    }
    if not path.is_file():
        out["error"] = "timestamps.csv missing"
        return out
    out["exists"] = True
    try:
        data = path.read_bytes()
        if data.startswith(b"\xef\xbb\xbf"):
            data = data[3:]
        text = data.decode("utf-8")
        rows = list(csv.reader(io.StringIO(text, newline="")))
    except (OSError, UnicodeDecodeError, csv.Error) as exc:
        out["error"] = str(exc)
        return out
    if not rows or rows[0] != TIMESTAMP_COLUMNS:
        out["error"] = "header does not match the 11-column schema 1.0 header"
        # still count data rows so frame-count cross-checks can run
        out["row_count"] = sum(1 for r in rows[1:] if any(c.strip() for c in r)) if rows else 0
        return out
    parsed = []
    bad = 0
    anomaly_counts = {}
    for idx, r in enumerate(rows[1:]):
        if not any(c.strip() for c in r):
            continue
        if len(r) != len(TIMESTAMP_COLUMNS):
            bad += 1
            continue
        try:
            frame_index = int(r[0].strip())
            pts = int(r[1].strip())
            rel = float(r[4].strip())
            kf = r[7].strip().lower() == "true"
            if r[7].strip().lower() not in ("true", "false"):
                raise ValueError("keyframe")
            flags = set(parse_flag_set(r[10]))
        except (ValueError, IndexError):
            bad += 1
            continue
        parsed.append(
            {
                "frame_index": frame_index,
                "source_pts": pts,
                "relative": rel,
                "keyframe": kf,
                "flags": flags,
                "payload_hash": r[9].strip(),
            }
        )
        if flags:
            out["anomaly_row_count"] += 1
            for token in flags:
                anomaly_counts[token] = anomaly_counts.get(token, 0) + 1
    out["rows"] = parsed
    out["row_count"] = len(rows[1:]) if not any(not any(c.strip() for c in r) for r in rows[1:]) else len(parsed) + bad
    out["row_count"] = len(parsed) + bad
    out["anomaly_counts"] = anomaly_counts
    out["payload_duplicate_count"] = anomaly_counts.get("payload_duplicate", 0)
    out["stream_discontinuity_count"] = anomaly_counts.get("stream_discontinuity", 0)
    if bad:
        out["error"] = "%d malformed data row(s)" % bad
    out["ok"] = bad == 0 and len(parsed) > 0
    return out


def read_quality_report(seq_dir: Path, meta=None):
    name = "quality_report.json"
    if isinstance(meta, dict) and isinstance(meta.get("quality_report_file"), str):
        raw = meta["quality_report_file"]
        if raw and ".." not in Path(raw).parts and not Path(raw).is_absolute():
            name = raw
    path = seq_dir / name
    out = {"exists": False, "ok": False, "error": None, "doc": None, "bytes": None, "path": path, "name": name}
    if not path.is_file():
        out["error"] = "missing"
        return out
    out["exists"] = True
    try:
        raw = path.read_bytes()
        out["bytes"] = raw
        text = raw[3:].decode("utf-8") if raw.startswith(b"\xef\xbb\xbf") else raw.decode("utf-8")
        doc = json.loads(text)
    except (OSError, UnicodeDecodeError, ValueError) as exc:
        out["error"] = str(exc)
        return out
    if not isinstance(doc, dict):
        out["error"] = "quality_report.json is not an object"
        return out
    out["doc"] = doc
    out["ok"] = True
    return out


# ---------------------------------------------------------------------------
# Modality evidence: ONLY verified actual transition frames define boundaries
# ---------------------------------------------------------------------------

_NEVER_AS_BOUNDARY = [
    "command_timestamp",
    "command_monotonic_ms",
    "response_timestamp",
    "video_frame_at_command",
    "video_relative_command_s",
    "estimated_transition_start",
    "estimated_transition_end",
]


def _valid_frame_range(a, b, n):
    return is_int(a) and is_int(b) and 0 <= a <= b and (n is None or b < n)


def derive_modality_evidence(meta, events_doc, annotations, frames, duration_s, median_ms, nominal_ms):
    """Merge verified events + annotation overrides; derive phase FPS from actual
    frame ranges only.  Never uses command/estimated times as phase boundaries.

    Returns a dict; ``usable`` tells whether phase FPS could be derived.
    """
    out = {
        "method": (
            "verified switch_events actual_transition_start_frame/end_frame (or annotations.json "
            "transitions for those events); command_timestamp / video_frame_at_command / "
            "estimated_transition_* are never used as transition frames"
        ),
        "ignored_as_transition_boundaries": list(_NEVER_AS_BOUNDARY),
        "event_count": 0,
        "verified_events": [],
        "unverified_events": [],
        "phases": None,
        "phase_fps": {"rgb": None, "nir": None, "transition": None},
        "usable": False,
        "reason": None,
    }
    n = len(frames) if frames else None
    evs = []
    if isinstance(events_doc, dict) and isinstance(events_doc.get("events"), list):
        evs = [e for e in events_doc["events"] if isinstance(e, dict)]
    out["event_count"] = len(evs)
    ann_map = {}
    if isinstance(annotations, dict) and isinstance(annotations.get("transitions"), list):
        for tr in annotations["transitions"]:
            if isinstance(tr, dict) and isinstance(tr.get("event_id"), str):
                ann_map[tr["event_id"]] = tr

    for ev in evs:
        eid = ev.get("event_id")
        src = "switch_events"
        ast = ev.get("actual_transition_start_frame")
        aen = ev.get("actual_transition_end_frame")
        vstat = ev.get("verification_status")
        tr = ann_map.get(eid) if isinstance(eid, str) else None
        if tr is not None:
            ta, tb = tr.get("actual_transition_start_frame"), tr.get("actual_transition_end_frame")
            tv = tr.get("verification_status")
            if _valid_frame_range(ta, tb, n):
                ast, aen, src = ta, tb, "annotations.json"
                if isinstance(tv, str) and tv in ("unverified", "verified", "failed"):
                    vstat = tv
            elif tv is not None or ta is not None or tb is not None:
                # malformed annotation cannot be used
                tr = None
        is_verified = vstat == "verified" and _valid_frame_range(ast, aen, n)
        entry = {
            "event_id": eid,
            "from_modality": ev.get("from_modality"),
            "requested_modality": ev.get("requested_modality"),
            "actual_transition_start_frame": ast if is_verified else None,
            "actual_transition_end_frame": aen if is_verified else None,
            "verification_status": vstat,
            "boundary_source": src if is_verified else None,
        }
        if is_verified:
            out["verified_events"].append(entry)
        else:
            out["unverified_events"].append(entry)

    if not out["verified_events"]:
        out["reason"] = "no verified event with valid actual_transition frames; phase FPS not derived"
        return out

    # initial modality (must be evidenced)
    init = meta.get("initial_modality") if isinstance(meta, dict) else None
    if init not in ("RGB", "NIR"):
        cand = out["verified_events"][0].get("from_modality")
        init = cand if cand in ("RGB", "NIR") else None
    if init is None:
        out["reason"] = "initial modality is unknown; phase FPS not derived"
        return out
    if n is None or n == 0:
        out["reason"] = "no decoded frames; phase FPS not derived"
        return out

    verified = sorted(
        out["verified_events"],
        key=lambda e: (e["actual_transition_start_frame"], e["actual_transition_end_frame"]),
    )
    phases = []
    cursor = 0
    current = init
    for e in verified:
        a, b = e["actual_transition_start_frame"], e["actual_transition_end_frame"]
        req = e.get("requested_modality")
        frm = e.get("from_modality")
        if req not in ("RGB", "NIR"):
            out["reason"] = "verified event %r has requested_modality=%r; cannot label phase" % (e.get("event_id"), req)
            return out
        if frm in ("RGB", "NIR") and frm != current:
            out["reason"] = "event %r from_modality=%r conflicts with current=%r" % (e.get("event_id"), frm, current)
            return out
        if a < cursor or b < a or b >= n:
            out["reason"] = "verified transition %r has overlapping/out-of-range frames [%d,%d]" % (e.get("event_id"), a, b)
            return out
        if a > cursor:
            phases.append({"type": current, "start_frame": cursor, "end_frame": a - 1})
        phases.append({"type": "TRANSITION", "start_frame": a, "end_frame": b})
        current = req
        cursor = b + 1
    if cursor <= n - 1:
        phases.append({"type": current, "start_frame": cursor, "end_frame": n - 1})

    # compute per-phase FPS using the same duration formula as the data contract
    fps = {k: [] for k in ("RGB", "NIR", "TRANSITION")}
    median_s = (median_ms / 1000.0) if median_ms is not None else (
        (nominal_ms / 1000.0) if nominal_ms is not None else None
    )
    for ph in phases:
        a, b = ph["start_frame"], ph["end_frame"]
        cnt = b - a + 1
        if median_s is None:
            out["reason"] = "no median frame interval available; phase FPS not derived"
            return out
        if a == b:
            dur = median_s
        else:
            dur = (frames[b]["pts_ticks"] - frames[a]["pts_ticks"]) / 90000.0 + median_s
        if dur <= 0:
            out["reason"] = "non-positive phase duration; phase FPS not derived"
            return out
        ph["frames"] = cnt
        ph["duration_s"] = round(dur, 6)
        ph["fps"] = round(cnt / dur, 4)
        fps[ph["type"]].append((cnt, dur))

    def _agg(items):
        if not items:
            return None
        tcount = sum(c for c, _ in items)
        tdur = sum(d for _, d in items)
        return round(tcount / tdur, 4) if tdur > 0 else None

    out["phases"] = phases
    out["phase_fps"] = {"rgb": _agg(fps["RGB"]), "nir": _agg(fps["NIR"]), "transition": _agg(fps["TRANSITION"])}
    out["usable"] = True
    out["frame_count"] = n
    out["initial_modality"] = init
    return out


# ---------------------------------------------------------------------------
# Report writing
# ---------------------------------------------------------------------------


def _integrity_details_fallback():
    return {
        "clean_stop": None,
        "muxer_errors": None,
        "network_lost": None,
        "storage_error": None,
        "truncated": None,
        "recovered_from_partial": None,
    }


def _switch_details_from_events(events_doc):
    if not isinstance(events_doc, dict) or not isinstance(events_doc.get("events"), list):
        return None
    evs = [e for e in events_doc["events"] if isinstance(e, dict)]
    statuses = [e.get("response_status") if isinstance(e.get("response_status"), str) else "" for e in evs]
    vers = [e.get("verification_status") if isinstance(e.get("verification_status"), str) else "" for e in evs]
    sent = sum(1 for s in statuses if not s.startswith("NOT_SENT"))
    ok = sum(1 for s in statuses if s == "OK")
    verified = sum(1 for v in vers if v == "verified")
    n = len(evs)
    return {
        "events": n,
        "commands_sent": sent,
        "commands_ok": ok,
        "verified_switches": verified,
        "failed_or_unsent": n - ok,
        "success_rate": (ok / sent) if sent else None,
    }


def _build_decode_verified_report(
    *,
    old,
    meta,
    seq_id,
    csv_info,
    events_doc,
    decode,
    probe,
    modality,
    generated_at,
    thresholds,
    old_errors,
    old_warnings,
):
    """Return the new report dict.  ``old`` is the previous quality_report object."""
    n = decode["frame_count"]
    measured_duration = decode["duration_s"] if n > 0 else None
    measured_fps = decode["actual_average_fps"] if n > 0 else None
    frozen = decode["frozen_frames"] if n > 0 else None
    decode_errors = decode["decode_errors"] if decode["ran"] else None

    new = dict(old) if isinstance(old, dict) else {}

    def old_int(key):
        return old.get(key) if isinstance(old, dict) and is_int(old.get(key)) else None

    new["schema_version"] = SCHEMA_VERSION
    new["sequence_id"] = (meta.get("sequence_id") if isinstance(meta.get("sequence_id"), str) else None) or seq_id
    new["generated_at_utc"] = generated_at
    new["generator"] = TOOL_GENERATOR
    new["generator_version"] = TOOL_VERSION
    new["verification_level"] = "decode_verified"
    new["total_frames"] = n
    new["actual_average_fps"] = measured_fps
    new["duration_s"] = measured_duration

    # phase FPS: use derived-from-verified-frames when usable, otherwise keep
    # the old values (never derive from command timestamps).
    for key, mkey in (
        ("rgb_phase_fps", "rgb"),
        ("nir_phase_fps", "nir"),
        ("transition_phase_fps", "transition"),
    ):
        derived = modality.get("phase_fps", {}).get(mkey) if modality.get("usable") else None
        if derived is not None:
            new[key] = derived
        else:
            old_val = old.get(key) if isinstance(old, dict) else None
            new[key] = old_val if is_number(old_val) and old_val > 0 else None

    if csv_info.get("ok"):
        new["timestamp_anomalies"] = csv_info["anomaly_row_count"]
        new["timestamp_anomaly_details"] = {k: csv_info["anomaly_counts"].get(k, 0) for k in ANOMALY_DETAIL_KEYS}
        new["suspected_duplicate_frames"] = csv_info["payload_duplicate_count"]
    else:
        new["timestamp_anomalies"] = old_int("timestamp_anomalies")
        old_details = old.get("timestamp_anomaly_details") if isinstance(old, dict) else None
        new["timestamp_anomaly_details"] = old_details if isinstance(old_details, dict) else {}
        new["suspected_duplicate_frames"] = old_int("suspected_duplicate_frames")

    new["decode_errors"] = decode_errors
    new["frozen_frames"] = frozen

    if n > 0:
        new["video_timestamp_gaps"] = [
            {
                "from_frame": g["from_frame"],
                "to_frame": g["to_frame"],
                "gap_ms": g["gap_ms"],
                "expected_ms": g["expected_ms"],
            }
            for g in decode["pts_gaps"]
        ]
    else:
        old_gaps = old.get("video_timestamp_gaps") if isinstance(old, dict) else None
        new["video_timestamp_gaps"] = old_gaps if isinstance(old_gaps, list) else []

    stream_interruptions = old_int("stream_interruptions")
    if stream_interruptions is None:
        stream_interruptions = csv_info.get("stream_discontinuity_count", 0) if csv_info.get("ok") else None
    new["stream_interruptions"] = stream_interruptions

    integrity = meta.get("recording_integrity") if isinstance(meta.get("recording_integrity"), str) else None
    if integrity is None:
        integrity = old.get("recording_integrity") if isinstance(old, dict) and isinstance(old.get("recording_integrity"), str) else "incomplete"
    new["recording_integrity"] = integrity
    old_details = old.get("recording_integrity_details") if isinstance(old, dict) else None
    new["recording_integrity_details"] = old_details if isinstance(old_details, dict) else _integrity_details_fallback()

    counts = _switch_details_from_events(events_doc)
    if counts is not None:
        new["modality_switch_details"] = {
            "events": counts["events"],
            "commands_sent": counts["commands_sent"],
            "commands_ok": counts["commands_ok"],
            "verified_switches": counts["verified_switches"],
            "failed_or_unsent": counts["failed_or_unsent"],
        }
        new["modality_switch_command_success_rate"] = counts["success_rate"]
    else:
        old_details = old.get("modality_switch_details") if isinstance(old, dict) else None
        new["modality_switch_details"] = old_details if isinstance(old_details, dict) else {
            "events": 0,
            "commands_sent": 0,
            "commands_ok": 0,
            "verified_switches": 0,
            "failed_or_unsent": 0,
        }
        old_rate = old.get("modality_switch_command_success_rate") if isinstance(old, dict) else None
        new["modality_switch_command_success_rate"] = old_rate if is_number(old_rate) else None

    mv = meta.get("modality_verification_status") if isinstance(meta.get("modality_verification_status"), str) else None
    if mv not in ("unverified", "partially_verified", "verified"):
        mv = old.get("modality_switch_verification") if isinstance(old, dict) and isinstance(old.get("modality_switch_verification"), str) else "unverified"
    new["modality_switch_verification"] = mv

    old_notes = old.get("notes") if isinstance(old, dict) and isinstance(old.get("notes"), list) else []
    notes = [note for note in old_notes if not (isinstance(note, str) and note.startswith(DECODE_NOTE_PREFIX))]
    notes.append(
        "%s decoded %d frame(s) with ffmpeg framemd5; frozen_frames=%s (consecutive identical decoded-frame MD5, PTS strictly increasing, runs>=%d); decode_errors=%s (ffmpeg -v error diagnostic lines). on-device report preserved in quality_report.on_device.json."
        % (DECODE_NOTE_PREFIX, n, frozen, thresholds["freeze_min_frames"], decode_errors)
    )
    new["notes"] = notes
    new["on_device_report"] = new.get("on_device_report") if isinstance(new.get("on_device_report"), dict) else old

    new["decode_verification"] = {
        "tool": TOOL_NAME,
        "tool_version": TOOL_VERSION,
        "verified_at_utc": generated_at,
        "verification_level": "decode_verified",
        "method": {
            "frames_hashes": "ffmpeg -v error -i video.mp4 -map 0:v:0 -an -sn -dn -enc_time_base 1/90000 -fps_mode passthrough -f framemd5 -",
            "decode_errors": "non-empty diagnostic lines from ffmpeg at -v error during the decode; 0 means ffmpeg emitted none",
            "frozen_frames": "count of repeated frames after the first in runs of >= freeze_min_frames consecutive frames with identical decoded-frame MD5 and strictly increasing PTS",
            "pts_gap": "adjacent PTS diff > gap_factor * max(nominal interval, running median); running median enabled after >=3 prior positive intervals",
            "duration_formula": "(last_pts - first_pts)/90000 + median adjacent interval",
            "csv_compare": "decoded PTS (relative to first decoded PTS) vs timestamps.csv relative_timestamp; tolerance pts_tolerance_ms",
        },
        "thresholds": thresholds,
        "measured": {
            "decoded_frames": n,
            "duration_s": measured_duration,
            "actual_average_fps": measured_fps,
            "frame_interval_median_ms": decode["frame_interval_median_ms"],
            "decode_errors": decode_errors,
            "frozen_frames": frozen,
            "pts_gap_count": len(decode["pts_gaps"]) if n > 0 else None,
            "non_monotonic_frames": decode["non_monotonic_frames"] if n > 0 else [],
            "duplicate_pts_frames": decode["duplicate_pts_frames"] if n > 0 else [],
            "frozen_runs": decode["frozen_runs"] if n > 0 else [],
        },
        "probe": {
            "codec_name": (probe.get("video") or {}).get("codec_name"),
            "width": (probe.get("video") or {}).get("width"),
            "height": (probe.get("video") or {}).get("height"),
            "container_nb_frames": probe.get("container_nb_frames"),
            "nb_read_frames": probe.get("probe_read_frames"),
            "avg_frame_rate": (probe.get("video") or {}).get("avg_frame_rate"),
            "r_frame_rate": (probe.get("video") or {}).get("r_frame_rate"),
            "duration_s": (probe.get("format") or {}).get("duration_s"),
        },
        "modality_evidence": {
            "usable": bool(modality.get("usable")),
            "reason": modality.get("reason"),
            "method": modality.get("method"),
            "verified_events": modality.get("verified_events", []),
            "phases": modality.get("phases"),
            "phase_fps": modality.get("phase_fps"),
            "ignored_as_transition_boundaries": modality.get("ignored_as_transition_boundaries", []),
        },
        "checks": {
            "error_count": len(old_errors),
            "warning_count": len(old_warnings),
            "error_codes": sorted({e.get("code") for e in old_errors if e.get("code")}),
            "warning_codes": sorted({w.get("code") for w in old_warnings if w.get("code")}),
        },
    }
    # make sure all contract-required top-level keys exist
    for key in QUALITY_REPORT_REQUIRED_FIELDS:
        if key not in new:
            new[key] = None
    return new


def write_verified_report(seq_dir, old_report, new_report, backup_path: Path, report_path: Path, old_bytes):
    """Back up the original report (once) and atomically write the new report.

    Returns a dict describing what happened.  Raises OSError on failure.
    """
    backup_preexisting = backup_path.is_file()
    original = None
    if backup_preexisting:
        try:
            original = json.loads(backup_path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError):
            original = None
    if not backup_preexisting:
        odr = old_report.get("on_device_report") if isinstance(old_report, dict) else None
        if isinstance(odr, dict):
            original = odr
            backup_bytes = (json.dumps(odr, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        else:
            original = old_report if isinstance(old_report, dict) else None
            backup_bytes = old_bytes
        atomic_write_bytes(backup_path, backup_bytes)

    if not isinstance(original, dict):
        if isinstance(old_report, dict):
            original = old_report
        else:
            original = {}
    # keep the on-device original object in the new report
    new_report["on_device_report"] = original

    text = json.dumps(new_report, ensure_ascii=False, indent=2) + "\n"
    atomic_write_text(report_path, text)
    return {
        "written": True,
        "path": str(report_path),
        "backup_path": str(backup_path),
        "backup_preexisting": backup_preexisting,
        "on_device_report_preserved": True,
        "verification_level": "decode_verified",
        "generator": TOOL_GENERATOR,
    }


# ---------------------------------------------------------------------------
# One sequence
# ---------------------------------------------------------------------------


def _empty_result(seq_dir: Path):
    return {
        "tool": TOOL_NAME,
        "tool_version": TOOL_VERSION,
        "schema_version": SCHEMA_VERSION,
        "scope": "sequence",
        "verification_level": "decode_verified",
        "sequence_id": seq_dir.name,
        "path": str(seq_dir),
        "status": "failed",
        "passed": False,
        "errors": [],
        "warnings": [],
        "measured": {},
        "probe": None,
        "decode": None,
        "comparisons": {},
        "modality_evidence": None,
        "write": None,
    }


def verify_sequence(seq_dir, *, ffmpeg, ffprobe, write=False, freeze_min_frames=2, gap_factor=1.5,
                    pts_tolerance_ms=2.0, timeout_s=300.0, generated_at=None):
    """Verify a single sequence directory.  Returns a JSON-serialisable result."""
    seq_dir = Path(seq_dir)
    result = _empty_result(seq_dir)
    msgs = Messages(seq_dir.name)
    generated_at = generated_at or utc_now_iso()

    if not seq_dir.is_dir():
        msgs.error(E_VIDEO_MISSING, "序列目录不存在：%s" % seq_dir)
        result["errors"], result["warnings"] = msgs.finish()
        return result

    meta, meta_err = read_metadata(seq_dir)
    if meta is None:
        if meta_err == "missing":
            msgs.error(E_METADATA_MISSING, "缺少 metadata.json，无法交叉核对元数据")
        else:
            msgs.error(E_METADATA_INVALID, "metadata.json 无法解析：%s" % meta_err)
        meta = {}
    seq_id = meta.get("sequence_id") if isinstance(meta.get("sequence_id"), str) and meta["sequence_id"] else seq_dir.name
    msgs.sequence_id = seq_id
    result["sequence_id"] = seq_id

    video_name, safe_name = _safe_meta_video_name(meta, seq_dir)
    if video_name is None:
        msgs.error(E_VIDEO_MISSING, "metadata.video_file 为非法相对路径，拒绝读取")
        video_path = seq_dir / "video.mp4"
    else:
        video_path = seq_dir / video_name
    result["video_file"] = str(video_path)
    if not video_path.is_file():
        msgs.error(E_VIDEO_MISSING, "缺少视频文件 %s" % video_path.name)
        result["errors"], result["warnings"] = msgs.finish()
        result["status"] = "failed"
        result["passed"] = False
        return result

    # ---- tools ----
    if not ffmpeg:
        msgs.error(E_TOOL_MISSING, "未找到 ffmpeg；请用 --ffmpeg、环境变量 FFMPEG 或仓库 tools/ffmpeg.exe")
    if not ffprobe:
        msgs.error(E_TOOL_MISSING, "未找到 ffprobe；请用 --ffprobe、环境变量 FFPROBE 或 vendor/.../bin/ffprobe.exe")
    if not ffmpeg or not ffprobe:
        result["errors"], result["warnings"] = msgs.finish()
        result["passed"] = False
        result["status"] = "failed"
        if write:
            msgs.error(E_WRITE_NOT_ATTEMPTED, "未执行解码，拒绝写入 decode_verified 报告")
            result["errors"], result["warnings"] = msgs.finish()
            result["write"] = {"written": False, "reason": "decode not attempted"}
        return result

    target_fps = meta.get("target_fps") if is_number(meta.get("target_fps")) and meta.get("target_fps", 0) > 0 else None
    nominal_ms = (1000.0 / target_fps) if target_fps else None

    # ---- probe ----
    probe = probe_video(ffprobe, video_path, timeout_s)
    result["probe"] = probe
    probe_video_info = probe.get("video") or {}
    if not probe["ok"]:
        err = probe.get("error") or "unknown"
        if "timed out" in err:
            msgs.error(E_TOOL_TIMEOUT, "ffprobe 超时（%ss）：%s" % (timeout_s, err))
        else:
            msgs.error(E_FFPROBE_FAILED, "ffprobe 失败：%s%s" % (err, ("；" + probe["stderr"].strip().splitlines()[-1][:300]) if probe.get("stderr", "").strip() else ""))
    else:
        if probe.get("audio_stream_count", 0) > 0:
            msgs.warning(W_EXTRA_AUDIO_STREAMS, "视频容器还存在 %d 个音频流（schema 只约定视频）" % probe["audio_stream_count"])

    # ---- decode ----
    decode = decode_video(
        ffmpeg,
        video_path,
        timeout_s,
        freeze_min_frames=freeze_min_frames,
        gap_factor=gap_factor,
        nominal_ms=nominal_ms,
    )
    result["decode"] = decode
    frames = decode["frames"]
    n = decode["frame_count"]

    if decode.get("spawn_error") or (decode.get("timed_out") and not decode["ran"]):
        msgs.error(E_TOOL_MISSING, "无法启动 ffmpeg：%s" % (decode.get("spawn_error") or "unknown"))
    elif decode["timed_out"]:
        msgs.error(E_TOOL_TIMEOUT, "ffmpeg 解码超时（%ss），未完成" % timeout_s)
    elif not decode["ran"]:
        msgs.error(E_DECODE_FAILED, "ffmpeg 未能执行")
    else:
        if decode["returncode"] not in (0, None) or decode["parse_errors"] > 0:
            msgs.error(E_DECODE_FAILED, "ffmpeg 解码返回码 %s，framemd5 解析失败 %d 行" % (decode["returncode"], decode["parse_errors"]))
        if decode["parse_errors"] > 0:
            msgs.error(E_FRAMEMD5_PARSE, "framemd5 输出有 %d 行无法解析" % decode["parse_errors"])
        if decode["decode_errors"] and decode["decode_errors"] > 0:
            msgs.error(
                E_DECODE_ERRORS,
                "ffmpeg 解码时在 -v error 级别输出 %d 行诊断（示例：%s）"
                % (decode["decode_errors"], " | ".join(decode["decode_error_lines"][:3])[:400]),
                lines=min(decode["decode_errors"], 20),
            )
        if n == 0:
            msgs.error(E_NO_DECODED_FRAMES, "未能从 video.mp4 解码出任何视频帧")
        if decode["tb"] != "1/90000":
            msgs.warning(W_FRAMEMD5_TIMEBASE, "framemd5 输出时基为 %s（期望 1/90000，已按实际时基换算）" % decode["tb"])
        if decode.get("dimensions") is None and n > 0:
            msgs.warning(W_FRAMEMD5_HEADER_MISSING, "framemd5 输出缺少 #dimensions 头")

    # ---- load CSV / events / report / annotations ----
    csv_info = read_timestamps(seq_dir, meta)
    if not csv_info["exists"]:
        msgs.error(E_TIMESTAMPS_CSV_INVALID, "缺少 timestamps.csv，无法与解码 PTS 交叉核对")
    elif not csv_info["ok"]:
        msgs.error(E_TIMESTAMPS_CSV_INVALID, "timestamps.csv 无法用于交叉核对：%s" % (csv_info.get("error") or "invalid"))
    events_doc, events_err = read_events(seq_dir, meta)
    annotations = read_annotations(seq_dir)
    report_info = read_quality_report(seq_dir, meta)
    old_report = report_info["doc"] if report_info["ok"] else None
    if not report_info["exists"]:
        msgs.warning(W_QUALITY_REPORT_MISSING, "缺少 quality_report.json；将跳过报告一致性核对（--write 也不会创建它）")
    elif not report_info["ok"]:
        msgs.warning(W_QUALITY_REPORT_INVALID, "quality_report.json 无法解析：%s" % report_info.get("error"))
    report_path = report_info["path"]

    comparisons = {}

    # ---- metadata presence warnings for key fields ----
    if isinstance(meta, dict) and meta:
        if meta.get("total_frames") is None:
            msgs.warning(W_METADATA_TOTAL_FRAMES_NULL, "metadata.total_frames 为 null，无法核对帧数")
        if meta.get("duration_s") is None:
            msgs.warning(W_METADATA_DURATION_NULL, "metadata.duration_s 为 null，无法核对时长")
        if meta.get("actual_average_fps") is None:
            msgs.warning(W_METADATA_FPS_NULL, "metadata.actual_average_fps 为 null，无法核对帧率")

    decode_completed = decode["ran"] and not decode["timed_out"]
    decoded_usable = decode_completed

    # ---- probe vs metadata ----
    if probe["ok"]:
        pv = probe["video"]
        pw, ph = pv.get("width"), pv.get("height")
        mw, mh = meta.get("width"), meta.get("height")
        res_comp = {"probe_width": pw, "probe_height": ph, "metadata_width": mw, "metadata_height": mh}
        if is_int(mw) and is_int(mh):
            if mw != pw or mh != ph:
                msgs.error(
                    E_RESOLUTION_MISMATCH,
                    "解码容器分辨率 %sx%s 与 metadata.width x height=%dx%d 不一致" % (pw, ph, mw, mh),
                )
                res_comp["ok"] = False
            else:
                res_comp["ok"] = True
        else:
            msgs.warning(W_METADATA_FIELD_NULL, "metadata.width/height 为 null，但视频可解析为 %sx%s" % (pw, ph))
            res_comp["ok"] = None
        mres = meta.get("resolution")
        if isinstance(mres, str) and mres and pw is not None and ph is not None and mres != "%dx%d" % (pw, ph):
            msgs.error(E_RESOLUTION_MISMATCH, "metadata.resolution=%r 与容器分辨率 %dx%d 不一致" % (mres, pw, ph))
            res_comp["ok"] = False
        comparisons["resolution"] = res_comp

        codec_name = pv.get("codec_name")
        codec_label = CODEC_NAME_TO_LABEL.get((codec_name or "").lower())
        mcodec = meta.get("video_codec")
        codec_comp = {"probe_codec_name": codec_name, "probe_codec_label": codec_label, "metadata_video_codec": mcodec}
        if isinstance(mcodec, str) and mcodec:
            if codec_label != mcodec:
                msgs.error(E_CODEC_MISMATCH, "ffprobe codec_name=%r 对应 %r，而 metadata.video_codec=%r" % (codec_name, codec_label, mcodec))
                codec_comp["ok"] = False
            else:
                codec_comp["ok"] = True
        else:
            msgs.warning(W_METADATA_FIELD_NULL, "metadata.video_codec 为 null，但 ffprobe 识别为 %r" % codec_name)
            codec_comp["ok"] = None
        mmime = meta.get("video_codec_mime")
        if isinstance(mmime, str) and mmime and codec_label in VIDEO_CODEC_MIME:
            if mmime != VIDEO_CODEC_MIME[codec_label]:
                msgs.error(E_CODEC_MISMATCH, "metadata.video_codec_mime=%r 与容器编码 %r 不匹配" % (mmime, codec_label))
                codec_comp["ok"] = False
        comparisons["codec"] = codec_comp

        # duration / fps from container avg_frame_rate (informational; decoded measurement is authoritative)
        comparisons["container"] = {
            "format_duration_s": (probe.get("format") or {}).get("duration_s"),
            "avg_frame_rate": pv.get("avg_frame_rate"),
            "avg_frame_rate_s": pv.get("avg_frame_rate_s"),
            "r_frame_rate": pv.get("r_frame_rate"),
            "start_time_s": pv.get("start_time_s"),
            "nb_frames": probe.get("container_nb_frames"),
            "nb_read_frames": probe.get("probe_read_frames"),
            "has_b_frames": pv.get("has_b_frames"),
            "pix_fmt": pv.get("pix_fmt"),
        }
        if pv.get("has_b_frames") and pv["has_b_frames"] > 0:
            msgs.warning(
                "W_BFRAMES_DETECTED",
                "ffprobe 报告 has_b_frames=%d；schema 假定无 B 帧，source_pts 顺序可能与显示顺序不同" % pv["has_b_frames"],
            )

    if decoded_usable and probe["ok"]:
        pv = probe["video"]
        # container frame count (from MP4 headers) vs decoded
        cnb = probe.get("container_nb_frames")
        if is_int(cnb) and cnb > 0 and cnb != n:
            msgs.error(
                E_CONTAINER_FRAME_COUNT_MISMATCH,
                "容器声明 nb_frames=%d，但实际解码出 %d 帧（可能被截断/损坏）" % (cnb, n),
            )
        rnb = probe.get("probe_read_frames")
        if is_int(rnb) and rnb != n:
            msgs.error(
                E_PROBE_FRAME_COUNT_MISMATCH,
                "ffprobe -count_frames 读出 %d 帧，但实际解码出 %d 帧" % (rnb, n),
            )
        # decoded dimensions vs ffprobe and vs metadata
        dims = decode.get("dimensions")
        if dims and pv.get("width") is not None and dims != [pv.get("width"), pv.get("height")]:
            msgs.warning(
                "W_DECODED_DIMENSION_DIFF",
                "framemd5 维度 %dx%d 与 ffprobe %sx%s 不一致" % (dims[0], dims[1], pv.get("width"), pv.get("height")),
            )

    # ---- decoded measurements vs metadata / report / CSV ----
    if decoded_usable:
        measured_duration = decode["duration_s"] if n > 0 else None
        measured_fps = decode["actual_average_fps"] if n > 0 else None
        result["measured"] = {
            "decoded_frames": n,
            "duration_s": measured_duration,
            "actual_average_fps": measured_fps,
            "frame_interval_median_ms": decode["frame_interval_median_ms"],
            "decode_errors": decode["decode_errors"],
            "frozen_frames": decode["frozen_frames"] if n > 0 else None,
            "frozen_run_count": len(decode["frozen_runs"]),
            "pts_gap_count": len(decode["pts_gaps"]) if n > 0 else None,
            "non_monotonic_count": len(decode["non_monotonic_frames"]) if n > 0 else None,
            "duplicate_pts_count": len(decode["duplicate_pts_frames"]) if n > 0 else None,
            "first_pts_s": decode["first_pts_s"],
            "last_pts_s": decode["last_pts_s"],
            "container_nb_frames": probe.get("container_nb_frames") if probe.get("ok") else None,
            "ffprobe_read_frames": probe.get("probe_read_frames") if probe.get("ok") else None,
            "width": ((probe.get("video") or {}).get("width") if probe.get("ok") else None),
            "height": ((probe.get("video") or {}).get("height") if probe.get("ok") else None),
            "codec_name": ((probe.get("video") or {}).get("codec_name") if probe.get("ok") else None),
        }

        # frame counts
        fc = {"decoded": n}
        if isinstance(meta, dict) and is_int(meta.get("total_frames")):
            fc["metadata"] = meta["total_frames"]
            if meta["total_frames"] != n:
                msgs.error(
                    E_FRAME_COUNT_MISMATCH,
                    "实际解码 %d 帧，与 metadata.total_frames=%d 不一致" % (n, meta["total_frames"]),
                )
        if csv_info["exists"]:
            fc["timestamps_csv"] = csv_info["row_count"]
            if csv_info["ok"] and csv_info["row_count"] != n:
                msgs.error(
                    E_CSV_FRAME_COUNT_MISMATCH,
                    "实际解码 %d 帧，与 timestamps.csv 数据行数 %d 不一致" % (n, csv_info["row_count"]),
                )
        if old_report is not None and is_int(old_report.get("total_frames")):
            fc["quality_report_old"] = old_report["total_frames"]
            if old_report["total_frames"] != n:
                msgs.error(
                    E_REPORT_FRAME_COUNT_MISMATCH,
                    "实际解码 %d 帧，与旧 quality_report.total_frames=%d 不一致" % (n, old_report["total_frames"]),
                )
        if probe.get("ok"):
            fc["probe_container_nb_frames"] = probe.get("container_nb_frames")
            fc["probe_nb_read_frames"] = probe.get("probe_read_frames")
        comparisons["frame_count"] = fc

        # duration / fps vs metadata and old report
        dc = {"decoded_duration_s": measured_duration, "decoded_actual_average_fps": measured_fps}
        if isinstance(meta, dict) and is_number(meta.get("duration_s")):
            dc["metadata_duration_s"] = meta["duration_s"]
            if measured_duration is not None and not _close(meta["duration_s"], measured_duration, abs_tol=0.05, rel_tol=0.002):
                msgs.error(
                    E_METADATA_DURATION_MISMATCH,
                    "实际解码时长 %.6f s 与 metadata.duration_s=%r 不一致" % (measured_duration, meta["duration_s"]),
                )
        if isinstance(meta, dict) and is_number(meta.get("actual_average_fps")):
            dc["metadata_actual_average_fps"] = meta["actual_average_fps"]
            if measured_fps is not None and not _close(meta["actual_average_fps"], measured_fps, abs_tol=0.05, rel_tol=0.005):
                msgs.error(
                    E_METADATA_FPS_MISMATCH,
                    "实际解码平均 FPS %.4f 与 metadata.actual_average_fps=%r 不一致" % (measured_fps, meta["actual_average_fps"]),
                )
        if old_report is not None and is_number(old_report.get("duration_s")):
            dc["report_duration_s"] = old_report["duration_s"]
            if measured_duration is not None and not _close(old_report["duration_s"], measured_duration, abs_tol=0.05, rel_tol=0.002):
                msgs.error(
                    E_REPORT_DURATION_MISMATCH,
                    "实际解码时长 %.6f s 与旧 quality_report.duration_s=%r 不一致" % (measured_duration, old_report["duration_s"]),
                )
        if old_report is not None and is_number(old_report.get("actual_average_fps")):
            dc["report_actual_average_fps"] = old_report["actual_average_fps"]
            if measured_fps is not None and not _close(old_report["actual_average_fps"], measured_fps, abs_tol=0.05, rel_tol=0.005):
                msgs.error(
                    E_REPORT_FPS_MISMATCH,
                    "实际解码平均 FPS %.4f 与旧 quality_report.actual_average_fps=%r 不一致" % (measured_fps, old_report["actual_average_fps"]),
                )
        if probe.get("ok"):
            fd = (probe.get("format") or {}).get("duration_s")
            if is_number(fd) and measured_duration is not None and not _close(fd, measured_duration, abs_tol=0.10, rel_tol=0.005):
                msgs.warning(
                    W_PROBE_DURATION_DIFF,
                    "ffprobe format.duration=%.6f 与解码实测时长 %.6f 相差较大" % (fd, measured_duration),
                )
        comparisons["duration_fps"] = dc

        # size
        try:
            actual_size = video_path.stat().st_size
        except OSError:
            actual_size = None
        if actual_size is not None and isinstance(meta, dict) and is_int(meta.get("video_size_bytes")):
            if meta["video_size_bytes"] != actual_size:
                msgs.error(
                    E_VIDEO_SIZE_MISMATCH,
                    "metadata.video_size_bytes=%d 与 video.mp4 实际大小 %d 不一致" % (meta["video_size_bytes"], actual_size),
                )
        comparisons["file_size"] = {"actual_bytes": actual_size, "metadata_video_size_bytes": meta.get("video_size_bytes") if isinstance(meta, dict) else None}

        # ---- decoded PTS vs timestamps.csv ----
        if csv_info["ok"] and n > 0:
            crows = csv_info["rows"]
            m = min(n, len(crows))
            mismatches = []
            for i in range(m):
                d = abs((frames[i]["pts_s"] - frames[0]["pts_s"]) - crows[i]["relative"]) * 1000.0
                if d > pts_tolerance_ms:
                    mismatches.append(
                        {
                            "frame_index": i,
                            "decoded_relative_s": round(frames[i]["pts_s"] - frames[0]["pts_s"], 6),
                            "csv_relative_s": crows[i]["relative"],
                            "diff_ms": round(d, 3),
                        }
                    )
            offset_ms = (frames[0]["pts_s"] - crows[0]["source_pts"] / 90000.0) * 1000.0
            pts_comp = {
                "csv_rows": len(crows),
                "compared_frames": m,
                "tolerance_ms": pts_tolerance_ms,
                "mismatch_count": len(mismatches),
                "first_mismatches": mismatches[:10],
                "decoded_first_pts_s": frames[0]["pts_s"],
                "csv_first_source_pts": crows[0]["source_pts"],
                "absolute_offset_ms": round(offset_ms, 3),
                "ok": len(mismatches) == 0,
            }
            comparisons["pts_csv"] = pts_comp
            if mismatches:
                msgs.error(
                    E_CSV_PTS_MISMATCH,
                    "解码 PTS（相对首帧）与 timestamps.csv relative_timestamp 有 %d/%d 帧差异超过 %.1f ms；首个：帧 %d 解码 %.6f s vs CSV %.6f s"
                    % (
                        len(mismatches),
                        m,
                        pts_tolerance_ms,
                        mismatches[0]["frame_index"],
                        mismatches[0]["decoded_relative_s"],
                        mismatches[0]["csv_relative_s"],
                    ),
                )
                if len(crows) != n:
                    msgs.error(
                        E_CSV_PTS_MISMATCH,
                        "CSV 与解码帧数不同（%d vs %d），仅比较了前 %d 帧" % (len(crows), n, m),
                    )
            # PTS gap set consistency: decoded gaps vs recomputed from CSV source_pts
            csv_pts = [r["source_pts"] for r in crows]
            csv_gap_info = analyze_pts(csv_pts, nominal_interval_ms=nominal_ms, gap_factor=gap_factor)
            csv_gaps = {(g["from_frame"], g["to_frame"]) for g in csv_gap_info["gaps"]}
            dec_gaps = {(g["from_frame"], g["to_frame"]) for g in decode["pts_gaps"]}
            gap_comp = {
                "decoded": sorted(dec_gaps),
                "from_csv_source_pts": sorted(csv_gaps),
                "ok": csv_gaps == dec_gaps,
            }
            comparisons["pts_gap_sets"] = gap_comp
            if csv_gaps != dec_gaps:
                msgs.error(
                    E_CSV_GAP_SET_MISMATCH,
                    "解码 PTS gap 集合与按 timestamps.csv source_pts 重算的 gap 集合不一致：仅解码=%s，仅 CSV=%s"
                    % (sorted(dec_gaps - csv_gaps)[:10], sorted(csv_gaps - dec_gaps)[:10]),
                )

        # ---- PTS anomalies warnings ----
        if n > 0:
            if decode["non_monotonic_frames"]:
                msgs.warning(
                    W_PTS_NON_MONOTONIC,
                    "解码 PTS 有 %d 处非单调（帧 %s）" % (len(decode["non_monotonic_frames"]), decode["non_monotonic_frames"][:10]),
                )
            if decode["duplicate_pts_frames"]:
                msgs.warning(
                    W_PTS_DUPLICATE,
                    "解码 PTS 有 %d 处与前帧重复（帧 %s）" % (len(decode["duplicate_pts_frames"]), decode["duplicate_pts_frames"][:10]),
                )
            if decode["pts_gaps"]:
                msgs.warning(
                    W_PTS_GAPS_DETECTED,
                    "解码 PTS 有 %d 处 gap（>%.1f×基线）：%s"
                    % (len(decode["pts_gaps"]), gap_factor, [(g["from_frame"], g["to_frame"], g["gap_ms"]) for g in decode["pts_gaps"][:5]]),
                )
            if decode["frozen_frames"] and decode["frozen_frames"] > 0:
                msgs.warning(
                    W_FROZEN_FRAMES_DETECTED,
                    "检测到 %d 个冻结帧（%d 段连续相同解码帧 MD5 且 PTS 推进的 run，run>=%d 帧）：%s"
                    % (decode["frozen_frames"], len(decode["frozen_runs"]), freeze_min_frames, [(r["start_frame"], r["end_frame"]) for r in decode["frozen_runs"][:5]]),
                )

        # ---- old report gap/frozen consistency ----
        if old_report is not None:
            old_gaps = old_report.get("video_timestamp_gaps")
            if isinstance(old_gaps, list):
                old_pairs = set()
                for g in old_gaps:
                    if isinstance(g, dict) and is_int(g.get("from_frame")) and is_int(g.get("to_frame")):
                        old_pairs.add((g["from_frame"], g["to_frame"]))
                new_pairs = {(g["from_frame"], g["to_frame"]) for g in decode["pts_gaps"]}
                if old_pairs != new_pairs:
                    msgs.warning(
                        W_REPORT_GAP_LIST_DIFF,
                        "旧 quality_report.video_timestamp_gaps=%s 与解码实测 gap=%s 不一致（--write 会以实测为准）"
                        % (sorted(old_pairs), sorted(new_pairs)),
                    )
            if is_int(old_report.get("frozen_frames")) and decode["frozen_frames"] is not None and old_report["frozen_frames"] != decode["frozen_frames"]:
                msgs.warning(
                    W_REPORT_FROZEN_DIFF,
                    "旧 quality_report.frozen_frames=%d 与解码实测 %d 不一致（--write 会以实测为准）"
                    % (old_report["frozen_frames"], decode["frozen_frames"]),
                )
            if is_int(old_report.get("decode_errors")) and decode["decode_errors"] is not None and old_report["decode_errors"] != decode["decode_errors"]:
                msgs.warning(
                    W_REPORT_DECODE_ERRORS_DIFF,
                    "旧 quality_report.decode_errors=%d 与本次 ffmpeg -v error 诊断行数 %d 不一致（--write 会以实测为准）"
                    % (old_report["decode_errors"], decode["decode_errors"]),
                )

        # ---- keyframe flags vs CSV (warning only; packet flags) ----
        pk = probe.get("packet_keyframes") if probe.get("ok") else None
        if csv_info["ok"] and pk and len(pk) == len(csv_info["rows"]) == n:
            mism = [i for i in range(n) if bool(csv_info["rows"][i]["keyframe"]) != bool(pk[i])]
            comparisons["keyframe"] = {"ok": not mism, "mismatch_count": len(mism), "first_mismatches": mism[:10]}
            if mism:
                msgs.warning(
                    W_KEYFRAME_FLAG_MISMATCH,
                    "timestamps.csv keyframe 列与 ffprobe packet flags 有 %d 帧不一致（首个帧 %d）" % (len(mism), mism[0]),
                )
        elif csv_info["ok"] and pk and (len(pk) != n or len(pk) != len(csv_info["rows"])):
            comparisons["keyframe"] = {"ok": None, "reason": "packet count (%d) differs from frames (%d)/csv rows (%d)" % (len(pk), n, len(csv_info["rows"]))}

    # ---- metadata integrity warning ----
    if isinstance(meta, dict) and isinstance(meta.get("recording_integrity"), str) and meta["recording_integrity"] != "complete":
        msgs.warning(
            W_RECORDING_INTEGRITY_INCOMPLETE,
            "metadata.recording_integrity=%r（不是正常完成），即使能解码也应人工审查" % meta["recording_integrity"],
        )

    # ---- modality evidence ----
    modality = derive_modality_evidence(
        meta if isinstance(meta, dict) else {},
        events_doc,
        annotations,
        frames if n > 0 else None,
        decode["duration_s"],
        decode["frame_interval_median_ms"],
        nominal_ms,
    )
    result["modality_evidence"] = modality
    if events_doc is None and events_err not in (None, "missing"):
        msgs.warning(W_ANNOTATION_IGNORED, "switch_events.json 无法解析（%s），modality 证据未采用" % events_err)
    for ev in modality.get("unverified_events", []):
        if ev.get("verification_status") == "verified":
            msgs.warning(
                W_EVENT_VERIFIED_WITHOUT_FRAMES_IGNORED,
                "事件 %r verification_status='verified' 但缺少有效 actual_transition_*_frame；未用于 phase FPS" % ev.get("event_id"),
            )
    if not modality.get("usable") and modality.get("verified_events") is not None and modality.get("verified_events"):
        msgs.warning(W_MODALITY_PHASES_UNDERIVED, "存在 verified 过渡帧但无法推导 phase FPS：%s" % (modality.get("reason") or "unknown"))

    # old report phase fps without evidence
    if old_report is not None:
        has_old_phase = any(is_number(old_report.get(k)) for k in ("rgb_phase_fps", "nir_phase_fps", "transition_phase_fps"))
        if has_old_phase and not modality.get("usable"):
            msgs.warning(
                W_PHASE_FPS_UNVERIFIED,
                "旧报告含 phase FPS，但没有可用的 verified 过渡帧证据（不会用命令/估计时间重算；--write 时保留旧值）",
            )

    # ---- status & pass ----
    errors, warnings = msgs.finish()
    result["errors"] = errors
    result["warnings"] = warnings
    result["comparisons"] = comparisons
    if not decode_completed:
        status = "failed"
    elif decode.get("returncode") not in (0, None) or (decode.get("decode_errors") or 0) > 0 or n == 0 or decode.get("parse_errors", 0) > 0:
        status = "corrupt"
    elif errors:
        status = "inconsistent"
    elif warnings:
        status = "needs_check"
    else:
        status = "ok"
    result["status"] = status
    result["passed"] = len(errors) == 0
    result["strict_passed"] = len(errors) == 0 and len(warnings) == 0

    # ---- write mode ----
    if write:
        if not decode_completed:
            w = {"written": False, "reason": "decode not completed (timed out / not attempted)"}
            msgs.error(E_WRITE_NOT_ATTEMPTED, "解码未完成，拒绝写入 decode_verified 报告")
            result["errors"], result["warnings"] = msgs.finish()
            result["write"] = w
            result["passed"] = False
        elif not report_info["exists"]:
            w = {"written": False, "reason": "quality_report.json missing"}
            msgs.error(E_WRITE_NO_REPORT, "缺少 quality_report.json，--write 不会凭空创建报告；请先有设备原始报告")
            result["errors"], result["warnings"] = msgs.finish()
            result["write"] = w
            result["passed"] = False
        elif not report_info["ok"]:
            w = {"written": False, "reason": "quality_report.json is not a valid JSON object"}
            msgs.error(E_WRITE_INVALID_REPORT, "quality_report.json 无法解析为对象，拒绝覆盖：%s" % report_info.get("error"))
            result["errors"], result["warnings"] = msgs.finish()
            result["write"] = w
            result["passed"] = False
        else:
            thresholds = {
                "freeze_min_frames": freeze_min_frames,
                "gap_factor": gap_factor,
                "pts_tolerance_ms": pts_tolerance_ms,
            }
            old_report_dict = old_report if isinstance(old_report, dict) else {}
            _, final_warnings = (list(result["errors"]), list(result["warnings"]))
            new_report = _build_decode_verified_report(
                old=old_report_dict,
                meta=meta if isinstance(meta, dict) else {},
                seq_id=seq_id,
                csv_info=csv_info,
                events_doc=events_doc,
                decode=decode,
                probe=probe,
                modality=modality,
                generated_at=generated_at,
                thresholds=thresholds,
                old_errors=result["errors"],
                old_warnings=result["warnings"],
            )
            backup_path = seq_dir / "quality_report.on_device.json"
            try:
                w = write_verified_report(seq_dir, old_report_dict, new_report, backup_path, report_path, report_info.get("bytes") or b"")
            except OSError as exc:
                w = {"written": False, "reason": str(exc)}
                msgs.error(E_WRITE_FAILED, "写入 quality_report.json 失败：%s" % exc)
                result["errors"], result["warnings"] = msgs.finish()
                result["passed"] = False
            result["write"] = w

    return result


# ---------------------------------------------------------------------------
# Batch
# ---------------------------------------------------------------------------


def discover_sequences(root: Path):
    try:
        return sorted(
            [c for c in root.iterdir() if c.is_dir() and SEQUENCE_DIR_RE.match(c.name)],
            key=lambda c: c.name,
        )
    except OSError:
        return []


def _looks_like_sequence_dir(path: Path):
    if not path.is_dir():
        return False
    if SEQUENCE_DIR_RE.match(path.name) and (path / "video.mp4").exists():
        return True
    if (path / "video.mp4").is_file() and (path / "metadata.json").is_file():
        return True
    return False


def verify_dataset(root, **kwargs):
    root = Path(root)
    seq_dirs = discover_sequences(root)
    results = []
    for sd in seq_dirs:
        results.append(verify_sequence(sd, **kwargs))
    summary = {"sequences": len(results), "ok": 0, "needs_check": 0, "inconsistent": 0, "corrupt": 0, "failed": 0, "errors": 0, "warnings": 0, "written": 0}
    for r in results:
        summary[r["status"]] = summary.get(r["status"], 0) + 1
        summary["errors"] += len(r["errors"])
        summary["warnings"] += len(r["warnings"])
        if r.get("write") and r["write"].get("written"):
            summary["written"] += 1
    return {
        "tool": TOOL_NAME,
        "tool_version": TOOL_VERSION,
        "schema_version": SCHEMA_VERSION,
        "scope": "dataset",
        "verification_level": "decode_verified",
        "dataset": str(root),
        "generated_at_utc": kwargs.get("generated_at") or utc_now_iso(),
        "sequences": results,
        "summary": summary,
        "overall_passed": all(r["passed"] for r in results) and len(results) > 0,
        "overall_strict_passed": all(r.get("strict_passed") for r in results) and len(results) > 0,
    }


# ---------------------------------------------------------------------------
# Text rendering
# ---------------------------------------------------------------------------


def _status_label(r):
    return {"ok": "OK", "needs_check": "NEEDS_CHECK", "inconsistent": "INCONSISTENT", "corrupt": "CORRUPT", "failed": "FAILED"}.get(r.get("status"), (r.get("status") or "?").upper())


def render_sequence_text(r, indent=""):
    out = []
    m = r.get("measured") or {}
    out.append("%s[%s] %s" % (indent, _status_label(r), r.get("sequence_id")))
    if m:
        out.append(
            "%s  decoded frames=%s  duration=%ss  avg_fps=%s  decode_errors=%s  frozen_frames=%s  pts_gaps=%s"
            % (
                indent,
                m.get("decoded_frames"),
                m.get("duration_s"),
                m.get("actual_average_fps"),
                m.get("decode_errors"),
                m.get("frozen_frames"),
                m.get("pts_gap_count"),
            )
        )
        out.append(
            "%s  probe: %sx%s %s  container_frames=%s  ffprobe_read_frames=%s"
            % (
                indent,
                m.get("width"),
                m.get("height"),
                m.get("codec_name"),
                m.get("container_nb_frames"),
                m.get("ffprobe_read_frames"),
            )
        )
    for e in r.get("errors", []):
        out.append("%s  ERROR [%s] %s" % (indent, e.get("code"), e.get("message")))
    for w in r.get("warnings", []):
        out.append("%s  WARN  [%s] %s" % (indent, w.get("code"), w.get("message")))
    if r.get("write"):
        wr = r["write"]
        if wr.get("written"):
            out.append("%s  wrote %s (backup %s; on_device_report preserved)" % (indent, wr.get("path"), wr.get("backup_path")))
        else:
            out.append("%s  NOT written: %s" % (indent, wr.get("reason")))
    return out


def render_text(result):
    out = []
    out.append("CMOTB Capture decode-level verification  (verify_dataset %s)" % TOOL_VERSION)
    if result.get("scope") == "dataset":
        out.append("dataset: %s" % result.get("dataset"))
        out.append("")
        for r in result.get("sequences", []):
            out.extend(render_sequence_text(r))
            out.append("")
        s = result.get("summary", {})
        out.append(
            "summary: %d sequence(s): ok=%d needs_check=%d inconsistent=%d corrupt=%d failed=%d; errors=%d warnings=%d written=%d"
            % (
                s.get("sequences", 0),
                s.get("ok", 0),
                s.get("needs_check", 0),
                s.get("inconsistent", 0),
                s.get("corrupt", 0),
                s.get("failed", 0),
                s.get("errors", 0),
                s.get("warnings", 0),
                s.get("written", 0),
            )
        )
        out.append("RESULT: %s" % ("PASS" if result.get("overall_passed") else "FAIL"))
    else:
        out.append("path: %s" % result.get("path"))
        out.extend(render_sequence_text(result))
        out.append("")
        out.append("RESULT: %s (errors=%d, warnings=%d)" % ("PASS" if result.get("passed") else "FAIL", len(result.get("errors", [])), len(result.get("warnings", []))))
    return "\n".join(out)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser():
    p = argparse.ArgumentParser(
        description="Decode-level verification of CMOTB Capture sequences (ffprobe + ffmpeg framemd5; optional --write).",
    )
    p.add_argument("target", nargs="?", help="sequence directory or dataset root (directory containing CM_XXXXXX/ subdirs); with --all and no target, uses CMOTB-Capture/datasets")
    p.add_argument("--all", action="store_true", help="treat target as a dataset root and verify every CM_XXXXXX subdirectory")
    p.add_argument("--write", action="store_true", help="rewrite quality_report.json (backup original to quality_report.on_device.json first)")
    p.add_argument("--output", metavar="FILE", help="write the JSON result to FILE (in addition to stdout)")
    p.add_argument("--format", choices=["text", "json"], default="text", help="stdout format (default text)")
    p.add_argument("--json", action="store_true", help="alias for --format json")
    p.add_argument("--strict", action="store_true", help="exit 1 when any warning exists (default: only errors exit 1)")
    p.add_argument("--ffmpeg", help="ffmpeg executable (default: FFMPEG env, repo tools/ffmpeg.exe, PATH)")
    p.add_argument("--ffprobe", help="ffprobe executable (default: FFPROBE env, repo vendor ffprobe, PATH)")
    p.add_argument("--freeze-min-frames", type=int, default=DEFAULT_FREEZE_MIN_FRAMES, help="minimum consecutive identical decoded frames (PTS increasing) to count as a frozen run (default 2)")
    p.add_argument("--gap-factor", type=float, default=DEFAULT_GAP_FACTOR, help="PTS gap threshold factor vs max(nominal, running median) (default 1.5)")
    p.add_argument("--pts-tolerance-ms", type=float, default=DEFAULT_PTS_TOLERANCE_MS, help="tolerance when comparing decoded PTS with timestamps.csv relative_timestamp (default 2.0 ms)")
    p.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT_S, help="per ffprobe/ffmpeg process timeout in seconds (default 300)")
    p.add_argument("--version", action="version", version="verify_dataset %s" % TOOL_VERSION)
    return p


def main(argv=None):
    args = build_parser().parse_args(argv)
    for _stream in (sys.stdout, sys.stderr):
        try:
            if not _stream.isatty():
                _stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    if args.freeze_min_frames < 2:
        print("error: --freeze-min-frames must be >= 2", file=sys.stderr)
        return 2
    if args.gap_factor <= 1.0:
        print("error: --gap-factor must be > 1.0", file=sys.stderr)
        return 2
    if args.pts_tolerance_ms < 0 or args.timeout <= 0:
        print("error: --pts-tolerance-ms must be >= 0 and --timeout > 0", file=sys.stderr)
        return 2

    target_arg = args.target
    use_all = args.all
    if target_arg is None:
        if args.all:
            target_arg = str(_HERE.parent / "datasets")
        else:
            print("error: target is required (or use --all to scan CMOTB-Capture/datasets)", file=sys.stderr)
            return 2

    try:
        ffmpeg = resolve_tool("ffmpeg", args.ffmpeg)
    except ToolNotFound as exc:
        ffmpeg = None
        tool_err = str(exc)
    else:
        tool_err = None
    try:
        ffprobe = resolve_tool("ffprobe", args.ffprobe)
    except ToolNotFound as exc:
        ffprobe = None
        probe_err = str(exc)
        if tool_err is None:
            tool_err = probe_err
    if tool_err and (ffmpeg is None or ffprobe is None):
        # record the explicit-resolution error in the result messages instead of crashing
        pass

    target = Path(target_arg).expanduser()
    generated_at = utc_now_iso()
    kwargs = dict(
        ffmpeg=ffmpeg,
        ffprobe=ffprobe,
        write=args.write,
        freeze_min_frames=args.freeze_min_frames,
        gap_factor=args.gap_factor,
        pts_tolerance_ms=args.pts_tolerance_ms,
        timeout_s=args.timeout,
        generated_at=generated_at,
    )

    try:
        if use_all or (target.is_dir() and not _looks_like_sequence_dir(target) and discover_sequences(target)):
            result = verify_dataset(target, **kwargs)
            result["overall_passed"] = result["overall_passed"] and ffmpeg is not None and ffprobe is not None
            result["overall_strict_passed"] = result["overall_strict_passed"] and ffmpeg is not None and ffprobe is not None
        elif target.is_dir() or (target.is_file() and target.name == "metadata.json"):
            seq_dir = target.parent if target.is_file() else target
            result = verify_sequence(seq_dir, **kwargs)
        else:
            result = _empty_result(target if target.is_dir() else target.parent)
            result["errors"] = [{"code": E_VIDEO_MISSING, "message": "目标不存在或不是序列目录/数据集根目录：%s" % args.target}]
            result["status"] = "failed"
            result["passed"] = False
            result["warnings"] = []
            result["probe"] = None
            result["decode"] = None
    except Exception as exc:  # defensive: a corrupt file must never produce a traceback
        result = _empty_result(target)
        result["errors"] = [{"code": E_INTERNAL, "message": "%s: %s" % (type(exc).__name__, exc)}]
        result["status"] = "failed"
        result["passed"] = False
        result["warnings"] = []

    if args.json:
        args.format = "json"
    if args.output:
        try:
            out_text = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
            out_path = Path(args.output)
            out_path.parent.mkdir(parents=True, exist_ok=True)
            atomic_write_text(out_path, out_text)
        except OSError as exc:
            print("warning: cannot write --output %s: %s" % (args.output, exc), file=sys.stderr)

    if args.format == "json":
        print(json.dumps(result, ensure_ascii=False, indent=2, default=str))
    else:
        print(render_text(result))

    passed = result.get("overall_passed") if result.get("scope") == "dataset" else result.get("passed")
    strict_passed = result.get("overall_strict_passed") if result.get("scope") == "dataset" else result.get("strict_passed")
    if passed and (not args.strict or strict_passed):
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
