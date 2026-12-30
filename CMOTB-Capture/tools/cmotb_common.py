#!/usr/bin/env python3
"""Shared helpers for the CMOTB Capture desktop quality tools.

Everything here is pure Python 3.9 standard library.  ffmpeg/ffprobe are
external executables located at run time (see resolve_tool).

The data contract is CMOTB-Capture/docs/data-format.md (schema 1.0).
"""

from __future__ import annotations

import datetime as _dt
import hashlib
import json
import math
import os
import re
import shutil
import sys
from pathlib import Path

SCHEMA_VERSION = "1.0"
TOOL_GENERATOR = "cmotb-capture-tools"
TOOL_VERSION = "1.0.0"
TOOL_GENERATOR_ANDROID = "cmotb-capture-android"

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS_DIR = Path(__file__).resolve().parent
CAPTURE_ROOT = TOOLS_DIR.parent

# ---------------------------------------------------------------------------
# Small utilities
# ---------------------------------------------------------------------------


def is_number(value) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def is_int(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def utc_now_iso(with_ms: bool = True) -> str:
    now = _dt.datetime.now(_dt.timezone.utc)
    if with_ms:
        return now.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (now.microsecond // 1000)
    return now.strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_iso8601(value: str) -> _dt.datetime:
    """Parse an ISO-8601 timestamp.  Raises ValueError on malformed input."""
    if not isinstance(value, str) or not value.strip():
        raise ValueError("empty timestamp")
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    dt = _dt.datetime.fromisoformat(text)
    return dt


def is_utc_datetime(dt: _dt.datetime) -> bool:
    off = dt.utcoffset()
    return off is not None and off == _dt.timedelta(0)


def median_value(values):
    """Return the median of a numeric sequence, or None when empty."""
    items = sorted(values)
    n = len(items)
    if n == 0:
        return None
    mid = n // 2
    if n % 2 == 1:
        return float(items[mid])
    return (items[mid - 1] + items[mid]) / 2.0


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def read_utf8(path: Path):
    """Return (text, had_bom, error_message_or_None)."""
    data = Path(path).read_bytes()
    had_bom = data.startswith(b"\xef\xbb\xbf")
    if had_bom:
        data = data[3:]
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as exc:
        return None, had_bom, str(exc)
    return text, had_bom, None


# ---------------------------------------------------------------------------
# JSON loading with duplicate-key recording
# ---------------------------------------------------------------------------


class JsonLoadError(Exception):
    pass


def load_json_with_duplicates(path: Path):
    """Load JSON; return (value, duplicate_key_list).  Raises JsonLoadError."""
    dups = []

    def _hook(pairs):
        out = {}
        for key, val in pairs:
            if key in out:
                dups.append(key)
            out[key] = val
        return out

    try:
        data = Path(path).read_bytes()
        if data.startswith(b"\xef\xbb\xbf"):
            data = data[3:]
        text = data.decode("utf-8")
        value = json.loads(text, object_pairs_hook=_hook)
    except FileNotFoundError:
        raise JsonLoadError("file not found")
    except UnicodeDecodeError as exc:
        raise JsonLoadError("not valid UTF-8: %s" % exc)
    except json.JSONDecodeError as exc:
        raise JsonLoadError("invalid JSON: %s" % exc)
    except OSError as exc:
        raise JsonLoadError("cannot read: %s" % exc)
    return value, dups


# ---------------------------------------------------------------------------
# Tool discovery: --ffmpeg/--ffprobe, FFMPEG/FFPROBE, then known locations
# ---------------------------------------------------------------------------


class ToolNotFound(Exception):
    pass


def _auto_ffmpeg_candidates():
    return [
        REPO_ROOT / "tools" / "ffmpeg.exe",
        REPO_ROOT / "tools" / "ffmpeg",
        TOOLS_DIR / "ffmpeg.exe",
        TOOLS_DIR / "ffmpeg",
    ]


def _auto_ffprobe_candidates():
    candidates = [
        REPO_ROOT
        / "vendor"
        / "ffmpeg"
        / "verified-extracted"
        / "ffmpeg-9.0.2-essentials_build"
        / "bin"
        / "ffprobe.exe",
        REPO_ROOT / "vendor" / "ffmpeg" / "ffprobe.exe",
        REPO_ROOT / "tools" / "ffprobe.exe",
        REPO_ROOT / "tools" / "ffprobe",
        TOOLS_DIR / "ffprobe.exe",
        TOOLS_DIR / "ffprobe",
    ]
    vendor_root = REPO_ROOT / "vendor"
    if vendor_root.is_dir():
        try:
            candidates.extend(sorted(vendor_root.glob("**/ffprobe.exe")))
        except OSError:
            pass
    return candidates


def resolve_tool(name: str, explicit=None):
    """Resolve 'ffmpeg' or 'ffprobe'.

    Precedence: explicit CLI path > FFMPEG/FFPROBE env > known repo locations
    > PATH.  If an explicit value or env value is set but not usable, raise
    ToolNotFound instead of silently falling back (so mistakes are visible).
    Returns the executable path as a string, or None when nothing is found and
    no explicit/env value was supplied.
    """
    if name not in ("ffmpeg", "ffprobe"):
        raise ValueError("unknown tool: %r" % name)
    env_name = name.upper()

    def _check(candidate, origin):
        if candidate is None:
            return None
        text = str(candidate).strip().strip('"')
        if not text:
            return None
        p = Path(text)
        if p.is_file():
            return str(p)
        resolved = shutil.which(text)
        if resolved:
            return resolved
        raise ToolNotFound("%s (%s) not found: %s" % (name, origin, text))

    if explicit:
        return _check(explicit, "--%s" % name)
    env_val = os.environ.get(env_name)
    if env_val:
        return _check(env_val, "environment %s" % env_name)

    auto = _auto_ffmpeg_candidates() if name == "ffmpeg" else _auto_ffprobe_candidates()
    for cand in auto:
        if Path(cand).is_file():
            return str(cand)
    which = shutil.which(name)
    if which:
        return which
    return None


def ffmpeg_version(exe) -> str:
    if not exe:
        return ""
    import subprocess

    try:
        p = subprocess.run(
            [str(exe), "-hide_banner", "-version"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=15,
        )
    except Exception:
        return ""
    text = p.stdout.decode("utf-8", errors="replace")
    first = text.splitlines()[0].strip() if text.strip() else ""
    return first


# ---------------------------------------------------------------------------
# Schema 1.0 field tables (derived from docs/data-format.md)
# ---------------------------------------------------------------------------

METADATA_FIELD_TYPES = {
    "schema_version": "str",
    "sequence_id": "str",
    "application_version": "str",
    "camera_model": "str",
    "firmware_version": "nullable_str",
    "firmware_source": "nullable_str",
    "captured_at_utc": "str",
    "captured_at_local": "str",
    "capture_date": "str",
    "timezone": "str",
    "operator_id": "str",
    "camera_ip": "str",
    "rtsp_port": "int",
    "stream_profile": "str",
    "stream_path": "str",
    "device_connection": "str",
    "operator_network": "nullable_obj",
    "video_file": "str",
    "width": "nullable_int",
    "height": "nullable_int",
    "resolution": "nullable_str",
    "video_codec": "nullable_str",
    "video_codec_mime": "nullable_str",
    "time_base": "str",
    "target_fps": "nullable_number",
    "actual_average_fps": "nullable_number",
    "total_frames": "int",
    "duration_s": "nullable_number",
    "frame_interval_median_ms": "nullable_number",
    "record_start_requested_at_utc": "str",
    "first_frame_received_at_utc": "nullable_str",
    "recording_stop_requested_at_utc": "nullable_str",
    "initial_modality": "nullable_str",
    "initial_modality_source": "str",
    "last_requested_modality": "nullable_str",
    "switch_count": "int",
    "verified_switch_count": "int",
    "modality_verification_status": "str",
    "target_category": "str",
    "scene_type": "str",
    "lighting_environment": "str",
    "capture_method": "str",
    "switching_mode": "str",
    "auto_plan": "nullable_obj",
    "storage_free_bytes_at_start": "nullable_int",
    "storage_free_bytes_at_end": "nullable_int",
    "video_size_bytes": "nullable_int",
    "data_quality_status": "str",
    "recording_integrity": "str",
    "quality_report_file": "str",
    "switch_events_file": "str",
    "timestamps_file": "str",
    "capture_log_file": "str",
    "notes": "list",
}

METADATA_REQUIRED_FIELDS = list(METADATA_FIELD_TYPES.keys())

METADATA_ENUMS = {
    "schema_version": {"1.0"},
    "video_codec": {"H.264", "H.265"},
    "video_codec_mime": {"video/avc", "video/hevc"},
    "initial_modality": {"RGB", "NIR", "AUTO"},
    "initial_modality_source": {"unconfirmed", "operator_confirmed", "verified_event"},
    "last_requested_modality": {"RGB", "NIR", "AUTO"},
    "modality_verification_status": {"unverified", "partially_verified", "verified"},
    "capture_method": {"MANUAL", "AUTO"},
    "switching_mode": {"MANUAL", "AUTO"},
    "data_quality_status": {"ok", "needs_check", "incomplete"},
    "recording_integrity": {"complete", "incomplete", "corrupt"},
    "time_base": {"1/90000"},
}

VIDEO_CODEC_MIME = {"H.264": "video/avc", "H.265": "video/hevc"}
CODEC_NAME_TO_LABEL = {
    "h264": "H.264",
    "avc1": "H.264",
    "hevc": "H.265",
    "h265": "H.265",
    "hev1": "H.265",
    "hvc1": "H.265",
}

QUALITY_REPORT_REQUIRED_FIELDS = [
    "schema_version",
    "sequence_id",
    "generated_at_utc",
    "generator",
    "generator_version",
    "verification_level",
    "total_frames",
    "actual_average_fps",
    "duration_s",
    "rgb_phase_fps",
    "nir_phase_fps",
    "transition_phase_fps",
    "timestamp_anomalies",
    "timestamp_anomaly_details",
    "decode_errors",
    "frozen_frames",
    "suspected_duplicate_frames",
    "stream_interruptions",
    "video_timestamp_gaps",
    "recording_integrity",
    "recording_integrity_details",
    "modality_switch_command_success_rate",
    "modality_switch_verification",
    "modality_switch_details",
    "notes",
]

QUALITY_REPORT_FIELD_TYPES = {
    "schema_version": "str",
    "sequence_id": "str",
    "generated_at_utc": "str",
    "generator": "str",
    "generator_version": "str",
    "verification_level": "str",
    "total_frames": "int",
    "actual_average_fps": "nullable_number",
    "duration_s": "nullable_number",
    "rgb_phase_fps": "nullable_number",
    "nir_phase_fps": "nullable_number",
    "transition_phase_fps": "nullable_number",
    "timestamp_anomalies": "int",
    "timestamp_anomaly_details": "obj",
    "decode_errors": "nullable_int",
    "frozen_frames": "nullable_int",
    "suspected_duplicate_frames": "int",
    "stream_interruptions": "int",
    "video_timestamp_gaps": "list",
    "recording_integrity": "str",
    "recording_integrity_details": "obj",
    "modality_switch_command_success_rate": "nullable_number",
    "modality_switch_verification": "str",
    "modality_switch_details": "obj",
    "notes": "list",
}

ANOMALY_VOCAB = [
    "pts_gap",
    "pts_non_monotonic",
    "pts_duplicate",
    "receive_gap",
    "payload_duplicate",
    "rtp_sequence_gap",
    "rtp_lost_packet",
    "stream_discontinuity",
    "missing_keyframe",
    "config_changed",
]

# The nine aggregate keys required by data-format.md §5 (rtp_lost_packet is a
# row-level vocabulary word but not an aggregate key).
ANOMALY_DETAIL_KEYS = [
    "pts_gap",
    "pts_non_monotonic",
    "pts_duplicate",
    "receive_gap",
    "payload_duplicate",
    "rtp_sequence_gap",
    "stream_discontinuity",
    "missing_keyframe",
    "config_changed",
]

INTEGRITY_DETAIL_TYPES = {
    "clean_stop": "bool",
    "muxer_errors": "int",
    "network_lost": "bool",
    "storage_error": "bool",
    "truncated": "bool",
    "recovered_from_partial": "bool",
}

SWITCH_MODALITY_DETAIL_KEYS = [
    "events",
    "commands_sent",
    "commands_ok",
    "verified_switches",
    "failed_or_unsent",
]

VALID_RESPONSE_STATUSES = {
    "OK",
    "ERROR",
    "TIMEOUT",
    "NOT_SENT_UNSUPPORTED",
    "NOT_SENT_NOT_CONNECTED",
    "NOT_SENT_NOT_RECORDING",
    "NOT_SENT_BUSY",
}

EVENT_REQUIRED_FIELDS = [
    "event_id",
    "source",
    "requested_modality",
    "user_click_timestamp",
    "command_timestamp",
    "response_timestamp",
    "response_latency_ms",
    "estimated_transition_start",
    "estimated_transition_end",
    "actual_transition_start_frame",
    "actual_transition_end_frame",
    "verification_status",
    "response_status",
]

EVENT_RECOMMENDED_FIELDS = [
    "from_modality",
    "user_click_monotonic_ms",
    "command_monotonic_ms",
    "response_monotonic_ms",
    "video_frame_at_command",
    "video_relative_command_s",
    "notes",
]

EVENT_FIELD_TYPES = {
    "event_id": "str",
    "source": "str",
    "from_modality": "nullable_str",
    "requested_modality": "str",
    "user_click_timestamp": "nullable_str",
    "user_click_monotonic_ms": "nullable_number",
    "command_timestamp": "nullable_str",
    "command_monotonic_ms": "nullable_number",
    "response_timestamp": "nullable_str",
    "response_monotonic_ms": "nullable_number",
    "response_status": "str",
    "response_latency_ms": "nullable_number",
    "video_frame_at_command": "nullable_int",
    "video_relative_command_s": "nullable_number",
    "estimated_transition_start": "nullable_number",
    "estimated_transition_end": "nullable_number",
    "actual_transition_start_frame": "nullable_int",
    "actual_transition_end_frame": "nullable_int",
    "verification_status": "str",
    "notes": "any",
}

EVENT_ENUMS = {
    "source": {"MANUAL", "AUTO"},
    "from_modality": {"RGB", "NIR", "AUTO"},
    "requested_modality": {"RGB", "NIR", "AUTO"},
    "verification_status": {"unverified", "verified", "failed"},
}

TIMESTAMP_COLUMNS = [
    "frame_index",
    "source_pts",
    "source_dts",
    "time_base",
    "relative_timestamp",
    "receive_monotonic_timestamp",
    "receive_utc",
    "keyframe",
    "au_size",
    "payload_sha256_16",
    "anomaly_flag",
]

INDEX_COLUMNS = [
    "sequence_id",
    "captured_at_utc",
    "camera_model",
    "resolution",
    "video_codec",
    "duration_s",
    "actual_average_fps",
    "total_frames",
    "switch_count",
    "verified_switch_count",
    "target_category",
    "scene_type",
    "capture_method",
    "data_quality_status",
]

INDEX_NUMERIC_COLUMNS = {
    "duration_s",
    "actual_average_fps",
    "total_frames",
    "switch_count",
    "verified_switch_count",
}

SEQUENCE_DIR_RE = re.compile(r"^CM_\d{6}$")
SEQUENCE_ID_RE = re.compile(r"^CM_\d{6}$")
EVENT_ID_RE = re.compile(r"^SW_\d{4}$")

# ---------------------------------------------------------------------------
# Credential leak scanning (public files must not contain secrets)
# ---------------------------------------------------------------------------

_SECRET_PATTERNS = [
    ("rtsp_userinfo", re.compile(r"(?i)\brtsps?://[^\s/@'\"]+@")),
    ("authorization_header", re.compile(r"(?i)\bauthorization[\"']?\s*[:=]")),
    ("www_authenticate_value", re.compile(r"(?i)\bwww-authenticate[\"']?\s*[:=]")),
    ("basic_credentials", re.compile(r"(?i)\bbasic\s+[A-Za-z0-9+/=]{8,}")),
    (
        "digest_credentials",
        re.compile(r"(?i)\bdigest\s+[^\r\n]{0,200}(response|username)\s*="),
    ),
    (
        "password_assignment",
        re.compile(
            r"(?i)\b(?:camera_|device_|rtsp_|admin_|login_)?(?:password|passwd|pwd|passcode|verification_code|verify_code)\b[\"']?\s*[:=]"
        ),
    ),
    (
        "credential_json_key",
        re.compile(
            r"(?i)\"(?:password|passwd|pwd|secret|authorization|access_token|refresh_token|credentials?|verification_code)\"\s*:"
        ),
    ),
    ("chinese_password_value", re.compile(r"(?:密码|验证码|口令)\s*[:：=]\s*\S+")),
]


def mask_secret_excerpt(line: str, limit: int = 120) -> str:
    """Redact an offending line so validation output never repeats a secret."""
    text = line.strip()
    text = re.sub(r"(?i)(rtsps?://)[^\s/@'\"]+@", r"\1***:***@", text)
    text = re.sub(r"(?i)(\bauthorization[\"']?\s*[:=]\s*).*", r"\1<redacted>", text)
    text = re.sub(r"(?i)(\bwww-authenticate[\"']?\s*[:=]\s*).*", r"\1<redacted>", text)
    text = re.sub(r"(?i)(\bbasic\s+)[A-Za-z0-9+/=]{8,}", r"\1<redacted>", text)
    text = re.sub(
        r"(?i)((?:camera_|device_|rtsp_|admin_|login_)?(?:password|passwd|pwd|passcode|verification_code|verify_code)[\"']?\s*[:=]\s*)[^\s,}\]]*",
        r"\1<redacted>",
        text,
    )
    if len(text) > limit:
        text = text[:limit] + "..."
    return text


def find_secret_leaks(text: str, filename: str = ""):
    """Scan text for credential-like material.

    Returns a list of {kind, line, excerpt}.  The excerpt is always redacted.
    """
    hits = []
    for lineno, line in enumerate(text.splitlines(), 1):
        for kind, pattern in _SECRET_PATTERNS:
            if pattern.search(line):
                hits.append(
                    {
                        "kind": kind,
                        "line": lineno,
                        "file": filename,
                        "excerpt": mask_secret_excerpt(line),
                    }
                )
                break  # one hit per line is enough for validation output
    return hits


# ---------------------------------------------------------------------------
# PTS analysis (shared by verifier and tests; definition documented in docs)
# ---------------------------------------------------------------------------


def analyze_pts(pts_ticks, nominal_interval_ms=None, gap_factor=1.5, min_running_intervals=3):
    """Analyse decoded/source PTS values expressed in 1/90000 s ticks.

    * interval = (pts[i] - pts[i-1]) / 90 ms
    * pts_gap when interval > gap_factor * max(nominal interval, running median)
      The running median uses *positive* prior intervals and is enabled once at
      least ``min_running_intervals`` prior intervals exist; before that the
      nominal interval (1000/target_fps) is the only baseline.
    * duration_s = (last - first) / 90000 + median(all adjacent intervals),
      matching data-format.md §2.  A single frame uses the nominal interval
      (or the median interval supplied by the caller); no frames -> None.
    """
    pts = [int(v) for v in pts_ticks]
    n = len(pts)
    diffs_ms = [(pts[i] - pts[i - 1]) * 1000.0 / 90000.0 for i in range(1, n)]
    non_monotonic = [i for i in range(1, n) if pts[i] <= pts[i - 1]]
    duplicates = [i for i in range(1, n) if pts[i] == pts[i - 1]]

    median_all = median_value(diffs_ms) if diffs_ms else None
    positive = [d for d in diffs_ms if d > 0]
    median_positive = median_value(positive) if positive else None

    gaps = []
    prior_positive = []
    for i in range(1, n):
        interval = diffs_ms[i - 1]
        if len(prior_positive) >= min_running_intervals:
            running_median = median_value(prior_positive)
            if nominal_interval_ms is not None:
                baseline = max(float(nominal_interval_ms), running_median)
            else:
                baseline = running_median
            baseline_source = "running_median" if (
                nominal_interval_ms is None or running_median > float(nominal_interval_ms)
            ) else "nominal"
        else:
            running_median = None
            baseline = float(nominal_interval_ms) if nominal_interval_ms is not None else None
            baseline_source = "nominal" if baseline is not None else "none"
        if baseline is not None and interval > gap_factor * baseline and interval > 0:
            gaps.append(
                {
                    "from_frame": i - 1,
                    "to_frame": i,
                    "gap_ms": round(interval, 3),
                    "expected_ms": round(baseline, 3),
                    "threshold_ms": round(gap_factor * baseline, 3),
                    "baseline_source": baseline_source,
                }
            )
        if interval > 0:
            prior_positive.append(interval)

    if n == 0:
        duration_s = None
        avg_fps = None
    else:
        if n == 1:
            median_for_duration = (
                float(nominal_interval_ms) if nominal_interval_ms is not None else 0.0
            )
            span_s = 0.0
        else:
            median_for_duration = median_all if median_all is not None else 0.0
            span_s = (pts[-1] - pts[0]) / 90000.0
        duration_s = span_s + median_for_duration / 1000.0
        avg_fps = (n / duration_s) if duration_s and duration_s > 0 else None

    return {
        "frame_count": n,
        "first_pts_ticks": pts[0] if n else None,
        "last_pts_ticks": pts[-1] if n else None,
        "first_pts_s": round(pts[0] / 90000.0, 6) if n else None,
        "last_pts_s": round(pts[-1] / 90000.0, 6) if n else None,
        "span_s": round((pts[-1] - pts[0]) / 90000.0, 6) if n else None,
        "median_interval_ms": round(median_all, 3) if median_all is not None else None,
        "median_positive_interval_ms": round(median_positive, 3) if median_positive is not None else None,
        "nominal_interval_ms": round(float(nominal_interval_ms), 3) if nominal_interval_ms is not None else None,
        "duration_s": round(duration_s, 6) if duration_s is not None else None,
        "actual_average_fps": round(avg_fps, 4) if avg_fps is not None else None,
        "non_monotonic_frames": non_monotonic,
        "duplicate_pts_frames": duplicates,
        "gaps": gaps,
        "gap_factor": gap_factor,
        "min_running_intervals": min_running_intervals,
        "median_for_duration_ms": round(median_for_duration, 3) if n else None,
    }


def parse_flag_set(flag_text: str):
    if not flag_text:
        return []
    return [tok.strip() for tok in str(flag_text).split(";") if tok.strip()]


def discover_sequence_dirs(root: Path):
    """Return sorted CM_XXXXXX directories directly under root."""
    root = Path(root)
    out = []
    try:
        for child in root.iterdir():
            if child.is_dir() and SEQUENCE_DIR_RE.match(child.name):
                out.append(child)
    except OSError:
        return []
    out.sort(key=lambda p: p.name)
    return out


# ---------------------------------------------------------------------------
# dataset_index.csv helpers
# ---------------------------------------------------------------------------


def format_index_value(value) -> str:
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        if value.is_integer():
            return str(value)  # e.g. "2.0", matching Python/Java double text
        return repr(value)
    return str(value)


def index_row_for_metadata(meta) -> list:
    if not isinstance(meta, dict):
        return [""] * len(INDEX_COLUMNS)
    return [format_index_value(meta.get(col)) for col in INDEX_COLUMNS]


def index_value_equal(column: str, a: str, b: str) -> bool:
    """Semantic comparison for one index cell (numeric columns by value)."""
    if a == b:
        return True
    if column in INDEX_NUMERIC_COLUMNS:
        if a.strip() == "" or b.strip() == "":
            return a.strip() == b.strip()
        try:
            fa = float(a)
            fb = float(b)
        except (TypeError, ValueError):
            return False
        if math.isnan(fa) or math.isnan(fb):
            return False
        return abs(fa - fb) <= 1e-9 * max(1.0, abs(fa), abs(fb))
    return False


def compare_index_rows(actual_rows, expected_rows):
    """Compare rows (lists of strings) semantically.

    Returns list of dicts {kind, row, column, expected, actual}.  ``row`` is
    1-based data row index (header excluded), or None for structural issues.
    """
    diffs = []
    actual = [list(r) for r in actual_rows]
    expected = [list(r) for r in expected_rows]
    if len(actual) != len(expected):
        diffs.append(
            {
                "kind": "row_count",
                "row": None,
                "column": None,
                "expected": len(expected),
                "actual": len(actual),
            }
        )
    # Map by sequence_id to distinguish stale extra/missing rows from drift.
    act_by_id = {}
    for idx, row in enumerate(actual):
        if row:
            act_by_id.setdefault(row[0], []).append((idx, row))
    exp_by_id = {}
    for idx, row in enumerate(expected):
        exp_by_id.setdefault(row[0], []).append((idx, row))
    for sid in sorted(set(act_by_id) - set(exp_by_id)):
        diffs.append({"kind": "extra_row", "row": act_by_id[sid][0][0] + 1, "column": "sequence_id", "expected": None, "actual": sid})
    for sid in sorted(set(exp_by_id) - set(act_by_id)):
        diffs.append({"kind": "missing_row", "row": None, "column": "sequence_id", "expected": sid, "actual": None})
    for sid in sorted(set(act_by_id) & set(exp_by_id)):
        if len(act_by_id[sid]) > 1:
            diffs.append({"kind": "duplicate_row", "row": act_by_id[sid][1][0] + 1, "column": "sequence_id", "expected": 1, "actual": len(act_by_id[sid])})
        idx_a, row_a = act_by_id[sid][0]
        idx_e, row_e = exp_by_id[sid][0]
        for col_idx, column in enumerate(INDEX_COLUMNS):
            av = row_a[col_idx] if col_idx < len(row_a) else ""
            ev = row_e[col_idx] if col_idx < len(row_e) else ""
            if not index_value_equal(column, av, ev):
                diffs.append({"kind": "value", "row": idx_a + 1, "column": column, "expected": ev, "actual": av})
    # Row order by sequence_id (only when both sides have the same ids).
    act_ids = [row[0] for row in actual if row]
    exp_ids = [row[0] for row in expected if row]
    if sorted(act_ids) == sorted(exp_ids) and act_ids != exp_ids:
        diffs.append({"kind": "order", "row": None, "column": "sequence_id", "expected": exp_ids, "actual": act_ids})
    return diffs


def build_index_csv_text(metas) -> str:
    """Build canonical dataset_index.csv text from metadata objects."""
    import csv
    import io

    ordered = sorted(
        [m for m in metas if isinstance(m, dict)], key=lambda m: str(m.get("sequence_id") or "")
    )
    buf = io.StringIO(newline="")
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow(INDEX_COLUMNS)
    for meta in ordered:
        writer.writerow(index_row_for_metadata(meta))
    return buf.getvalue()


# ---------------------------------------------------------------------------
# Misc
# ---------------------------------------------------------------------------


def eprint(*args):
    print(*args, file=sys.stderr)


def atomic_write_bytes(path: Path, data: bytes):
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp-%d" % os.getpid())
    try:
        with open(tmp, "wb") as fh:
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(str(tmp), str(path))
    finally:
        try:
            if tmp.exists():
                tmp.unlink()
        except OSError:
            pass


def atomic_write_text(path: Path, text: str):
    atomic_write_bytes(path, text.encode("utf-8"))
