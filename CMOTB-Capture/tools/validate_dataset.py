#!/usr/bin/env python3
"""CMOTB Capture schema 1.0 dataset / sequence validator.

Checks the contract in CMOTB-Capture/docs/data-format.md:

  * required files, JSON shape / types / required fields, enums
  * sequence id, directory name and cross-file references
  * timestamps.csv columns, frame indexes, PTS/relative consistency,
    monotonicity, anomaly-flag vocabulary and flag consistency
  * switch_events.json five-class time logic (unsent requests must not have
    command/response timestamps; "verified" requires actual transition frames;
    command times are never treated as real transition frames)
  * metadata <-> quality_report <-> switch_events <-> timestamps consistency
  * credential leaks in every public text/JSON file
  * dataset_index.csv semantic equality with an index rebuilt from metadata

It is a *structural/logical* validator.  It does NOT decode video; use
verify_dataset.py for decode-level checks.

Usage:
    python validate_dataset.py PATH [--json] [--strict]
    python validate_dataset.py CMOTB-Capture/datasets/dataset [--json]

Exit codes: 0 = valid (and, with --strict, warning-free), 1 = invalid,
2 = usage error.  See docs/quality-tools.md for the complete code list.
"""

from __future__ import annotations

import argparse
import csv
import io
import json
import math
import re
import sys
from pathlib import Path

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from cmotb_common import (  # noqa: E402
    ANOMALY_DETAIL_KEYS,
    ANOMALY_VOCAB,
    EVENT_ENUMS,
    EVENT_FIELD_TYPES,
    EVENT_ID_RE,
    EVENT_RECOMMENDED_FIELDS,
    EVENT_REQUIRED_FIELDS,
    INDEX_COLUMNS,
    METADATA_ENUMS,
    METADATA_FIELD_TYPES,
    METADATA_REQUIRED_FIELDS,
    QUALITY_REPORT_FIELD_TYPES,
    QUALITY_REPORT_REQUIRED_FIELDS,
    SCHEMA_VERSION,
    SEQUENCE_DIR_RE,
    SEQUENCE_ID_RE,
    TIMESTAMP_COLUMNS,
    TOOL_VERSION,
    VALID_RESPONSE_STATUSES,
    VIDEO_CODEC_MIME,
    JsonLoadError,
    analyze_pts,
    build_index_csv_text,
    compare_index_rows,
    find_secret_leaks,
    is_int,
    is_number,
    is_utc_datetime,
    load_json_with_duplicates,
    parse_flag_set,
    parse_iso8601,
    read_utf8,
)

MAX_MESSAGES_PER_CODE = 25


# ---------------------------------------------------------------------------
# Message collector
# ---------------------------------------------------------------------------


class Collector:
    def __init__(self, sequence_id=None):
        self.sequence_id = sequence_id
        self.errors = []
        self.warnings = []
        self._seen = {}
        self._suppressed = 0

    def _add(self, severity, code, message, file=None, **extra):
        key = (severity, code)
        self._seen[key] = self._seen.get(key, 0) + 1
        if self._seen[key] > MAX_MESSAGES_PER_CODE:
            self._suppressed += 1
            return
        item = {"code": code, "message": message}
        if self.sequence_id:
            item["sequence_id"] = self.sequence_id
        if file:
            item["file"] = file
        for k, v in extra.items():
            if v is not None:
                item[k] = v
        if severity == "error":
            self.errors.append(item)
        else:
            self.warnings.append(item)

    def error(self, code, message, file=None, **extra):
        self._add("error", code, message, file=file, **extra)

    def warning(self, code, message, file=None, **extra):
        self._add("warning", code, message, file=file, **extra)

    def finish(self):
        if self._suppressed:
            extra = {"suppressed_count": self._suppressed}
            if self.sequence_id:
                extra["sequence_id"] = self.sequence_id
            self.warnings.append(
                {
                    "code": "W_MESSAGES_SUPPRESSED",
                    "message": "同类消息过多，已折叠 %d 条" % self._suppressed,
                    **extra,
                }
            )
            self._suppressed = 0

    def as_dicts(self):
        return list(self.errors), list(self.warnings)


# ---------------------------------------------------------------------------
# Small type helpers
# ---------------------------------------------------------------------------


def _type_ok(value, spec):
    if spec == "any":
        return True
    nullable = spec.startswith("nullable_")
    base = spec[len("nullable_") :] if nullable else spec
    if value is None:
        return nullable
    if base == "str":
        return isinstance(value, str)
    if base == "int":
        return is_int(value)
    if base == "number":
        return is_number(value)
    if base == "bool":
        return isinstance(value, bool)
    if base == "list":
        return isinstance(value, list)
    if base == "obj":
        return isinstance(value, dict)
    return True


def _close(a, b, abs_tol=0.02, rel_tol=0.0):
    try:
        return abs(float(a) - float(b)) <= max(abs_tol, rel_tol * max(abs(float(a)), abs(float(b))))
    except (TypeError, ValueError):
        return False


_ISO_UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$")


def _parse_dt(value):
    """Return (datetime, error_kind) where error_kind is None|'format'|'not_utc'."""
    try:
        dt = parse_iso8601(value)
    except (ValueError, TypeError):
        return None, "format"
    if not is_utc_datetime(dt):
        return dt, "not_utc"
    return dt, None


def _safe_rel(seq_dir: Path, rel, rep: Collector, field, file="metadata.json"):
    if not isinstance(rel, str) or not rel.strip():
        rep.error("E_FIELD_TYPE", "字段 %s 应为非空相对路径字符串" % field, file=file, field=field)
        return None
    text = rel.replace("\\", "/")
    p = Path(rel)
    if p.is_absolute() or re.match(r"^[A-Za-z]:", rel) or text.startswith("/") or ".." in p.parts:
        rep.error(
            "E_PATH_ESCAPE",
            "字段 %s 必须是序列目录内的相对路径：%r" % (field, rel),
            file=file,
            field=field,
        )
        return None
    try:
        (seq_dir / rel).resolve().relative_to(seq_dir.resolve())
    except (ValueError, OSError):
        rep.error("E_PATH_ESCAPE", "字段 %s 指向序列目录之外：%r" % (field, rel), file=file, field=field)
        return None
    return text


def _json_doc(path: Path, rep: Collector, name: str, required=True):
    """Load a JSON document.  Returns (value_or_None, existed_bool)."""
    if not path.is_file():
        if required:
            rep.error("E_FILE_MISSING", "缺少必需文件 %s" % name, file=name)
        return None, False
    try:
        head = path.open("rb").read(3)
    except OSError as exc:
        rep.error("E_FILE_UNREADABLE", "无法读取 %s：%s" % (name, exc), file=name)
        return None, True
    if head == b"\xef\xbb\xbf":
        rep.warning("W_BOM", "%s 带 UTF-8 BOM（schema 要求纯 UTF-8）" % name, file=name)
    try:
        value, dups = load_json_with_duplicates(path)
    except JsonLoadError as exc:
        rep.error("E_JSON_INVALID", "%s 不是有效 JSON：%s" % (name, exc), file=name)
        return None, True
    for key in sorted(set(dups)):
        rep.warning("W_JSON_DUPLICATE_KEY", "%s 中有重复的 JSON 键 %r（后者覆盖前者）" % (name, key), file=name, key=key)
    return value, True


# ---------------------------------------------------------------------------
# metadata.json
# ---------------------------------------------------------------------------


def _validate_metadata(seq_dir: Path, meta: dict, rep: Collector):
    """Validate metadata.json in place.  Returns a facts dict for later checks."""
    file = "metadata.json"
    facts = {
        "sequence_id": None,
        "total_frames": None,
        "target_fps": None,
        "duration_s": None,
        "actual_average_fps": None,
        "switch_count": None,
        "verified_switch_count": None,
        "switching_mode": None,
        "capture_method": None,
        "initial_modality": None,
        "initial_modality_source": None,
        "last_requested_modality": None,
        "modality_verification_status": None,
        "recording_integrity": None,
        "data_quality_status": None,
        "video_file": None,
        "width": None,
        "height": None,
        "video_codec": None,
        "time_base": None,
        "has_auto_plan": False,
        "auto_plan": None,
    }

    # --- presence / types / unknown fields ---
    for field in METADATA_REQUIRED_FIELDS:
        if field not in meta:
            rep.error("E_FIELD_MISSING", "metadata.json 缺少必填字段 %s" % field, file=file, field=field)
    for field, spec in METADATA_FIELD_TYPES.items():
        if field in meta and not _type_ok(meta[field], spec):
            rep.error(
                "E_FIELD_TYPE",
                "metadata.json 字段 %s 类型错误（期望 %s，实际 %s）"
                % (field, spec, type(meta[field]).__name__),
                file=file,
                field=field,
            )
    for field in meta:
        if field not in METADATA_FIELD_TYPES:
            rep.warning("W_UNKNOWN_FIELD", "metadata.json 含 schema 1.0 未定义的字段 %r" % field, file=file, field=field)

    if meta.get("schema_version") != SCHEMA_VERSION:
        rep.error(
            "E_SCHEMA_VERSION_INVALID",
            "schema_version 必须为 %r，实际 %r" % (SCHEMA_VERSION, meta.get("schema_version")),
            file=file,
            field="schema_version",
        )

    # --- enums ---
    for field, allowed in METADATA_ENUMS.items():
        value = meta.get(field)
        if isinstance(value, str) and value not in allowed:
            rep.error(
                "E_UNKNOWN_ENUM",
                "metadata.json 字段 %s 的值 %r 不在允许集合 %s 中" % (field, value, sorted(allowed)),
                file=file,
                field=field,
            )

    # --- sequence id / directory ---
    seq_value = meta.get("sequence_id")
    if isinstance(seq_value, str):
        facts["sequence_id"] = seq_value
        if not SEQUENCE_ID_RE.match(seq_value):
            rep.error(
                "E_SEQUENCE_ID_FORMAT",
                "sequence_id %r 不符合 CM_NNNNNN 格式" % seq_value,
                file=file,
                field="sequence_id",
            )
    if not SEQUENCE_DIR_RE.match(seq_dir.name):
        rep.error(
            "E_SEQUENCE_DIR_NAME",
            "序列目录名 %r 不符合 CM_NNNNNN 格式" % seq_dir.name,
            file=file,
        )
    if isinstance(seq_value, str) and seq_value != seq_dir.name and SEQUENCE_DIR_RE.match(seq_dir.name):
        rep.error(
            "E_SEQUENCE_ID_MISMATCH",
            "metadata.sequence_id=%r 与目录名 %r 不一致" % (seq_value, seq_dir.name),
            file=file,
            field="sequence_id",
        )

    # --- dates / UTC fields ---
    utc_keys = [
        "captured_at_utc",
        "record_start_requested_at_utc",
        "first_frame_received_at_utc",
        "recording_stop_requested_at_utc",
    ]
    parsed_dt = {}
    for key in utc_keys:
        value = meta.get(key)
        if value is None or not isinstance(value, str):
            continue
        dt, err = _parse_dt(value)
        if err == "format":
            rep.error("E_TIMESTAMP_FORMAT", "metadata.%s 不是有效 ISO-8601 时间：%r" % (key, value), file=file, field=key)
        elif err == "not_utc":
            rep.error("E_TIMESTAMP_NOT_UTC", "metadata.%s 必须带 UTC 时区（Z 或 +00:00）：%r" % (key, value), file=file, field=key)
        else:
            parsed_dt[key] = dt

    local_value = meta.get("captured_at_local")
    local_dt = None
    if isinstance(local_value, str) and local_value:
        try:
            local_dt = parse_iso8601(local_value)
        except ValueError:
            rep.error("E_TIMESTAMP_FORMAT", "metadata.captured_at_local 不是有效 ISO-8601 时间：%r" % local_value, file=file, field="captured_at_local")
    capture_date = meta.get("capture_date")
    if isinstance(capture_date, str) and local_dt is not None:
        if capture_date != local_dt.date().isoformat():
            rep.error(
                "E_CAPTURE_DATE_MISMATCH",
                "capture_date=%r 与 captured_at_local 的日期 %s 不一致" % (capture_date, local_dt.date().isoformat()),
                file=file,
                field="capture_date",
            )
    elif isinstance(capture_date, str) and capture_date and not re.match(r"^\d{4}-\d{2}-\d{2}$", capture_date):
        rep.warning("W_CAPTURE_DATE_FORMAT", "capture_date %r 不是 YYYY-MM-DD" % capture_date, file=file, field="capture_date")

    # record_start <= first_frame <= stop
    rs = parsed_dt.get("record_start_requested_at_utc")
    ff = parsed_dt.get("first_frame_received_at_utc")
    se = parsed_dt.get("recording_stop_requested_at_utc")
    if rs and ff and ff < rs:
        rep.error(
            "E_TIMESTAMP_ORDER",
            "first_frame_received_at_utc 早于 record_start_requested_at_utc",
            file=file,
        )
    if ff and se and se < ff:
        rep.error(
            "E_TIMESTAMP_ORDER",
            "recording_stop_requested_at_utc 早于 first_frame_received_at_utc",
            file=file,
        )
    if rs and se and se < rs:
        rep.error(
            "E_TIMESTAMP_ORDER",
            "recording_stop_requested_at_utc 早于 record_start_requested_at_utc",
            file=file,
        )

    # --- codec / resolution ---
    codec = meta.get("video_codec")
    mime = meta.get("video_codec_mime")
    if isinstance(codec, str) and isinstance(mime, str) and codec in VIDEO_CODEC_MIME:
        if mime != VIDEO_CODEC_MIME[codec]:
            rep.error(
                "E_CODEC_MIME_MISMATCH",
                "video_codec=%r 与 video_codec_mime=%r 不匹配" % (codec, mime),
                file=file,
                field="video_codec_mime",
            )
    width, height = meta.get("width"), meta.get("height")
    resolution = meta.get("resolution")
    if is_int(width) and width <= 0:
        rep.error("E_FIELD_RANGE", "width 必须为正整数", file=file, field="width")
    if is_int(height) and height <= 0:
        rep.error("E_FIELD_RANGE", "height 必须为正整数", file=file, field="height")
    if is_int(width) and is_int(height) and isinstance(resolution, str):
        expected_res = "%dx%d" % (width, height)
        if resolution != expected_res:
            rep.error(
                "E_RESOLUTION_MISMATCH",
                "resolution=%r 与 width x height=%r 不一致" % (resolution, expected_res),
                file=file,
                field="resolution",
            )
    elif isinstance(resolution, str) and resolution and (width is None or height is None):
        rep.warning("W_RESOLUTION_PARTIAL", "resolution 非空但 width/height 为 null", file=file, field="resolution")

    # --- numeric ranges ---
    for field in ("total_frames", "switch_count", "verified_switch_count"):
        value = meta.get(field)
        if is_int(value) and value < 0:
            rep.error("E_FIELD_RANGE", "%s 不能为负数" % field, file=file, field=field)
    if is_int(meta.get("switch_count")) and is_int(meta.get("verified_switch_count")):
        if meta["verified_switch_count"] > meta["switch_count"]:
            rep.error(
                "E_FIELD_RANGE",
                "verified_switch_count (%d) 大于 switch_count (%d)"
                % (meta["verified_switch_count"], meta["switch_count"]),
                file=file,
                field="verified_switch_count",
            )
    for field in ("target_fps", "actual_average_fps"):
        value = meta.get(field)
        if is_number(value) and value <= 0:
            rep.error("E_FIELD_RANGE", "%s 必须为正数（未知应为 null）" % field, file=file, field=field)
    if is_number(meta.get("duration_s")) and meta["duration_s"] < 0:
        rep.error("E_FIELD_RANGE", "duration_s 不能为负数", file=file, field="duration_s")
    if is_int(meta.get("total_frames")) and meta["total_frames"] == 0:
        if meta.get("duration_s") is not None or meta.get("actual_average_fps") is not None:
            rep.error(
                "E_ZERO_FRAMES_METRICS_NOT_NULL",
                "total_frames=0 时 duration_s 与 actual_average_fps 必须为 null",
                file=file,
            )
    if is_int(meta.get("rtsp_port")) and not (1 <= meta["rtsp_port"] <= 65535):
        rep.warning("W_FIELD_RANGE", "rtsp_port=%r 不在 1..65535" % meta.get("rtsp_port"), file=file, field="rtsp_port")

    # duration / fps self-consistency
    tf = meta.get("total_frames")
    dur = meta.get("duration_s")
    afps = meta.get("actual_average_fps")
    if is_int(tf) and tf > 0 and is_number(dur) and dur > 0 and is_number(afps):
        expected_fps = tf / dur
        if not _close(afps, expected_fps, abs_tol=0.02):
            rep.error(
                "E_FPS_DURATION_INCONSISTENT",
                "actual_average_fps=%r 不等于 total_frames/duration_s=%.4f" % (afps, expected_fps),
                file=file,
                field="actual_average_fps",
            )
    if is_int(tf) and tf > 0 and (dur is None or afps is None):
        rep.warning("W_METRICS_INCOMPLETE", "total_frames>0 但 duration_s 或 actual_average_fps 为 null", file=file)

    # --- initial modality / firmware / auto_plan ---
    init_mod = meta.get("initial_modality")
    init_src = meta.get("initial_modality_source")
    if init_mod is not None and init_mod != "AUTO" and init_src == "unconfirmed":
        rep.error(
            "E_INITIAL_MODALITY_SOURCE_CONFLICT",
            "initial_modality=%r 但 initial_modality_source='unconfirmed'（无证据的初始模态必须为 null）" % init_mod,
            file=file,
            field="initial_modality",
        )
    if init_mod is None and init_src in ("operator_confirmed", "verified_event"):
        rep.error(
            "E_INITIAL_MODALITY_SOURCE_CONFLICT",
            "initial_modality=null 但 initial_modality_source=%r" % init_src,
            file=file,
            field="initial_modality_source",
        )
    fw_ver = meta.get("firmware_version")
    fw_src = meta.get("firmware_source")
    if isinstance(fw_src, str) and fw_src not in ("operator_provided",):
        rep.warning("W_FIRMWARE_SOURCE_UNKNOWN", "firmware_source=%r 不在文档约定值中" % fw_src, file=file, field="firmware_source")
    if fw_ver is not None and fw_src is None:
        rep.warning("W_FIRMWARE_SOURCE_MISSING", "firmware_version 非空但 firmware_source 为 null", file=file, field="firmware_source")
    if fw_ver is None and fw_src == "operator_provided":
        rep.warning("W_FIRMWARE_VERSION_MISSING", "firmware_source='operator_provided' 但 firmware_version=null", file=file, field="firmware_version")

    switching_mode = meta.get("switching_mode")
    auto_plan = meta.get("auto_plan")
    if switching_mode == "MANUAL" and auto_plan is not None:
        rep.error("E_MANUAL_HAS_AUTO_PLAN", "switching_mode='MANUAL' 时 auto_plan 必须为 null", file=file, field="auto_plan")
    if switching_mode == "AUTO" and auto_plan is None:
        rep.warning("W_AUTO_WITHOUT_PLAN", "switching_mode='AUTO' 但 auto_plan 为 null", file=file, field="auto_plan")
    if isinstance(auto_plan, dict):
        facts["has_auto_plan"] = True
        facts["auto_plan"] = auto_plan
        _validate_auto_plan(auto_plan, meta, rep, file)

    # --- integrity / quality status ---
    integrity = meta.get("recording_integrity")
    quality = meta.get("data_quality_status")
    if quality == "ok" and integrity != "complete":
        rep.error(
            "E_STATUS_INTEGRITY_CONFLICT",
            "data_quality_status='ok' 但 recording_integrity=%r；不完整录像不得为 ok" % integrity,
            file=file,
        )
    if quality == "incomplete" and integrity == "complete":
        rep.warning("W_STATUS_INTEGRITY_MISMATCH", "data_quality_status='incomplete' 但 recording_integrity='complete'", file=file)

    # storage consistency (end may legitimately be larger if files were deleted
    # by the operator, so this is only a warning)
    s_start, s_end = meta.get("storage_free_bytes_at_start"), meta.get("storage_free_bytes_at_end")
    if is_int(s_start) and is_int(s_end) and s_end > s_start:
        rep.warning("W_STORAGE_END_GT_START", "storage_free_bytes_at_end 大于 start（可能有外部清理）", file=file)

    # notes items
    notes = meta.get("notes")
    if isinstance(notes, list):
        for i, item in enumerate(notes):
            if not isinstance(item, (str, dict)):
                rep.error("E_NOTES_ITEM_TYPE", "metadata.notes[%d] 必须是字符串或对象" % i, file=file, field="notes")
                break

    # video_size_bytes vs actual file
    video_name = meta.get("video_file") if isinstance(meta.get("video_file"), str) else "video.mp4"
    vpath = seq_dir / video_name
    if is_int(meta.get("video_size_bytes")) and vpath.is_file():
        actual_size = vpath.stat().st_size
        if meta["video_size_bytes"] != actual_size:
            rep.error(
                "E_VIDEO_SIZE_MISMATCH",
                "metadata.video_size_bytes=%d 与 %s 实际大小 %d 不一致"
                % (meta["video_size_bytes"], video_name, actual_size),
                file=file,
                field="video_size_bytes",
            )

    # fill facts
    facts.update(
        {
            "total_frames": tf if is_int(tf) else None,
            "target_fps": meta.get("target_fps") if is_number(meta.get("target_fps")) else None,
            "duration_s": dur if is_number(dur) else None,
            "actual_average_fps": afps if is_number(afps) else None,
            "switch_count": meta.get("switch_count") if is_int(meta.get("switch_count")) else None,
            "verified_switch_count": meta.get("verified_switch_count") if is_int(meta.get("verified_switch_count")) else None,
            "switching_mode": switching_mode if isinstance(switching_mode, str) else None,
            "capture_method": meta.get("capture_method") if isinstance(meta.get("capture_method"), str) else None,
            "initial_modality": init_mod if isinstance(init_mod, str) else None,
            "initial_modality_source": init_src if isinstance(init_src, str) else None,
            "last_requested_modality": meta.get("last_requested_modality") if isinstance(meta.get("last_requested_modality"), str) else None,
            "modality_verification_status": meta.get("modality_verification_status")
            if isinstance(meta.get("modality_verification_status"), str)
            else None,
            "recording_integrity": integrity if isinstance(integrity, str) else None,
            "data_quality_status": quality if isinstance(quality, str) else None,
            "video_file": video_name,
            "width": width if is_int(width) else None,
            "height": height if is_int(height) else None,
            "video_codec": codec if isinstance(codec, str) else None,
            "time_base": meta.get("time_base") if isinstance(meta.get("time_base"), str) else None,
        }
    )
    if facts["sequence_id"] is None and SEQUENCE_DIR_RE.match(seq_dir.name):
        facts["sequence_id"] = seq_dir.name
    return facts


def _validate_auto_plan(plan, meta, rep, file):
    """AUTO plan schema (data-format.md §7)."""
    checks = [
        ("preset", "str"),
        ("sequence", "list"),
        ("initial_modality", "str"),
        ("modality_duration_s", "number"),
        ("total_duration_s", "number"),
        ("switch_count", "int"),
    ]
    for key, spec in checks:
        if key not in plan:
            rep.error("E_AUTO_PLAN_FIELD", "auto_plan 缺少字段 %s" % key, file=file, field="auto_plan")
        elif not _type_ok(plan[key], spec):
            rep.error("E_AUTO_PLAN_FIELD", "auto_plan.%s 类型错误（期望 %s）" % (key, spec), file=file, field="auto_plan")
    seq = plan.get("sequence")
    if isinstance(seq, list):
        if len(seq) < 2:
            rep.error("E_AUTO_PLAN_FIELD", "auto_plan.sequence 至少要有 2 段", file=file)
        for i, item in enumerate(seq):
            if item not in ("RGB", "NIR"):
                rep.error("E_AUTO_PLAN_FIELD", "auto_plan.sequence[%d]=%r 必须为 RGB 或 NIR" % (i, item), file=file)
        if isinstance(plan.get("initial_modality"), str) and seq and plan["initial_modality"] != seq[0]:
            rep.warning("W_AUTO_PLAN_INITIAL_MISMATCH", "auto_plan.initial_modality 与 sequence[0] 不一致", file=file)
        if is_int(plan.get("switch_count")) and plan["switch_count"] != len(seq) - 1:
            rep.error(
                "E_AUTO_PLAN_SWITCH_COUNT",
                "auto_plan.switch_count=%r 应等于 sequence.length-1=%d" % (plan.get("switch_count"), len(seq) - 1),
                file=file,
            )
        md = plan.get("modality_duration_s")
        td = plan.get("total_duration_s")
        if is_number(md) and md <= 0:
            rep.error("E_AUTO_PLAN_DURATION", "auto_plan.modality_duration_s 必须为正", file=file)
        if is_number(td) and not (30 <= td <= 120):
            rep.error("E_AUTO_PLAN_DURATION", "auto_plan.total_duration_s=%r 不在 30..120 秒" % td, file=file)
        if is_number(md) and is_number(td) and not _close(md * len(seq), td, abs_tol=0.01):
            rep.error(
                "E_AUTO_PLAN_DURATION",
                "auto_plan: modality_duration_s × 段数 = %.2f 不等于 total_duration_s=%.2f" % (md * len(seq), td),
                file=file,
            )
        dwell = plan.get("dwell_s")
        if dwell is not None and is_number(md) and not _close(dwell, md, abs_tol=0.01):
            rep.warning("W_AUTO_PLAN_DWELL_MISMATCH", "auto_plan.dwell_s 与 modality_duration_s 不一致", file=file)
    if isinstance(meta.get("last_requested_modality"), str) and isinstance(seq, list) and seq:
        if meta["last_requested_modality"] == "AUTO":
            pass  # allowed in the example


# ---------------------------------------------------------------------------
# timestamps.csv
# ---------------------------------------------------------------------------

_INT_RE = re.compile(r"^[+-]?\d+$")
_REL_RE = re.compile(r"^-?\d+\.\d{6}$")
_HEX16_RE = re.compile(r"^[0-9a-fA-F]{16}$")


def _csv_int(text):
    if text is None:
        return None
    t = text.strip()
    if _INT_RE.match(t):
        return int(t)
    return None


def _csv_float(text):
    if text is None:
        return None
    t = text.strip()
    if not t:
        return None
    try:
        v = float(t)
    except ValueError:
        return None
    return v if math.isfinite(v) else None


def _empty_csv_info():
    return {
        "exists": False,
        "header_ok": False,
        "row_count": 0,
        "rows": [],
        "usable_pts": False,
        "anomaly_row_count": 0,
        "anomaly_counts": {},
        "pts_gaps": [],
        "expected_gap_frames": set(),
        "duration_s": None,
        "actual_average_fps": None,
        "media_ms": None,
        "has_non_monotonic": False,
        "payload_duplicate_count": 0,
        "expected_payload_duplicates": 0,
        "receive_gap_count": 0,
        "first_keyframe": None,
        "has_stream_discontinuity": False,
        "has_missing_keyframe_flag": False,
    }


def _validate_csv(seq_dir: Path, path: Path, rep: Collector, facts):
    info = _empty_csv_info()
    name = path.name
    if not path.is_file():
        return info
    info["exists"] = True
    try:
        raw = path.read_bytes()
    except OSError as exc:
        rep.error("E_FILE_UNREADABLE", "无法读取 %s：%s" % (name, exc), file=name)
        return info
    if raw.startswith(b"\xef\xbb\xbf"):
        rep.warning("W_BOM", "%s 带 UTF-8 BOM" % name, file=name)
        raw = raw[3:]
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        rep.error("E_CSV_ENCODING", "%s 不是有效 UTF-8：%s" % (name, exc), file=name)
        return info

    reader = csv.reader(io.StringIO(text, newline=""))
    try:
        all_rows = list(reader)
    except csv.Error as exc:
        rep.error("E_CSV_PARSE", "%s 无法按 CSV 解析：%s" % (name, exc), file=name)
        return info

    if not all_rows:
        rep.error("E_TIMESTAMP_HEADER", "%s 为空，缺少表头" % name, file=name)
        return info
    header = all_rows[0]
    data_rows = all_rows[1:]
    nonempty_data = [r for r in data_rows if any(str(c).strip() for c in r)]
    if header != TIMESTAMP_COLUMNS:
        rep.error(
            "E_TIMESTAMP_HEADER",
            "%s 表头必须严格等于 schema 1.0 的 11 列（实际 %d 列：%s）"
            % (name, len(header), ",".join(header[:14])),
            file=name,
        )
        info["row_count"] = len(nonempty_data)
        return info
    info["header_ok"] = True

    for raw_row in data_rows:
        if not any(str(c).strip() for c in raw_row):
            rep.warning("W_CSV_BLANK_ROW", "%s 存在空行" % name, file=name)
            continue
        idx = len(info["rows"])
        line_no = idx + 2  # approximate; exact reader.line_num is consumed by list()
        row = list(raw_row)
        if len(row) != len(TIMESTAMP_COLUMNS):
            rep.error(
                "E_TIMESTAMP_ROW_COLUMNS",
                "%s 第 %d 个数据行有 %d 列，应为 11 列" % (name, idx, len(row)),
                file=name,
                row=idx,
            )
            row = (row + [""] * 11)[:11]
        (
            c_frame,
            c_pts,
            c_dts,
            c_tb,
            c_rel,
            c_recv,
            c_utc,
            c_kf,
            c_au,
            c_hash,
            c_flag,
        ) = row

        frame_index = _csv_int(c_frame)
        if frame_index is None:
            rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：frame_index 不是整数（%r）" % (name, idx, c_frame), file=name, row=idx, field="frame_index")
        elif frame_index != idx:
            rep.error(
                "E_FRAME_INDEX_MISMATCH",
                "%s 行 %d：frame_index=%d，应为从 0 起连续的 %d" % (name, idx, frame_index, idx),
                file=name,
                row=idx,
                field="frame_index",
            )

        pts = _csv_int(c_pts)
        if pts is None:
            rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：source_pts 不是整数（%r）" % (name, idx, c_pts), file=name, row=idx, field="source_pts")

        source_dts = c_dts.strip()
        if source_dts:
            if _csv_int(source_dts) is None:
                rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：source_dts 必须为空或整数（%r）" % (name, idx, c_dts), file=name, row=idx, field="source_dts")
            else:
                rep.warning("W_SOURCE_DTS_POPULATED", "%s 行 %d：schema 1.0 约定 source_dts 为空（当前非空）" % (name, idx), file=name, row=idx)

        if c_tb.strip() != "1/90000":
            rep.error("E_TIME_BASE_INVALID", "%s 行 %d：time_base=%r，必须为 1/90000" % (name, idx, c_tb), file=name, row=idx, field="time_base")

        relative = _csv_float(c_rel)
        if relative is None:
            rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：relative_timestamp 不是数值（%r）" % (name, idx, c_rel), file=name, row=idx, field="relative_timestamp")
        elif c_rel.strip() and not _REL_RE.match(c_rel.strip()):
            rep.warning("W_RELATIVE_FORMAT", "%s 行 %d：relative_timestamp=%r 不是 6 位小数" % (name, idx, c_rel), file=name, row=idx, field="relative_timestamp")

        recv = _csv_int(c_recv)
        if recv is None:
            rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：receive_monotonic_timestamp 不是整数（%r）" % (name, idx, c_recv), file=name, row=idx, field="receive_monotonic_timestamp")
        elif recv < 0:
            rep.warning("W_NEGATIVE_MONOTONIC", "%s 行 %d：receive_monotonic_timestamp 为负" % (name, idx), file=name, row=idx)

        utc_dt = None
        if not c_utc.strip():
            rep.error("E_RECEIVE_UTC_INVALID", "%s 行 %d：receive_utc 为空" % (name, idx), file=name, row=idx, field="receive_utc")
        else:
            try:
                utc_dt = parse_iso8601(c_utc)
                if not is_utc_datetime(utc_dt):
                    rep.error("E_RECEIVE_UTC_INVALID", "%s 行 %d：receive_utc 不带 UTC 时区（%r）" % (name, idx, c_utc), file=name, row=idx, field="receive_utc")
                    utc_dt = None
            except ValueError:
                rep.error("E_RECEIVE_UTC_INVALID", "%s 行 %d：receive_utc 不是有效 ISO-8601（%r）" % (name, idx, c_utc), file=name, row=idx, field="receive_utc")

        kf_raw = c_kf.strip().lower()
        keyframe = None
        if kf_raw == "true":
            keyframe = True
        elif kf_raw == "false":
            keyframe = False
        else:
            rep.error("E_KEYFRAME_INVALID", "%s 行 %d：keyframe=%r 必须为 true/false" % (name, idx, c_kf), file=name, row=idx, field="keyframe")

        au_size = _csv_int(c_au)
        if au_size is None:
            rep.error("E_TIMESTAMP_FIELD_TYPE", "%s 行 %d：au_size 不是整数（%r）" % (name, idx, c_au), file=name, row=idx, field="au_size")
        elif au_size <= 0:
            rep.error("E_AU_SIZE_INVALID", "%s 行 %d：au_size 必须为正整数（实际 %d）" % (name, idx, au_size), file=name, row=idx, field="au_size")

        phash = c_hash.strip()
        if not _HEX16_RE.match(phash):
            rep.error("E_PAYLOAD_HASH_INVALID", "%s 行 %d：payload_sha256_16=%r 不是 16 位十六进制" % (name, idx, c_hash), file=name, row=idx, field="payload_sha256_16")
        elif phash != phash.lower():
            rep.warning("W_UPPERCASE_HASH", "%s 行 %d：payload_sha256_16 含大写字母（约定小写）" % (name, idx), file=name, row=idx)

        tokens = parse_flag_set(c_flag)
        flags = set()
        for token in tokens:
            if token not in ANOMALY_VOCAB:
                rep.error(
                    "E_ANOMALY_FLAG_UNKNOWN",
                    "%s 行 %d：anomaly_flag 含未知词 %r（词表：%s）" % (name, idx, token, ",".join(ANOMALY_VOCAB)),
                    file=name,
                    row=idx,
                    field="anomaly_flag",
                )
            elif token in flags:
                rep.warning("W_ANOMALY_DUPLICATE_TOKEN", "%s 行 %d：anomaly_flag 重复词 %r" % (name, idx, token), file=name, row=idx)
            else:
                flags.add(token)

        info["rows"].append(
            {
                "index": idx,
                "frame_index": frame_index,
                "source_pts": pts,
                "relative": relative,
                "recv": recv,
                "recv_dt": utc_dt,
                "keyframe": keyframe,
                "au_size": au_size,
                "hash": phash,
                "flags": flags,
            }
        )

    info["row_count"] = len(info["rows"])
    _analyze_csv(info, rep, facts, name)
    return info


def _analyze_csv(info, rep: Collector, facts, name: str):
    rows = info["rows"]
    if not rows:
        return
    counts = {}
    for row in rows:
        for token in row["flags"]:
            counts[token] = counts.get(token, 0) + 1
    info["anomaly_counts"] = counts
    info["anomaly_row_count"] = sum(1 for row in rows if row["flags"])
    info["has_stream_discontinuity"] = "stream_discontinuity" in counts
    info["has_missing_keyframe_flag"] = "missing_keyframe" in counts
    info["payload_duplicate_count"] = counts.get("payload_duplicate", 0)
    info["receive_gap_count"] = counts.get("receive_gap", 0)

    # --- first frame / keyframe ---
    first = rows[0]
    info["first_keyframe"] = first["keyframe"]
    if first["keyframe"] is False:
        rep.error(
            "E_FIRST_FRAME_NOT_KEYFRAME",
            "timestamps.csv 第 0 帧 keyframe=false；录像第一帧必须为 IDR keyframe",
            file=name,
            row=0,
            field="keyframe",
        )
    if first["keyframe"] is True and "missing_keyframe" in first["flags"]:
        rep.warning("W_ANOMALY_FLAG_UNEXPECTED", "timestamps.csv 第 0 帧标了 missing_keyframe 但 keyframe=true", file=name, row=0)
    if first["keyframe"] is False and "missing_keyframe" not in first["flags"]:
        rep.warning("W_ANOMALY_FLAG_MISSING", "timestamps.csv 第 0 帧 keyframe=false 但未标 missing_keyframe", file=name, row=0)

    pts = [r["source_pts"] for r in rows]
    pts_ok = all(isinstance(p, int) for p in pts)
    info["usable_pts"] = bool(pts_ok and rows)

    # --- relative timestamps ---
    if pts_ok:
        first_pts = pts[0]
        for i, row in enumerate(rows):
            rel = row["relative"]
            if rel is None:
                continue
            expected = (pts[i] - first_pts) / 90000.0
            if abs(rel - expected) > 0.0000015:
                rep.error(
                    "E_RELATIVE_TIMESTAMP_MISMATCH",
                    "timestamps.csv 第 %d 行：relative_timestamp=%.6f，按 (source_pts-first)/90000 应为 %.6f"
                    % (i, rel, expected),
                    file=name,
                    row=i,
                    field="relative_timestamp",
                )
            if i == 0 and abs(rel) > 1e-9:
                rep.error(
                    "E_RELATIVE_FIRST_NOT_ZERO",
                    "timestamps.csv 第 0 行 relative_timestamp=%r 必须为 0.000000" % rel,
                    file=name,
                    row=0,
                    field="relative_timestamp",
                )

    # --- monotonicity + anomaly flags ---
    non_monotonic = 0
    duplicates = 0
    if pts_ok:
        for i in range(1, len(rows)):
            a, b = pts[i - 1], pts[i]
            flags = rows[i]["flags"]
            if b < a:
                non_monotonic += 1
                info["has_non_monotonic"] = True
                if "pts_non_monotonic" not in flags:
                    rep.error(
                        "E_ANOMALY_FLAG_MISSING",
                        "timestamps.csv 第 %d 行 source_pts=%d 小于前一帧 %d，但 anomaly_flag 未标 pts_non_monotonic"
                        % (i, b, a),
                        file=name,
                        row=i,
                        field="anomaly_flag",
                    )
                if "pts_duplicate" in flags:
                    rep.warning("W_ANOMALY_FLAG_UNEXPECTED", "第 %d 行标 pts_duplicate 但 PTS 严格小于前一帧" % i, file=name, row=i)
            elif b == a:
                duplicates += 1
                info["has_non_monotonic"] = True
                if "pts_non_monotonic" not in flags:
                    rep.error(
                        "E_ANOMALY_FLAG_MISSING",
                        "timestamps.csv 第 %d 行 source_pts=%d 等于前一帧，但未标 pts_non_monotonic" % (i, b),
                        file=name,
                        row=i,
                        field="anomaly_flag",
                    )
                if "pts_duplicate" not in flags:
                    rep.error(
                        "E_ANOMALY_FLAG_MISSING",
                        "timestamps.csv 第 %d 行 source_pts=%d 等于前一帧，但未标 pts_duplicate" % (i, b),
                        file=name,
                        row=i,
                        field="anomaly_flag",
                    )
            else:
                if "pts_non_monotonic" in flags:
                    rep.warning("W_ANOMALY_FLAG_UNEXPECTED", "第 %d 行标 pts_non_monotonic 但 PTS 递增" % i, file=name, row=i)
                if "pts_duplicate" in flags:
                    rep.warning("W_ANOMALY_FLAG_UNEXPECTED", "第 %d 行标 pts_duplicate 但 PTS 递增" % i, file=name, row=i)

    # --- nominal / PTS gaps / duration ---
    target_fps = facts.get("target_fps")
    nominal = (1000.0 / target_fps) if (is_number(target_fps) and target_fps > 0) else None
    info["media_ms"] = nominal
    pts_info = None
    if pts_ok and rows:
        pts_info = analyze_pts(pts, nominal_interval_ms=nominal)
        gaps = pts_info["gaps"]
        info["pts_gaps"] = gaps
        info["expected_gap_frames"] = {g["to_frame"] for g in gaps}
        info["duration_s"] = pts_info["duration_s"]
        info["actual_average_fps"] = pts_info["actual_average_fps"]
        for g in gaps:
            i = g["to_frame"]
            if "pts_gap" not in rows[i]["flags"]:
                rep.warning(
                    "W_PTS_GAP_FLAG_MISSING",
                    "timestamps.csv 第 %d 行：相邻 PTS 差 %.3f ms > 阈值 %.3f ms（%s），但未标 pts_gap"
                    % (i, g["gap_ms"], g["threshold_ms"], g["baseline_source"]),
                    file=name,
                    row=i,
                    field="anomaly_flag",
                )
        for i, row in enumerate(rows):
            if "pts_gap" in row["flags"] and i not in info["expected_gap_frames"]:
                rep.warning(
                    "W_PTS_GAP_FLAG_UNEXPECTED",
                    "timestamps.csv 第 %d 行标了 pts_gap，但按当前标称/运行中位阈值未复现 gap" % i,
                    file=name,
                    row=i,
                )

    # --- payload duplicate flag consistency ---
    expected_dup = 0
    if rows:
        for i in range(1, len(rows)):
            prev, cur = rows[i - 1], rows[i]
            h_ok = bool(_HEX16_RE.match(prev["hash"])) and bool(_HEX16_RE.match(cur["hash"]))
            both_pts = isinstance(prev["source_pts"], int) and isinstance(cur["source_pts"], int)
            is_dup = h_ok and both_pts and cur["hash"].lower() == prev["hash"].lower() and cur["source_pts"] > prev["source_pts"]
            flagged = "payload_duplicate" in cur["flags"]
            if is_dup:
                expected_dup += 1
                if not flagged:
                    rep.warning(
                        "W_PAYLOAD_DUP_FLAG_MISSING",
                        "timestamps.csv 第 %d 行：与前一帧 payload_sha256_16 相同且 PTS 递增，但未标 payload_duplicate" % i,
                        file=name,
                        row=i,
                        field="anomaly_flag",
                    )
            elif flagged:
                rep.warning(
                    "W_PAYLOAD_DUP_FLAG_UNEXPECTED",
                    "timestamps.csv 第 %d 行标了 payload_duplicate，但等哈希且 PTS 递增的条件不成立" % i,
                    file=name,
                    row=i,
                )
    info["expected_payload_duplicates"] = expected_dup

    # --- receive monotonic / receive gaps ---
    if all(isinstance(r["recv"], int) for r in rows):
        for i in range(1, len(rows)):
            a, b = rows[i - 1]["recv"], rows[i]["recv"]
            if b < a:
                rep.error(
                    "E_RECEIVE_MONOTONIC_DECREASE",
                    "timestamps.csv 第 %d 行 receive_monotonic_timestamp=%d 小于前一帧 %d（单调时钟不应回退）" % (i, b, a),
                    file=name,
                    row=i,
                    field="receive_monotonic_timestamp",
                )
                continue
            d = b - a
            threshold = max(2.0 * nominal, 500.0) if nominal is not None else 500.0
            expected = d > threshold
            flagged = "receive_gap" in rows[i]["flags"]
            if expected and not flagged:
                rep.warning(
                    "W_RECEIVE_GAP_FLAG_MISSING",
                    "timestamps.csv 第 %d 行：相邻接收单调时间差 %d ms > %.1f ms，但未标 receive_gap" % (i, d, threshold),
                    file=name,
                    row=i,
                    field="anomaly_flag",
                )
            elif flagged and not expected:
                rep.warning(
                    "W_RECEIVE_GAP_FLAG_UNEXPECTED",
                    "timestamps.csv 第 %d 行标了 receive_gap，但接收时间差 %d ms 未超过 %.1f ms" % (i, d, threshold),
                    file=name,
                    row=i,
                )

    info["pts_info"] = pts_info


# ---------------------------------------------------------------------------
# switch_events.json
# ---------------------------------------------------------------------------


def _empty_event_info():
    return {
        "exists": False,
        "count": 0,
        "verified": 0,
        "commands_sent": 0,
        "commands_ok": 0,
        "failed_or_unsent": 0,
        "success_rate": None,
        "invalid": False,
        "events": [],
        "event_ids": set(),
    }


def _event_ts(ev, field, rep, prefix, file="switch_events.json"):
    """Return (datetime|None, raw_ok).  Raw None is a valid 'not present'."""
    value = ev.get(field)
    if value is None:
        return None
    if not isinstance(value, str):
        return None
    dt, err = _parse_dt(value)
    if err == "format":
        rep.error("E_TIMESTAMP_FORMAT", "%s.%s 不是有效 ISO-8601 时间：%r" % (prefix, field, value), file=file, field="%s.%s" % (prefix, field))
        return None
    if err == "not_utc":
        rep.error("E_TIMESTAMP_NOT_UTC", "%s.%s 必须带 UTC 时区：%r" % (prefix, field, value), file=file, field="%s.%s" % (prefix, field))
        return None
    return dt


def _validate_events(events_doc, meta, facts, csv_info, log_text, rep: Collector):
    file = "switch_events.json"
    info = _empty_event_info()
    if events_doc is None:
        return info
    info["exists"] = True
    if not isinstance(events_doc, dict):
        rep.error("E_JSON_NOT_OBJECT", "switch_events.json 顶层必须是对象", file=file)
        info["invalid"] = True
        return info
    for key in ("schema_version", "sequence_id", "events"):
        if key not in events_doc:
            rep.error("E_FIELD_MISSING", "switch_events.json 缺少顶层字段 %s" % key, file=file, field=key)
    for key in events_doc:
        if key not in ("schema_version", "sequence_id", "events"):
            rep.warning("W_UNKNOWN_FIELD", "switch_events.json 含未定义顶层字段 %r" % key, file=file, field=key)
    if events_doc.get("schema_version") != SCHEMA_VERSION:
        rep.error("E_SCHEMA_VERSION_INVALID", "switch_events.schema_version 必须为 %r" % SCHEMA_VERSION, file=file)
    expected_seq = facts.get("sequence_id")
    if isinstance(events_doc.get("sequence_id"), str) and expected_seq and events_doc["sequence_id"] != expected_seq:
        rep.error(
            "E_SEQUENCE_ID_MISMATCH",
            "switch_events.sequence_id=%r 与 metadata.sequence_id=%r 不一致" % (events_doc["sequence_id"], expected_seq),
            file=file,
            field="sequence_id",
        )
    events = events_doc.get("events")
    if not isinstance(events, list):
        rep.error("E_FIELD_TYPE", "switch_events.events 必须是数组", file=file, field="events")
        info["invalid"] = True
        return info

    seq_len = None
    if is_int(facts.get("total_frames")):
        seq_len = facts["total_frames"]
    elif csv_info.get("row_count"):
        seq_len = csv_info["row_count"]
    duration_s = csv_info.get("duration_s")
    if duration_s is None:
        duration_s = facts.get("duration_s")

    seen_ids = set()
    numeric_ids = []
    for idx, ev in enumerate(events):
        prefix = "events[%d]" % idx
        if not isinstance(ev, dict):
            rep.error("E_EVENT_NOT_OBJECT", "%s 必须是对象" % prefix, file=file)
            continue
        for field in EVENT_REQUIRED_FIELDS:
            if field not in ev:
                rep.error("E_EVENT_FIELD_MISSING", "%s 缺少必填字段 %s" % (prefix, field), file=file, field="%s.%s" % (prefix, field))
        for field in EVENT_RECOMMENDED_FIELDS:
            if field not in ev:
                rep.warning("W_EVENT_RECOMMENDED_FIELD_MISSING", "%s 建议提供字段 %s" % (prefix, field), file=file)
        for field, spec in EVENT_FIELD_TYPES.items():
            if field in ev and not _type_ok(ev[field], spec):
                rep.error(
                    "E_FIELD_TYPE",
                    "%s.%s 类型错误（期望 %s，实际 %s）" % (prefix, field, spec, type(ev[field]).__name__),
                    file=file,
                    field="%s.%s" % (prefix, field),
                )
        for field, allowed in EVENT_ENUMS.items():
            value = ev.get(field)
            if isinstance(value, str) and field in ev and value not in allowed:
                rep.error(
                    "E_EVENT_ENUM_INVALID",
                    "%s.%s=%r 不在允许集合 %s" % (prefix, field, value, sorted(allowed)),
                    file=file,
                    field="%s.%s" % (prefix, field),
                )

        # event_id
        eid = ev.get("event_id")
        if isinstance(eid, str):
            if not EVENT_ID_RE.match(eid):
                rep.error("E_EVENT_ID_FORMAT", "%s.event_id=%r 不符合 SW_NNNN 格式" % (prefix, eid), file=file, field="%s.event_id" % prefix)
            if eid in seen_ids:
                rep.error("E_EVENT_ID_DUPLICATE", "%s.event_id=%r 重复" % (prefix, eid), file=file, field="%s.event_id" % prefix)
            seen_ids.add(eid)
            m = re.match(r"^SW_(\d+)$", eid)
            if m:
                numeric_ids.append(int(m.group(1)))
        info["event_ids"].add(eid)

        source = ev.get("source")
        status = ev.get("response_status") if isinstance(ev.get("response_status"), str) else ""
        ver = ev.get("verification_status") if isinstance(ev.get("verification_status"), str) else ""
        is_not_sent = status.startswith("NOT_SENT")

        click = _event_ts(ev, "user_click_timestamp", rep, prefix, file)
        cmd = _event_ts(ev, "command_timestamp", rep, prefix, file)
        resp = _event_ts(ev, "response_timestamp", rep, prefix, file)
        click_m = ev.get("user_click_monotonic_ms")
        cmd_m = ev.get("command_monotonic_ms")
        resp_m = ev.get("response_monotonic_ms")
        latency = ev.get("response_latency_ms")
        if is_number(latency) and latency < 0:
            rep.error("E_EVENT_LATENCY_NEGATIVE", "%s.response_latency_ms=%r 不能为负" % (prefix, latency), file=file)
        elif latency is not None and not is_number(latency):
            pass  # type error already reported

        # unknown response status vocabulary (allowed only when explained in capture.log)
        if status and status not in VALID_RESPONSE_STATUSES and not is_not_sent:
            rep.warning("W_EVENT_UNKNOWN_RESPONSE_STATUS", "%s.response_status=%r 不在文档词表中" % (prefix, status), file=file)
            if not log_text or status not in log_text:
                rep.error(
                    "E_EVENT_UNKNOWN_STATUS_UNEXPLAINED",
                    "%s.response_status=%r 不在词表中且 capture.log 未说明该状态" % (prefix, status),
                    file=file,
                )

        # --- unsent requests: no command / response / verification ---
        if is_not_sent:
            if cmd is not None or cmd_m is not None:
                rep.error(
                    "E_EVENT_UNSENT_HAS_COMMAND",
                    "%s response_status=%r（未发送）但存在 command_timestamp / command_monotonic_ms；未发送不能有命令时间"
                    % (prefix, status),
                    file=file,
                )
            if resp is not None or resp_m is not None or latency is not None:
                rep.error(
                    "E_EVENT_UNSENT_HAS_RESPONSE",
                    "%s response_status=%r（未发送）但存在 response_timestamp / response_monotonic_ms / response_latency_ms"
                    % (prefix, status),
                    file=file,
                )
            if ver == "verified":
                rep.error("E_EVENT_UNSENT_VERIFIED", "%s 未发送的请求不能是 verification_status='verified'" % prefix, file=file)
            if ev.get("actual_transition_start_frame") is not None or ev.get("actual_transition_end_frame") is not None:
                rep.error("E_EVENT_UNSENT_TRANSITION_FRAMES", "%s 未发送的请求不应有 actual_transition_*_frame" % prefix, file=file)
            if ev.get("estimated_transition_start") is not None or ev.get("estimated_transition_end") is not None:
                rep.warning("W_EVENT_UNSENT_HAS_ESTIMATE", "%s 未发送的请求却给出了 estimated_transition_*" % prefix, file=file)

        # --- sent requests ---
        if not is_not_sent:
            if cmd is None:
                rep.error("E_EVENT_SENT_WITHOUT_COMMAND", "%s response_status=%r 表示已发送，但 command_timestamp 为 null" % (prefix, status), file=file)
            if status == "OK" and resp is None:
                rep.error("E_EVENT_OK_WITHOUT_RESPONSE", "%s response_status='OK' 但 response_timestamp 为 null" % prefix, file=file)

        # --- manual/auto semantics ---
        if source == "MANUAL" and ev.get("user_click_timestamp") is None:
            rep.error("E_EVENT_MANUAL_MISSING_CLICK", "%s source='MANUAL' 但 user_click_timestamp 为 null" % prefix, file=file)
        if source == "AUTO" and ev.get("user_click_timestamp") is not None:
            rep.error("E_EVENT_AUTO_HAS_CLICK", "%s source='AUTO' 时 user_click_timestamp 必须为 null" % prefix, file=file)
        if source == "AUTO" and facts.get("switching_mode") == "MANUAL":
            rep.error("E_EVENT_AUTO_IN_MANUAL_MODE", "%s source='AUTO' 但 metadata.switching_mode='MANUAL'；手动模式不得自动切换" % prefix, file=file)

        # --- ordering of the wall-clock timeline ---
        if click is not None and click_m is not None and is_number(click_m):
            pass
        if click is not None and cmd is not None and cmd < click:
            rep.error("E_EVENT_COMMAND_BEFORE_CLICK", "%s command_timestamp 早于 user_click_timestamp" % prefix, file=file)
        if cmd is not None and resp is not None and resp < cmd:
            rep.error("E_EVENT_RESPONSE_BEFORE_COMMAND", "%s response_timestamp 早于 command_timestamp" % prefix, file=file)
        # monotonic ordering
        if is_number(click_m) and is_number(cmd_m) and cmd_m < click_m:
            rep.error("E_EVENT_MONOTONIC_DECREASE", "%s command_monotonic_ms 小于 user_click_monotonic_ms" % prefix, file=file)
        if is_number(cmd_m) and is_number(resp_m) and resp_m < cmd_m:
            rep.error("E_EVENT_MONOTONIC_DECREASE", "%s response_monotonic_ms 小于 command_monotonic_ms" % prefix, file=file)

        # --- response_latency_ms ---
        if cmd is not None and resp is not None:
            wall_ms = (resp - cmd).total_seconds() * 1000.0
            if is_number(latency):
                if abs(latency - wall_ms) > 2.0:
                    rep.error(
                        "E_EVENT_LATENCY_MISMATCH",
                        "%s response_latency_ms=%r 与 response_timestamp-command_timestamp=%.1f ms 不一致"
                        % (prefix, latency, wall_ms),
                        file=file,
                    )
            elif latency is None and not is_not_sent:
                rep.warning("W_EVENT_LATENCY_MISSING", "%s 有 command/response 时间但 response_latency_ms 为 null" % prefix, file=file)
        elif is_number(latency) and not is_not_sent:
            if cmd is None or resp is None:
                rep.warning(
                    "W_EVENT_LATENCY_UNVERIFIABLE",
                    "%s 有 response_latency_ms 但缺少 command_timestamp 或 response_timestamp，无法核对" % prefix,
                    file=file,
                )
        if is_number(cmd_m) and is_number(resp_m) and is_number(latency) and not is_not_sent:
            mono_ms = resp_m - cmd_m
            if abs(latency - mono_ms) > 2.0:
                rep.error(
                    "E_EVENT_LATENCY_MISMATCH",
                    "%s response_latency_ms=%r 与单调时钟差 %.1f ms 不一致" % (prefix, latency, mono_ms),
                    file=file,
                )

        # --- estimated transition (video-relative seconds) ---
        est_s = ev.get("estimated_transition_start")
        est_e = ev.get("estimated_transition_end")
        vrc = ev.get("video_relative_command_s")
        vframe = ev.get("video_frame_at_command")
        if (est_s is None) != (est_e is None):
            rep.error("E_EVENT_ESTIMATE_PARTIAL", "%s estimated_transition_start/end 必须同时为 null 或同时给出" % prefix, file=file)
        if is_number(est_s) and is_number(est_e):
            if est_s < 0 or est_e < 0:
                rep.error("E_EVENT_ESTIMATE_NEGATIVE", "%s estimated_transition_* 不能为负" % prefix, file=file)
            if est_e < est_s:
                rep.error("E_EVENT_ESTIMATE_ORDER", "%s estimated_transition_end < estimated_transition_start" % prefix, file=file)
            if est_e == est_s:
                rep.warning("W_EVENT_TRANSITION_EMPTY", "%s estimated_transition_start == estimated_transition_end" % prefix, file=file)
            if duration_s is not None and (est_s > duration_s + 0.05 or est_e > duration_s + 0.05):
                rep.warning(
                    "W_EVENT_ESTIMATE_OUT_OF_RANGE",
                    "%s estimated_transition_* 超出视频时长 %.3fs" % (prefix, duration_s),
                    file=file,
                )
            if is_number(vrc):
                if abs(est_s - vrc) <= 0.001 or abs(est_e - vrc) <= 0.001:
                    rep.error(
                        "E_EVENT_ESTIMATE_EQUALS_COMMAND_REF",
                        "%s estimated_transition_* 恰好等于 video_relative_command_s=%.3f；命令/点击时间不能当作真实切换时间"
                        % (prefix, vrc),
                        file=file,
                    )

        # --- actual transition frames (the only basis for "verified") ---
        asf = ev.get("actual_transition_start_frame")
        aef = ev.get("actual_transition_end_frame")
        if (asf is None) != (aef is None):
            rep.error("E_EVENT_TRANSITION_PARTIAL", "%s actual_transition_start_frame/end_frame 必须同时为 null 或同时给出" % prefix, file=file)
        if is_int(asf) and is_int(aef):
            if asf < 0 or aef < asf or (seq_len is not None and aef >= seq_len):
                rep.error(
                    "E_EVENT_TRANSITION_FRAME_RANGE",
                    "%s actual_transition_start/end_frame=(%r,%r) 超出有效范围 0..%s，或 end<start"
                    % (prefix, asf, aef, (seq_len - 1) if seq_len is not None else "?"),
                    file=file,
                )
            if asf == aef:
                rep.warning("W_EVENT_TRANSITION_EMPTY", "%s actual_transition_start_frame == actual_transition_end_frame" % prefix, file=file)
            if ver != "verified":
                rep.warning(
                    "W_EVENT_FRAMES_UNVERIFIED",
                    "%s 已填 actual_transition_*_frame 但 verification_status=%r" % (prefix, ver),
                    file=file,
                )
        if ver == "verified":
            if not (is_int(asf) and is_int(aef)):
                rep.error(
                    "E_EVENT_VERIFIED_WITHOUT_FRAMES",
                    "%s verification_status='verified' 但缺少 actual_transition_start_frame/end_frame；命令 OK 不等于已验证"
                    % prefix,
                    file=file,
                )

        # --- video_frame_at_command / video_relative_command_s vs timestamps.csv ---
        if is_number(vrc) and not is_number(vrc):
            pass
        rows = csv_info.get("rows") or []
        if is_int(vframe):
            if seq_len is not None and not (0 <= vframe < seq_len):
                rep.error(
                    "E_EVENT_COMMAND_FRAME_OUT_OF_RANGE",
                    "%s video_frame_at_command=%d 超出 0..%d" % (prefix, vframe, (seq_len - 1) if seq_len else -1),
                    file=file,
                )
            elif vframe < len(rows):
                row = rows[vframe]
                if is_number(vrc) and row.get("relative") is not None:
                    if abs(vrc - row["relative"]) > 0.002:
                        rep.error(
                            "E_EVENT_COMMAND_FRAME_MISMATCH",
                            "%s video_relative_command_s=%.6f 与 timestamps.csv 中 frame %d 的 relative_timestamp=%.6f 不一致"
                            % (prefix, vrc, vframe, row["relative"]),
                            file=file,
                        )
        if vframe is None and is_number(vrc):
            rep.warning("W_EVENT_COMMAND_REF_PARTIAL", "%s 有 video_relative_command_s 但 video_frame_at_command=null" % prefix, file=file)
        if is_int(vframe) and not is_number(vrc):
            rep.warning("W_EVENT_COMMAND_REF_PARTIAL", "%s 有 video_frame_at_command 但 video_relative_command_s 为 null" % prefix, file=file)

        info["events"].append(
            {
                "event_id": eid,
                "source": source,
                "status": status,
                "ver": ver,
                "is_not_sent": is_not_sent,
                "asf": asf,
                "aef": aef,
            }
        )

    n = len(events)
    info["count"] = n
    info["verified"] = sum(1 for e in info["events"] if e["ver"] == "verified")
    info["commands_sent"] = sum(1 for e in info["events"] if not e["is_not_sent"])
    info["commands_ok"] = sum(1 for e in info["events"] if e["status"] == "OK")
    info["failed_or_unsent"] = n - info["commands_ok"]
    info["success_rate"] = (info["commands_ok"] / info["commands_sent"]) if info["commands_sent"] else None

    # --- event id sequence / order (warnings only) ---
    if numeric_ids:
        if sorted(numeric_ids) != list(range(1, len(numeric_ids) + 1)):
            rep.warning("W_EVENT_ID_SEQUENCE", "event_id 不是从 SW_0001 开始连续编号：%s" % sorted(numeric_ids), file=file)
        if numeric_ids != sorted(numeric_ids):
            rep.warning("W_EVENT_ID_ORDER", "events 数组未按 event_id 升序排列", file=file)

    # --- metadata cross-checks ---
    if facts.get("switch_count") is not None and facts["switch_count"] != n:
        rep.error(
            "E_SWITCH_COUNT_MISMATCH",
            "metadata.switch_count=%d 与 switch_events.json 事件数 %d 不一致" % (facts["switch_count"], n),
            file=file,
        )
    if facts.get("verified_switch_count") is not None and facts["verified_switch_count"] != info["verified"]:
        rep.error(
            "E_VERIFIED_SWITCH_COUNT_MISMATCH",
            "metadata.verified_switch_count=%d 与 verification_status=='verified' 的事件数 %d 不一致"
            % (facts["verified_switch_count"], info["verified"]),
            file=file,
        )

    mv = facts.get("modality_verification_status")
    if mv == "verified" and not (n > 0 and info["verified"] == n):
        rep.error(
            "E_MODALITY_VERIFICATION_CONFLICT",
            "metadata.modality_verification_status='verified' 但并非所有 %d 个事件都经实际过渡帧验证（verified=%d）" % (n, info["verified"]),
            file=file,
        )
    if mv == "unverified" and info["verified"] > 0:
        rep.error(
            "E_MODALITY_VERIFICATION_CONFLICT",
            "metadata.modality_verification_status='unverified' 但有 %d 个 verified 事件" % info["verified"],
            file=file,
        )
    if mv == "partially_verified" and info["verified"] == 0:
        rep.warning("W_MODALITY_VERIFICATION_CONFLICT", "modality_verification_status='partially_verified' 但没有任何 verified 事件", file=file)
    if mv == "verified" and info["verified"] == n and n > 0 and info["verified"] < n:
        pass
    if info["verified"] == n and n > 0 and mv in ("unverified", "partially_verified"):
        rep.warning("W_MODALITY_VERIFICATION_CONFLICT", "全部事件 verified 但 metadata.modality_verification_status=%r" % mv, file=file)
    if info["verified"] > 0 and n > 0 and 0 < info["verified"] < n and mv == "verified":
        pass  # already covered by the error above

    # initial modality evidence
    if facts.get("initial_modality_source") == "verified_event" and facts.get("initial_modality") not in (None, "AUTO"):
        supported = any(e["ver"] == "verified" for e in info["events"])
        if not supported:
            rep.warning("W_INITIAL_MODALITY_UNSUPPORTED", "initial_modality_source='verified_event' 但没有 verified 事件支撑初始模态", file=file)

    # last_requested_modality vs last event
    if info["events"]:
        last_ev = info["events"][-1]
        last_req = last_ev.get("event_id")
        raw_events = [e for e in events if isinstance(e, dict)]
        if raw_events:
            last_mod = raw_events[-1].get("requested_modality")
            if isinstance(last_mod, str) and facts.get("last_requested_modality") is not None and facts["last_requested_modality"] != last_mod:
                rep.warning(
                    "W_LAST_REQUESTED_MISMATCH",
                    "metadata.last_requested_modality=%r 与最后一个事件的 requested_modality=%r 不一致"
                    % (facts["last_requested_modality"], last_mod),
                    file="metadata.json",
                )
    elif facts.get("last_requested_modality") is not None:
        rep.warning("W_LAST_REQUESTED_WITHOUT_EVENT", "metadata.last_requested_modality 非空但没有任何 switch event", file="metadata.json")

    # capture.log must explain NOT_SENT_* control requests
    if log_text is not None:
        for e in info["events"]:
            if e["is_not_sent"] and e["status"] and e["status"] not in log_text:
                rep.warning(
                    "W_LOG_MISSING_CONTROL_REASON",
                    "capture.log 未出现控制请求状态 %r（建议记录 NOT_SENT_* 原因）" % e["status"],
                    file="capture.log",
                )

    return info


# ---------------------------------------------------------------------------
# quality_report.json
# ---------------------------------------------------------------------------


def _validate_report(report, meta, facts, csv_info, event_info, annotations, has_backup, rep: Collector):
    file = "quality_report.json"
    if report is None:
        return None
    if not isinstance(report, dict):
        rep.error("E_JSON_NOT_OBJECT", "quality_report.json 顶层必须是对象", file=file)
        return None

    for field in QUALITY_REPORT_REQUIRED_FIELDS:
        if field not in report:
            rep.error("E_FIELD_MISSING", "quality_report.json 缺少必填字段 %s" % field, file=file, field=field)
    for field, spec in QUALITY_REPORT_FIELD_TYPES.items():
        if field in report and not _type_ok(report[field], spec):
            rep.error(
                "E_FIELD_TYPE",
                "quality_report.json 字段 %s 类型错误（期望 %s，实际 %s）"
                % (field, spec, type(report[field]).__name__),
                file=file,
                field=field,
            )

    if report.get("schema_version") != SCHEMA_VERSION:
        rep.error("E_SCHEMA_VERSION_INVALID", "quality_report.schema_version 必须为 %r" % SCHEMA_VERSION, file=file)
    expected_seq = facts.get("sequence_id")
    if isinstance(report.get("sequence_id"), str) and expected_seq and report["sequence_id"] != expected_seq:
        rep.error(
            "E_SEQUENCE_ID_MISMATCH",
            "quality_report.sequence_id=%r 与 metadata.sequence_id=%r 不一致" % (report["sequence_id"], expected_seq),
            file=file,
            field="sequence_id",
        )
    gen = report.get("generator")
    ver_level = report.get("verification_level")
    if isinstance(gen, str) and not gen.strip():
        rep.error("E_FIELD_TYPE", "quality_report.generator 不能为空字符串", file=file, field="generator")
    if isinstance(ver_level, str) and not ver_level.strip():
        rep.error("E_FIELD_TYPE", "quality_report.verification_level 不能为空字符串", file=file, field="verification_level")
    gen_at = report.get("generated_at_utc")
    if isinstance(gen_at, str):
        _, err = _parse_dt(gen_at)
        if err == "format":
            rep.error("E_TIMESTAMP_FORMAT", "quality_report.generated_at_utc 不是有效 ISO-8601：%r" % gen_at, file=file, field="generated_at_utc")
        elif err == "not_utc":
            rep.error("E_TIMESTAMP_NOT_UTC", "quality_report.generated_at_utc 必须带 UTC 时区：%r" % gen_at, file=file, field="generated_at_utc")

    # --- verification-level / provenance rules ---
    is_decode_verified = ver_level == "decode_verified"
    if is_decode_verified:
        if gen != "cmotb-capture-tools":
            rep.error(
                "E_DECODE_VERIFIED_GENERATOR_MISMATCH",
                "verification_level='decode_verified' 必须由 generator='cmotb-capture-tools' 生成（实际 %r）" % gen,
                file=file,
                field="generator",
            )
        if not isinstance(report.get("on_device_report"), dict):
            rep.error(
                "E_DECODE_VERIFIED_WITHOUT_ON_DEVICE",
                "decode_verified 报告必须保留 on_device_report 原对象",
                file=file,
                field="on_device_report",
            )
    frozen = report.get("frozen_frames")
    if frozen is not None and not is_decode_verified:
        rep.error(
            "E_FROZEN_FRAMES_UNVERIFIED",
            "frozen_frames=%r 非 null，但 verification_level=%r；未做解码级哈希分析时 frozen_frames 必须为 null"
            % (frozen, ver_level),
            file=file,
            field="frozen_frames",
        )
    if frozen is not None and is_int(frozen) and frozen < 0:
        rep.error("E_FIELD_RANGE", "frozen_frames 不能为负数", file=file, field="frozen_frames")
    de = report.get("decode_errors")
    if de is not None and is_int(de) and de < 0:
        rep.error("E_FIELD_RANGE", "decode_errors 不能为负数", file=file, field="decode_errors")
    if isinstance(gen, str) and gen == "cmotb-capture-tools" and not is_decode_verified:
        rep.warning("W_GENERATOR_VERIFICATION_MISMATCH", "generator='cmotb-capture-tools' 但 verification_level=%r" % ver_level, file=file)

    # --- integer/range checks ---
    for field in ("total_frames", "timestamp_anomalies", "suspected_duplicate_frames", "stream_interruptions"):
        value = report.get(field)
        if is_int(value) and value < 0:
            rep.error("E_FIELD_RANGE", "quality_report.%s 不能为负数" % field, file=file, field=field)
    for field in ("actual_average_fps", "duration_s"):
        value = report.get(field)
        if is_number(value) and value < 0:
            rep.error("E_FIELD_RANGE", "quality_report.%s 不能为负数" % field, file=file, field=field)

    # --- cross-file numeric consistency ---
    if is_int(report.get("total_frames")):
        if facts.get("total_frames") is not None and report["total_frames"] != facts["total_frames"]:
            rep.error(
                "E_REPORT_FRAME_COUNT_MISMATCH",
                "quality_report.total_frames=%d 与 metadata.total_frames=%d 不一致" % (report["total_frames"], facts["total_frames"]),
                file=file,
                field="total_frames",
            )
        if csv_info["exists"] and report["total_frames"] != csv_info["row_count"]:
            rep.error(
                "E_REPORT_FRAME_COUNT_MISMATCH",
                "quality_report.total_frames=%d 与 timestamps.csv 数据行数 %d 不一致" % (report["total_frames"], csv_info["row_count"]),
                file=file,
                field="total_frames",
            )
    if csv_info["exists"] and facts.get("total_frames") is not None and facts["total_frames"] != csv_info["row_count"]:
        rep.error(
            "E_CSV_FRAME_COUNT_MISMATCH",
            "metadata.total_frames=%d 与 timestamps.csv 数据行数 %d 不一致" % (facts["total_frames"], csv_info["row_count"]),
            file="timestamps.csv",
        )
    if is_number(report.get("duration_s")) and facts.get("duration_s") is not None:
        if not _close(report["duration_s"], facts["duration_s"], abs_tol=0.02, rel_tol=0.0005):
            rep.error(
                "E_REPORT_DURATION_MISMATCH",
                "quality_report.duration_s=%r 与 metadata.duration_s=%r 不一致" % (report["duration_s"], facts["duration_s"]),
                file=file,
                field="duration_s",
            )
    if is_number(report.get("actual_average_fps")) and facts.get("actual_average_fps") is not None:
        if not _close(report["actual_average_fps"], facts["actual_average_fps"], abs_tol=0.02, rel_tol=0.0005):
            rep.error(
                "E_REPORT_FPS_MISMATCH",
                "quality_report.actual_average_fps=%r 与 metadata.actual_average_fps=%r 不一致"
                % (report["actual_average_fps"], facts["actual_average_fps"]),
                file=file,
                field="actual_average_fps",
            )
    if isinstance(report.get("recording_integrity"), str) and facts.get("recording_integrity") is not None:
        if report["recording_integrity"] != facts["recording_integrity"]:
            rep.error(
                "E_REPORT_INTEGRITY_MISMATCH",
                "quality_report.recording_integrity=%r 与 metadata.recording_integrity=%r 不一致"
                % (report["recording_integrity"], facts["recording_integrity"]),
                file=file,
                field="recording_integrity",
            )

    # --- CSV-derived anomaly counts ---
    if csv_info["exists"] and csv_info["header_ok"]:
        if is_int(report.get("timestamp_anomalies")):
            if report["timestamp_anomalies"] != csv_info["anomaly_row_count"]:
                rep.error(
                    "E_REPORT_TIMESTAMP_ANOMALIES_MISMATCH",
                    "quality_report.timestamp_anomalies=%d，timestamps.csv 中 anomaly_flag 非空的行数为 %d"
                    % (report["timestamp_anomalies"], csv_info["anomaly_row_count"]),
                    file=file,
                    field="timestamp_anomalies",
                )
        details = report.get("timestamp_anomaly_details")
        if isinstance(details, dict):
            missing_keys = [k for k in ANOMALY_DETAIL_KEYS if k not in details]
            if missing_keys:
                rep.warning("W_ANOMALY_DETAIL_KEY_MISSING", "timestamp_anomaly_details 缺少键：%s" % ",".join(missing_keys), file=file)
            for key, value in details.items():
                if not is_int(value) or value < 0:
                    rep.error("E_FIELD_TYPE", "timestamp_anomaly_details.%s 必须是非负整数（实际 %r）" % (key, value), file=file)
                    continue
                expected = csv_info["anomaly_counts"].get(key, 0)
                if value != expected:
                    rep.error(
                        "E_REPORT_ANOMALY_DETAIL_MISMATCH",
                        "timestamp_anomaly_details.%s=%d，而 timestamps.csv 中含该标志的行数为 %d" % (key, value, expected),
                        file=file,
                        field="timestamp_anomaly_details.%s" % key,
                    )
        if is_int(report.get("suspected_duplicate_frames")):
            if report["suspected_duplicate_frames"] != csv_info["payload_duplicate_count"]:
                rep.error(
                    "E_REPORT_SUSPECTED_DUP_MISMATCH",
                    "quality_report.suspected_duplicate_frames=%d，而 timestamps.csv 中 payload_duplicate 行数为 %d"
                    % (report["suspected_duplicate_frames"], csv_info["payload_duplicate_count"]),
                    file=file,
                    field="suspected_duplicate_frames",
                )
        if csv_info.get("has_stream_discontinuity") and is_int(report.get("stream_interruptions")) and report["stream_interruptions"] == 0:
            rep.warning("W_STREAM_INTERRUPTIONS_COUNT", "timestamps.csv 有 stream_discontinuity 行，但 stream_interruptions=0", file=file)

    # --- video_timestamp_gaps ---
    gaps = report.get("video_timestamp_gaps")
    if isinstance(gaps, list):
        valid_entries = 0
        pair_set = set()
        for gi, g in enumerate(gaps):
            if not isinstance(g, dict):
                rep.error("E_REPORT_GAP_ENTRY_INVALID", "video_timestamp_gaps[%d] 不是对象" % gi, file=file)
                continue
            missing = [k for k in ("from_frame", "to_frame", "gap_ms", "expected_ms") if k not in g]
            if missing:
                rep.error("E_REPORT_GAP_ENTRY_INVALID", "video_timestamp_gaps[%d] 缺少字段 %s" % (gi, ",".join(missing)), file=file)
                continue
            if not (is_int(g["from_frame"]) and is_int(g["to_frame"]) and is_number(g["gap_ms"]) and is_number(g["expected_ms"])):
                rep.error("E_REPORT_GAP_ENTRY_INVALID", "video_timestamp_gaps[%d] 字段类型错误" % gi, file=file)
                continue
            valid_entries += 1
            pair_set.add((g["from_frame"], g["to_frame"]))
            rows = csv_info.get("rows") or []
            if is_int(g["from_frame"]) and is_int(g["to_frame"]) and 0 <= g["from_frame"] < g["to_frame"] < len(rows):
                a = rows[g["from_frame"]]["source_pts"]
                b = rows[g["to_frame"]]["source_pts"]
                if is_int(a) and is_int(b):
                    actual_ms = (b - a) / 90.0
                    if abs(actual_ms - g["gap_ms"]) > 0.05:
                        rep.error(
                            "E_REPORT_GAP_MS_MISMATCH",
                            "video_timestamp_gaps[%d].gap_ms=%r 与 timestamps.csv 中帧 %d→%d 的 PTS 差 %.3f ms 不一致"
                            % (gi, g["gap_ms"], g["from_frame"], g["to_frame"], actual_ms),
                            file=file,
                        )
            elif is_int(g["to_frame"]) and 0 <= g["to_frame"] < len(rows):
                pass
            if is_int(g["to_frame"]) and 0 <= g["to_frame"] < len(rows):
                if "pts_gap" not in rows[g["to_frame"]]["flags"]:
                    rep.warning(
                        "W_REPORT_GAP_FLAG_MISSING",
                        "video_timestamp_gaps[%d] 指向帧 %d，但该行 anomaly_flag 未标 pts_gap" % (gi, g["to_frame"]),
                        file=file,
                    )
        if csv_info.get("usable_pts"):
            expected_pairs = {(g["from_frame"], g["to_frame"]) for g in csv_info.get("pts_gaps", [])}
            if pair_set != expected_pairs:
                rep.warning(
                    "W_REPORT_GAP_LIST_DIFF",
                    "video_timestamp_gaps 与按 timestamps.csv 重算的 PTS gap 列表不一致（报告 %d 条，重算 %d 条）"
                    % (len(pair_set), len(expected_pairs)),
                    file=file,
                )
    elif "video_timestamp_gaps" in report:
        pass  # type error reported above

    # --- recording_integrity_details ---
    det = report.get("recording_integrity_details")
    if isinstance(det, dict):
        for key in ("clean_stop", "muxer_errors", "network_lost", "storage_error", "truncated", "recovered_from_partial"):
            if key not in det:
                rep.warning("W_INTEGRITY_DETAIL_MISSING", "recording_integrity_details 缺少字段 %s" % key, file=file)
        for key, spec in (
            ("clean_stop", "bool"),
            ("muxer_errors", "int"),
            ("network_lost", "bool"),
            ("storage_error", "bool"),
            ("truncated", "bool"),
            ("recovered_from_partial", "bool"),
        ):
            if key in det and det[key] is not None and not _type_ok(det[key], spec):
                rep.error("E_FIELD_TYPE", "recording_integrity_details.%s 类型错误（期望 %s 或 null；未知请用 null，不要伪造 false/0）" % (key, spec), file=file, field="recording_integrity_details.%s" % key)
        if report.get("recording_integrity") == "complete":
            conflicts = []
            if det.get("clean_stop") is False:
                conflicts.append("clean_stop=false")
            if isinstance(det.get("muxer_errors"), int) and det["muxer_errors"] > 0:
                conflicts.append("muxer_errors>0")
            for key in ("network_lost", "storage_error", "truncated", "recovered_from_partial"):
                if det.get(key) is True:
                    conflicts.append("%s=true" % key)
            if conflicts:
                rep.error(
                    "E_INTEGRITY_DETAIL_CONFLICT",
                    "recording_integrity='complete' 但 recording_integrity_details 显示 %s" % ", ".join(conflicts),
                    file=file,
                )
        if isinstance(det.get("muxer_errors"), int) and det["muxer_errors"] < 0:
            rep.error("E_FIELD_RANGE", "recording_integrity_details.muxer_errors 不能为负", file=file)

    # --- modality switch details / rate ---
    details = report.get("modality_switch_details")
    if isinstance(details, dict):
        for key in ("events", "commands_sent", "commands_ok", "verified_switches", "failed_or_unsent"):
            if key not in details:
                rep.warning("W_SWITCH_DETAIL_KEY_MISSING", "modality_switch_details 缺少字段 %s" % key, file=file)
            elif not is_int(details[key]) or details[key] < 0:
                rep.error("E_FIELD_TYPE", "modality_switch_details.%s 必须是非负整数" % key, file=file)
        expected_map = {
            "events": event_info["count"],
            "commands_sent": event_info["commands_sent"],
            "commands_ok": event_info["commands_ok"],
            "verified_switches": event_info["verified"],
            "failed_or_unsent": event_info["failed_or_unsent"],
        }
        for key, expected in expected_map.items():
            if is_int(details.get(key)) and details[key] != expected:
                rep.error(
                    "E_REPORT_SWITCH_DETAIL_MISMATCH",
                    "modality_switch_details.%s=%d，按 switch_events.json 应为 %d" % (key, details[key], expected),
                    file=file,
                    field="modality_switch_details.%s" % key,
                )
    if is_number(report.get("modality_switch_command_success_rate")):
        expected_rate = event_info["success_rate"]
        if expected_rate is None:
            rep.error(
                "E_REPORT_SWITCH_RATE_MISMATCH",
                "commands_sent=0 时 modality_switch_command_success_rate 必须为 null（实际 %r）"
                % report["modality_switch_command_success_rate"],
                file=file,
            )
        elif abs(report["modality_switch_command_success_rate"] - expected_rate) > 1e-6:
            rep.error(
                "E_REPORT_SWITCH_RATE_MISMATCH",
                "modality_switch_command_success_rate=%r，按事件应为 %.6f"
                % (report["modality_switch_command_success_rate"], expected_rate),
                file=file,
            )
    elif report.get("modality_switch_command_success_rate") is None and event_info["success_rate"] is not None:
        rep.error(
            "E_REPORT_SWITCH_RATE_MISMATCH",
            "commands_sent=%d 时 modality_switch_command_success_rate 不能为 null，应为 %.6f"
            % (event_info["commands_sent"], event_info["success_rate"]),
            file=file,
        )
    mv = report.get("modality_switch_verification")
    if isinstance(mv, str) and facts.get("modality_verification_status") is not None and mv != facts["modality_verification_status"]:
        rep.error(
            "E_REPORT_MODALITY_VERIFICATION_MISMATCH",
            "quality_report.modality_switch_verification=%r 与 metadata.modality_verification_status=%r 不一致"
            % (mv, facts["modality_verification_status"]),
            file=file,
        )

    # --- phase fps ---
    for key in ("rgb_phase_fps", "nir_phase_fps", "transition_phase_fps"):
        value = report.get(key)
        if value is not None and is_number(value) and value <= 0:
            rep.error("E_REPORT_PHASE_FPS_INVALID", "%s 非 null 时必须为正数（实际 %r）" % (key, value), file=file)
    any_phase = any(is_number(report.get(k)) for k in ("rgb_phase_fps", "nir_phase_fps", "transition_phase_fps"))
    if any_phase:
        has_evidence = event_info["verified"] > 0 or bool(annotations and annotations.get("transitions"))
        if not has_evidence:
            rep.warning(
                "W_PHASE_FPS_UNGROUNDED",
                "报告给出了 modality 阶段 FPS，但既无 verified 事件也无 annotations.json 过渡帧标注",
                file=file,
            )

    # --- data_quality_status vs report observations ---
    if facts.get("data_quality_status") == "ok":
        conflicts = []
        if is_int(report.get("timestamp_anomalies")) and report["timestamp_anomalies"] > 0:
            conflicts.append("timestamp_anomalies>0")
        if is_int(report.get("suspected_duplicate_frames")) and report["suspected_duplicate_frames"] > 0:
            conflicts.append("suspected_duplicate_frames>0")
        if isinstance(gaps, list) and gaps:
            conflicts.append("video_timestamp_gaps 非空")
        if is_int(report.get("stream_interruptions")) and report["stream_interruptions"] > 0:
            conflicts.append("stream_interruptions>0")
        if isinstance(report.get("recording_integrity"), str) and report["recording_integrity"] != "complete":
            conflicts.append("recording_integrity!=complete")
        if conflicts:
            rep.error(
                "E_STATUS_QUALITY_CONFLICT",
                "data_quality_status='ok' 但报告显示 %s；应为 needs_check / incomplete" % ", ".join(conflicts),
                file="metadata.json",
                field="data_quality_status",
            )

    # --- backup / provenance sanity ---
    odr = report.get("on_device_report")
    if is_decode_verified and isinstance(odr, dict):
        if isinstance(odr.get("verification_level"), str) and odr["verification_level"] == "decode_verified":
            rep.warning("W_ON_DEVICE_REPORT_SUSPICIOUS", "on_device_report.verification_level 已是 decode_verified（应保留设备原始报告）", file=file)
    if has_backup and not isinstance(odr, dict) and not is_decode_verified:
        rep.warning("W_ON_DEVICE_BACKUP_UNREFERENCED", "存在 quality_report.on_device.json 但 quality_report.json 未引用 on_device_report", file=file)

    # --- metadata duration vs CSV PTS (only when PTS monotonic) ---
    if csv_info.get("usable_pts") and csv_info.get("pts_info") and not csv_info.get("has_non_monotonic"):
        calc_dur = csv_info["duration_s"]
        calc_fps = csv_info["actual_average_fps"]
        if calc_dur is not None and facts.get("duration_s") is not None:
            if not _close(facts["duration_s"], calc_dur, abs_tol=0.02, rel_tol=0.0005):
                rep.error(
                    "E_DURATION_INCONSISTENT",
                    "metadata.duration_s=%r 与 timestamps.csv 按 (last-first)/90000+中位间隔 计算得到的 %.6f s 不一致"
                    % (facts["duration_s"], calc_dur),
                    file="metadata.json",
                    field="duration_s",
                )
        if calc_fps is not None and facts.get("actual_average_fps") is not None:
            if not _close(facts["actual_average_fps"], calc_fps, abs_tol=0.02, rel_tol=0.0005):
                rep.error(
                    "E_FPS_DURATION_INCONSISTENT",
                    "metadata.actual_average_fps=%r 与 timestamps.csv 实算 %.4f 不一致" % (facts["actual_average_fps"], calc_fps),
                    file="metadata.json",
                    field="actual_average_fps",
                )

    return report


# ---------------------------------------------------------------------------
# capture.log / annotations.json
# ---------------------------------------------------------------------------


def _load_log(path: Path, rep: Collector):
    if not path.is_file():
        return None
    try:
        text, had_bom, err = read_utf8(path)
    except OSError as exc:
        rep.error("E_FILE_UNREADABLE", "无法读取 capture.log：%s" % exc, file="capture.log")
        return None
    if err:
        rep.error("E_CSV_ENCODING", "capture.log 不是有效 UTF-8：%s" % err, file="capture.log")
        return ""
    if had_bom:
        rep.warning("W_BOM", "capture.log 带 UTF-8 BOM", file="capture.log")
    if text is None:
        return ""
    lines = text.splitlines()
    if not any(line.strip() for line in lines):
        rep.warning("W_CAPTURE_LOG_EMPTY", "capture.log 为空（应记录连接/录像/封装等事件）", file="capture.log")
        return text
    bad = 0
    first_bad = None
    for i, line in enumerate(lines, 1):
        if not line.strip():
            continue
        if re.match(
            r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z\s+(?:DEBUG|INFO|WARN|WARNING|ERROR|FATAL)\s+\S+\s+",
            line,
        ):
            continue
        bad += 1
        if first_bad is None:
            first_bad = i
    if bad:
        rep.warning(
            "W_LOG_FORMAT",
            "capture.log 有 %d 行不符合 `<ISO-8601 UTC> <LEVEL> <component> <message>` 格式（首个在第 %s 行）"
            % (bad, first_bad),
            file="capture.log",
        )
    return text


def _load_annotations(seq_dir: Path, facts, event_info, rep: Collector):
    path = seq_dir / "annotations.json"
    if not path.is_file():
        return None
    doc, _ = _json_doc(path, rep, "annotations.json", required=False)
    if doc is None:
        return None
    if not isinstance(doc, dict):
        rep.error("E_JSON_NOT_OBJECT", "annotations.json 顶层必须是对象", file="annotations.json")
        return None
    for key in ("schema_version", "sequence_id", "annotator_id", "annotated_at_utc", "transitions"):
        if key not in doc:
            rep.error("E_FIELD_MISSING", "annotations.json 缺少字段 %s" % key, file="annotations.json", field=key)
    if doc.get("schema_version") != SCHEMA_VERSION:
        rep.error("E_SCHEMA_VERSION_INVALID", "annotations.schema_version 必须为 %r" % SCHEMA_VERSION, file="annotations.json")
    exp = facts.get("sequence_id")
    if isinstance(doc.get("sequence_id"), str) and exp and doc["sequence_id"] != exp:
        rep.error("E_SEQUENCE_ID_MISMATCH", "annotations.sequence_id=%r 与 metadata.sequence_id=%r 不一致" % (doc["sequence_id"], exp), file="annotations.json")
    if isinstance(doc.get("annotated_at_utc"), str):
        _, err = _parse_dt(doc["annotated_at_utc"])
        if err:
            rep.error("E_TIMESTAMP_FORMAT", "annotations.annotated_at_utc 不是 UTC ISO-8601", file="annotations.json")
    transitions = doc.get("transitions")
    if not isinstance(transitions, list):
        rep.error("E_FIELD_TYPE", "annotations.transitions 必须是数组", file="annotations.json", field="transitions")
        return doc
    seen = set()
    for i, tr in enumerate(transitions):
        if not isinstance(tr, dict):
            rep.error("E_ANNOTATION_INVALID", "annotations.transitions[%d] 不是对象" % i, file="annotations.json")
            continue
        eid = tr.get("event_id")
        if isinstance(eid, str) and eid not in event_info["event_ids"]:
            rep.error("E_ANNOTATION_UNKNOWN_EVENT", "annotations.transitions[%d].event_id=%r 不在 switch_events.json 中" % (i, eid), file="annotations.json")
        if eid in seen:
            rep.warning("W_ANNOTATION_DUPLICATE_EVENT", "annotations 中 event_id=%r 出现多次" % eid, file="annotations.json")
        seen.add(eid)
        a = tr.get("actual_transition_start_frame")
        b = tr.get("actual_transition_end_frame")
        seq_len = facts.get("total_frames")
        if not (is_int(a) and is_int(b)):
            rep.error("E_ANNOTATION_INVALID", "annotations.transitions[%d] 的 actual_transition_*_frame 必须为整数" % i, file="annotations.json")
        else:
            if a < 0 or b < a or (is_int(seq_len) and seq_len and b >= seq_len):
                rep.error("E_ANNOTATION_FRAME_RANGE", "annotations.transitions[%d] 帧范围 (%d,%d) 无效" % (i, a, b), file="annotations.json")
        vstat = tr.get("verification_status")
        if vstat not in ("unverified", "verified", "failed"):
            rep.error("E_ANNOTATION_INVALID", "annotations.transitions[%d].verification_status=%r 无效" % (i, vstat), file="annotations.json")
        # sync warning with switch_events
        if isinstance(eid, str):
            for ev in event_info["events"]:
                if ev["event_id"] == eid:
                    if is_int(a) and is_int(b) and (ev.get("asf") != a or ev.get("aef") != b):
                        rep.warning("W_ANNOTATION_NOT_SYNCED", "annotations 中 %s 的过渡帧与 switch_events.json 不一致（人工标注应回写事件）" % eid, file="annotations.json")
                    if vstat == "verified" and ev.get("ver") != "verified":
                        rep.warning("W_ANNOTATION_NOT_SYNCED", "annotations 中 %s 标记 verified 但 switch_events.json 未同步" % eid, file="annotations.json")
                    break
    return doc


def _scan_secrets(seq_dir: Path, rep: Collector):
    suffixes = {".json", ".csv", ".log", ".txt", ".md"}
    hits_total = 0
    for path in sorted(seq_dir.iterdir()):
        if not path.is_file() or path.suffix.lower() not in suffixes:
            continue
        try:
            if path.stat().st_size > 8 * 1024 * 1024:
                continue
            text, _, err = read_utf8(path)
        except OSError:
            continue
        if err or text is None:
            continue
        hits = find_secret_leaks(text, path.name)
        for hit in hits[:10]:
            rep.error(
                "E_SECRET_LEAK",
                "公开文件疑似泄露凭据（%s，第 %d 行）：%s" % (hit["kind"], hit["line"], hit["excerpt"]),
                file=path.name,
                line=hit["line"],
                kind=hit["kind"],
            )
        hits_total += len(hits)
    return hits_total


# ---------------------------------------------------------------------------
# Sequence validation
# ---------------------------------------------------------------------------


def _empty_seq_result(seq_dir: Path):
    return {
        "sequence_id": seq_dir.name,
        "path": str(seq_dir),
        "valid": False,
        "passed": False,
        "errors": [],
        "warnings": [],
        "facts": {},
    }


def _sequence_result(seq_dir: Path, rep: Collector, facts, extra=None):
    rep.finish()
    res = {
        "sequence_id": rep.sequence_id or seq_dir.name,
        "path": str(seq_dir),
        "valid": len(rep.errors) == 0,
        "passed": False,
        "errors": list(rep.errors),
        "warnings": list(rep.warnings),
        "facts": facts or {},
    }
    if extra:
        res.update(extra)
    return res


def validate_sequence(seq_dir: Path, _strict=False):
    """Validate one sequence directory.  Returns (result_dict, metadata_or_None)."""
    seq_dir = Path(seq_dir)
    rep = Collector(seq_dir.name)
    meta = None
    facts = {}

    if not seq_dir.is_dir():
        rep.error("E_TARGET_NOT_FOUND", "序列目录不存在：%s" % seq_dir)
        res = _sequence_result(seq_dir, rep, facts)
        res["passed"] = False
        return res, None

    # default files existence (so a missing metadata does not hide other gaps)
    defaults = {
        "metadata.json": "metadata.json",
        "video.mp4": "video.mp4",
        "timestamps.csv": "timestamps.csv",
        "switch_events.json": "switch_events.json",
        "quality_report.json": "quality_report.json",
        "capture.log": "capture.log",
    }
    for name in defaults:
        if not (seq_dir / name).is_file():
            rep.error("E_FILE_MISSING", "缺少必需文件 %s" % name, file=name)

    meta_value, meta_exists = _json_doc(seq_dir / "metadata.json", rep, "metadata.json")
    if not meta_exists or meta_value is None:
        res = _sequence_result(seq_dir, rep, facts)
        res["passed"] = res["valid"]
        return res, None
    if not isinstance(meta_value, dict):
        rep.error("E_JSON_NOT_OBJECT", "metadata.json 顶层必须是对象", file="metadata.json")
        res = _sequence_result(seq_dir, rep, facts)
        res["passed"] = res["valid"]
        return res, None
    meta = meta_value
    if isinstance(meta.get("sequence_id"), str) and meta["sequence_id"]:
        rep.sequence_id = meta["sequence_id"]
    facts = _validate_metadata(seq_dir, meta, rep) or facts
    rep.sequence_id = facts.get("sequence_id") or seq_dir.name

    # resolve the five metadata-referenced files
    path_fields = [
        ("video_file", "video.mp4"),
        ("quality_report_file", "quality_report.json"),
        ("switch_events_file", "switch_events.json"),
        ("timestamps_file", "timestamps.csv"),
        ("capture_log_file", "capture.log"),
    ]
    paths = {}
    for field, default in path_fields:
        raw = meta.get(field)
        if raw is None or (isinstance(raw, str) and not raw.strip()):
            raw = default
        safe = _safe_rel(seq_dir, raw, rep, field)
        if safe is None:
            paths[field] = seq_dir / default
            continue
        paths[field] = seq_dir / safe
        if safe != default:
            rep.warning("W_NONSTANDARD_FILENAME", "metadata.%s=%r 与约定文件名 %r 不同" % (field, safe, default), file="metadata.json", field=field)
        if not paths[field].is_file():
            # already reported once above for the default name; report only custom names
            if safe != default:
                rep.error("E_FILE_MISSING", "metadata.%s 指向的文件不存在：%s" % (field, safe), file=safe)

    video_path = paths["video_file"]
    facts["video_exists"] = video_path.is_file()
    if facts["video_exists"]:
        facts["video_size_bytes"] = video_path.stat().st_size
    else:
        facts["video_size_bytes"] = None

    # capture.log (needed by event checks for NOT_SENT_* explanations)
    log_text = _load_log(paths["capture_log_file"], rep)

    # timestamps.csv
    csv_info = _validate_csv(seq_dir, paths["timestamps_file"], rep, facts)
    facts["csv_rows"] = csv_info.get("row_count")
    facts["csv_duration_s"] = csv_info.get("duration_s")
    facts["csv_actual_fps"] = csv_info.get("actual_average_fps")

    # switch_events.json
    events_doc, events_exists = _json_doc(paths["switch_events_file"], rep, "switch_events.json")
    event_info = _validate_events(events_doc, meta, facts, csv_info, log_text, rep)

    # quality_report.json
    report_doc, report_exists = _json_doc(paths["quality_report_file"], rep, "quality_report.json")
    backup_path = seq_dir / "quality_report.on_device.json"
    has_backup = backup_path.is_file()
    if has_backup:
        _json_doc(backup_path, rep, "quality_report.on_device.json", required=False)
    annotations = _load_annotations(seq_dir, facts, event_info, rep)
    _validate_report(report_doc if isinstance(report_doc, dict) else None, meta, facts, csv_info, event_info, annotations, has_backup, rep)

    # cross-file note: report generator etc for facts
    if isinstance(report_doc, dict):
        facts["generator"] = report_doc.get("generator")
        facts["verification_level"] = report_doc.get("verification_level")
        facts["report_frozen_frames"] = report_doc.get("frozen_frames")
        facts["report_decode_errors"] = report_doc.get("decode_errors")
    else:
        facts["generator"] = None
        facts["verification_level"] = None

    # secret scan
    secret_hits = _scan_secrets(seq_dir, rep)
    facts["secret_hits"] = secret_hits

    res = _sequence_result(seq_dir, rep, facts, extra={"counts": {"errors": len(rep.errors), "warnings": len(rep.warnings)}})
    res["passed"] = res["valid"]
    return res, meta


# ---------------------------------------------------------------------------
# dataset_index.csv
# ---------------------------------------------------------------------------


def _validate_dataset_index(root: Path, seq_metas, rep: Collector):
    """Validate dataset_index.csv.  seq_metas: list of (seq_dir, meta_or_None)."""
    name = "dataset_index.csv"
    out = {"file": name, "exists": False, "valid": False, "rows": 0, "diffs": []}
    path = root / name
    if not path.is_file():
        rep.error("E_INDEX_MISSING", "数据集根目录缺少 dataset_index.csv", file=name)
        return out
    out["exists"] = True
    try:
        text, had_bom, err = read_utf8(path)
    except OSError as exc:
        rep.error("E_FILE_UNREADABLE", "无法读取 %s：%s" % (name, exc), file=name)
        return out
    if err:
        rep.error("E_CSV_ENCODING", "%s 不是有效 UTF-8：%s" % (name, err), file=name)
        return out
    if had_bom:
        rep.warning("W_BOM", "%s 带 UTF-8 BOM" % name, file=name)
    # secret scan on the index as well
    for hit in find_secret_leaks(text or "", name)[:10]:
        rep.error("E_SECRET_LEAK", "dataset_index.csv 疑似泄露凭据（第 %d 行）：%s" % (hit["line"], hit["excerpt"]), file=name)

    try:
        rows = list(csv.reader(io.StringIO(text or "", newline="")))
    except csv.Error as exc:
        rep.error("E_CSV_PARSE", "%s 无法解析：%s" % (name, exc), file=name)
        return out
    if not rows:
        rep.error("E_INDEX_HEADER", "%s 为空" % name, file=name)
        return out
    header = rows[0]
    if header != INDEX_COLUMNS:
        rep.error(
            "E_INDEX_HEADER",
            "dataset_index.csv 表头必须严格等于 schema 1.0 的 14 列（实际：%s）" % ",".join(header[:16]),
            file=name,
        )
        return out
    data_rows = []
    for i, row in enumerate(rows[1:], 1):
        if not any(str(c).strip() for c in row):
            rep.warning("W_INDEX_BLANK_ROW", "dataset_index.csv 第 %d 行是空行" % (i + 1), file=name)
            continue
        if len(row) != len(INDEX_COLUMNS):
            rep.error(
                "E_INDEX_ROW_COLUMNS",
                "dataset_index.csv 第 %d 行有 %d 列，应为 %d 列" % (i + 1, len(row), len(INDEX_COLUMNS)),
                file=name,
                row=i,
            )
            row = (row + [""] * len(INDEX_COLUMNS))[: len(INDEX_COLUMNS)]
        data_rows.append(row)
    out["rows"] = len(data_rows)

    # expected rows from metadata
    expected_rows = []
    expected_ids = set()
    for seq_dir, meta in seq_metas:
        if not isinstance(meta, dict):
            continue
        row_meta = dict(meta)
        if not isinstance(row_meta.get("sequence_id"), str) or not row_meta["sequence_id"]:
            row_meta["sequence_id"] = seq_dir.name
        expected_rows.append([str(row_meta.get(c)) if row_meta.get(c) is not None else "" for c in INDEX_COLUMNS])
        expected_ids.add(row_meta["sequence_id"])
    expected_rows.sort(key=lambda r: r[0])
    actual_ids = [r[0] if r else "" for r in data_rows]
    for i, aid in enumerate(actual_ids):
        if aid and aid not in expected_ids:
            # reported via compare_index_rows as extra_row; add explicit too when
            # metadata could not be loaded for that sequence.
            pass

    diffs = compare_index_rows(data_rows, expected_rows)
    out["diffs"] = diffs
    messages = {
        "row_count": "dataset_index.csv 数据行数 %s，按序列 metadata 应为 %s",
        "extra_row": "dataset_index.csv 第 %s 行是过期/多余行（sequence_id=%s）",
        "missing_row": "dataset_index.csv 缺少序列 %s 的行",
        "duplicate_row": "dataset_index.csv 第 %s 行 sequence_id 重复",
        "value": "dataset_index.csv 第 %s 行 %s 列=%r，按 metadata 应为 %r",
        "order": "dataset_index.csv 未按 sequence_id 排序",
    }
    for d in diffs:
        kind = d.get("kind")
        if kind == "row_count":
            rep.error("E_INDEX_ROW_COUNT", messages[kind] % (d["actual"], d["expected"]), file=name)
        elif kind == "extra_row":
            rep.error("E_INDEX_ROW_EXTRA", messages[kind] % (d["row"], d["actual"]), file=name, row=d["row"])
        elif kind == "missing_row":
            rep.error("E_INDEX_ROW_MISSING", messages[kind] % d["expected"], file=name)
        elif kind == "duplicate_row":
            rep.error("E_INDEX_ROW_DUPLICATE", messages[kind] % d["row"], file=name, row=d["row"])
        elif kind == "value":
            rep.error("E_INDEX_ROW_VALUE", messages[kind] % (d["row"], d["column"], d["actual"], d["expected"]), file=name, row=d["row"], column=d["column"])
        elif kind == "order":
            rep.error("E_INDEX_ORDER", messages[kind], file=name)

    # If metadata failed to load we cannot rebuild the expected row; report stale/missing
    # explicitly so a corrupt sequence does not silently vanish from index checks.
    loaded_ids = expected_ids
    for i, aid in enumerate(actual_ids):
        if aid and aid not in loaded_ids and not any(d.get("kind") == "extra_row" and d.get("actual") == aid for d in diffs):
            rep.error("E_INDEX_ROW_EXTRA", "dataset_index.csv 第 %d 行 sequence_id=%r 没有对应的可读 metadata" % (i + 2, aid), file=name, row=i + 1)
    out["valid"] = not any(e.get("code", "").startswith("E_INDEX") for e in rep.errors)
    return out


# ---------------------------------------------------------------------------
# Target resolution
# ---------------------------------------------------------------------------


def _looks_like_sequence(path: Path):
    if (path / "metadata.json").is_file() or (path / "video.mp4").is_file():
        return True
    if SEQUENCE_DIR_RE.match(path.name) and any((path / n).exists() for n in ("timestamps.csv", "switch_events.json", "quality_report.json")):
        return True
    return False


def validate_target(target: str, strict: bool = False):
    """Validate a sequence directory, a dataset root, metadata.json or dataset_index.csv."""
    p = Path(target).expanduser()
    base = {
        "tool": "validate_dataset",
        "tool_version": TOOL_VERSION,
        "schema_version": SCHEMA_VERSION,
        "target": str(p.resolve()) if p.exists() else str(p),
        "strict": bool(strict),
        "valid": False,
        "passed": False,
        "kind": None,
        "errors": [],
        "warnings": [],
        "sequences": [],
        "dataset_index": None,
        "summary": {},
    }

    # --- resolve target ---
    if not p.exists():
        base["kind"] = "missing"
        base["errors"].append({"code": "E_TARGET_NOT_FOUND", "message": "目标路径不存在：%s" % target})
        base["summary"] = {"sequences": 0, "valid_sequences": 0, "errors": 1, "warnings": 0}
        return base

    if p.is_file():
        if p.name == "metadata.json":
            p = p.parent
        elif p.name == "dataset_index.csv":
            p = p.parent
        else:
            base["kind"] = "unsupported"
            base["errors"].append({"code": "E_TARGET_NOT_SEQUENCE", "message": "目标文件不受支持（应为 metadata.json 或 dataset_index.csv）：%s" % target})
            base["summary"] = {"sequences": 0, "valid_sequences": 0, "errors": 1, "warnings": 0}
            return base

    if not p.is_dir():
        base["kind"] = "unsupported"
        base["errors"].append({"code": "E_TARGET_NOT_SEQUENCE", "message": "目标不是目录：%s" % target})
        base["summary"] = {"sequences": 0, "valid_sequences": 0, "errors": 1, "warnings": 0}
        return base

    # decide single sequence vs dataset root
    is_sequence = _looks_like_sequence(p)
    if is_sequence:
        res, _meta = validate_sequence(p, _strict=strict)
        res["passed"] = res["valid"] and (not strict or not res["warnings"])
        base["kind"] = "sequence"
        base["sequences"] = [res]
        base["errors"] = list(res["errors"])
        base["warnings"] = list(res["warnings"])
        base["summary"] = {
            "sequences": 1,
            "valid_sequences": 1 if res["valid"] else 0,
            "errors": len(base["errors"]),
            "warnings": len(base["warnings"]),
        }
        base["valid"] = res["valid"]
        base["passed"] = res["passed"]
        base["sequence_id"] = res["sequence_id"]
        return base

    # dataset root
    base["kind"] = "dataset"
    top = Collector(None)
    seq_dirs = []
    try:
        for child in sorted(p.iterdir(), key=lambda c: c.name):
            if child.is_dir() and SEQUENCE_DIR_RE.match(child.name):
                seq_dirs.append(child)
    except OSError as exc:
        top.error("E_TARGET_NOT_FOUND", "无法列出数据集目录：%s" % exc)
    if not seq_dirs:
        top.error("E_NO_SEQUENCES", "数据集目录下没有 CM_NNNNNN 序列目录：%s" % p)

    seq_results = []
    seq_metas = []
    for sd in seq_dirs:
        res, meta = validate_sequence(sd, _strict=strict)
        res["passed"] = res["valid"] and (not strict or not res["warnings"])
        seq_results.append(res)
        seq_metas.append((sd, meta))

    index_info = _validate_dataset_index(p, seq_metas, top)
    top.finish()

    all_errors = list(top.errors)
    all_warnings = list(top.warnings)
    for res in seq_results:
        all_errors.extend(res["errors"])
        all_warnings.extend(res["warnings"])
    base["errors"] = all_errors
    base["warnings"] = all_warnings
    base["sequences"] = seq_results
    base["dataset_index"] = index_info
    base["valid"] = len(all_errors) == 0
    base["passed"] = base["valid"] and (not strict or not all_warnings)
    base["summary"] = {
        "sequences": len(seq_results),
        "valid_sequences": sum(1 for r in seq_results if r["valid"]),
        "errors": len(all_errors),
        "warnings": len(all_warnings),
        "index_valid": index_info["valid"],
    }
    return base


# ---------------------------------------------------------------------------
# Text rendering
# ---------------------------------------------------------------------------


def _render_messages(messages, out):
    for m in messages:
        parts = ["ERROR" if m.get("code", "").startswith("E_") else "WARN", "[%s]" % m.get("code")]
        loc = m.get("file")
        if loc:
            parts.append("(%s%s)" % (loc, (":%s" % m["line"]) if m.get("line") else ""))
        parts.append(m.get("message", ""))
        out.append("  " + " ".join(parts))


def render_text(result):
    out = []
    out.append("CMOTB Capture dataset validation  (schema 1.0, validator %s)" % TOOL_VERSION)
    out.append("target: %s" % result.get("target", ""))
    out.append("kind:   %s" % result.get("kind", "?"))
    out.append("")
    if result.get("kind") == "dataset":
        for res in result.get("sequences", []):
            status = "OK  " if res.get("valid") else "FAIL"
            out.append("[%s] %s  (%d error(s), %d warning(s))" % (status, res.get("sequence_id"), len(res.get("errors", [])), len(res.get("warnings", []))))
            _render_messages(res.get("warnings", []), out)
            _render_messages(res.get("errors", []), out)
        idx = result.get("dataset_index")
        if idx:
            out.append("")
            out.append("dataset_index.csv: %s (%d data row(s), %d diff(s))" % ("OK" if idx.get("valid") else "FAIL", idx.get("rows", 0), len(idx.get("diffs", []))))
        top_errors = [e for e in result.get("errors", []) if not e.get("sequence_id") and not e.get("file", "").startswith(("metadata.json", "timestamps.csv", "switch_events.json", "quality_report.json", "capture.log", "annotations.json", "quality_report.on_device.json"))]
        top_warnings = [w for w in result.get("warnings", []) if not w.get("sequence_id") and not w.get("file", "").startswith(("metadata.json", "timestamps.csv", "switch_events.json", "quality_report.json", "capture.log", "annotations.json", "quality_report.on_device.json"))]
        if top_errors or top_warnings:
            out.append("")
            out.append("dataset-level findings:")
            _render_messages(top_warnings, out)
            _render_messages(top_errors, out)
    else:
        for res in result.get("sequences", []):
            out.append("sequence: %s" % res.get("sequence_id"))
            _render_messages(res.get("warnings", []), out)
            _render_messages(res.get("errors", []), out)
        if not result.get("sequences") and result.get("errors"):
            _render_messages(result.get("warnings", []), out)
            _render_messages(result.get("errors", []), out)
    summary = result.get("summary", {})
    out.append("")
    out.append(
        "summary: %s sequence(s), %s valid; %s error(s), %s warning(s)"
        % (summary.get("sequences", 0), summary.get("valid_sequences", 0), summary.get("errors", len(result.get("errors", []))), summary.get("warnings", len(result.get("warnings", []))))
    )
    if result.get("strict"):
        out.append("strict mode: warnings also fail validation")
    out.append("RESULT: %s" % ("VALID" if result.get("passed") else "INVALID"))
    return "\n".join(out)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser():
    parser = argparse.ArgumentParser(
        description="Validate CMOTB Capture sequences/datasets against schema 1.0 (structural & logical; no video decoding).",
    )
    parser.add_argument("target", help="sequence directory (CM_XXXXXX), dataset root, metadata.json or dataset_index.csv")
    parser.add_argument("--json", action="store_true", help="emit structured JSON (errors/warnings arrays, exit code 0/1)")
    parser.add_argument("--strict", action="store_true", help="warnings also make the result fail (exit 1)")
    parser.add_argument("--version", action="version", version="validate_dataset %s (schema 1.0)" % TOOL_VERSION)
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    for _stream in (sys.stdout, sys.stderr):
        try:
            if not _stream.isatty():
                _stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    try:
        result = validate_target(args.target, strict=args.strict)
    except Exception as exc:  # defensive: validator must never traceback on malformed data
        result = {
            "tool": "validate_dataset",
            "tool_version": TOOL_VERSION,
            "schema_version": SCHEMA_VERSION,
            "target": args.target,
            "strict": bool(args.strict),
            "valid": False,
            "passed": False,
            "kind": "error",
            "errors": [{"code": "E_VALIDATOR_INTERNAL", "message": "%s: %s" % (type(exc).__name__, exc)}],
            "warnings": [],
            "sequences": [],
            "dataset_index": None,
            "summary": {"sequences": 0, "valid_sequences": 0, "errors": 1, "warnings": 0},
        }
        if args.json:
            print(json.dumps(result, ensure_ascii=False, indent=2, default=str))
        else:
            print(render_text(result))
        return 1
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2, default=str))
    else:
        print(render_text(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
