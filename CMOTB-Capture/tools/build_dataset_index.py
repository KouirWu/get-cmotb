#!/usr/bin/env python3
"""Rebuild or check a CMOTB Capture ``dataset_index.csv`` from sequence metadata.

The index is *derived* data: every row is computed from that sequence's
``metadata.json`` using the same canonical row format as the Android app
(``cmotb_common.INDEX_COLUMNS`` / ``index_row_for_metadata``).  The source
sequence directories are never modified.

Usage:
  python tools/build_dataset_index.py <dataset-root>
  python tools/build_dataset_index.py <dataset-root> --check
  python tools/build_dataset_index.py <dataset-root> --check --json
  python tools/build_dataset_index.py <dataset-root> --output other/dataset_index.csv

Exit codes: 0 = successfully rebuilt / index is up to date, 1 = error or
(--check) stale/missing index, 2 = bad invocation.
"""

from __future__ import annotations

import argparse
import csv
import io
import json
import os
import sys
from pathlib import Path

try:
    from . import cmotb_common as cc
except ImportError:  # plain script execution
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import cmotb_common as cc

INDEX_FILENAME = "dataset_index.csv"


def _read_json(path):
    with open(path, "r", encoding="utf-8-sig") as fh:
        return json.load(fh)


def discover_sequence_dirs(root):
    """Return (sequence_dirs, warnings) for a dataset root."""
    root = Path(root)
    warnings = []
    dirs = []
    for entry in sorted(root.iterdir(), key=lambda p: p.name):
        if not entry.is_dir() or entry.name.startswith(".") or entry.name.startswith("_"):
            continue
        has_meta = (entry / "metadata.json").is_file()
        if entry.name.startswith("CM_"):
            dirs.append(entry)
        elif has_meta:
            warnings.append("目录 %s 含 metadata.json 但名称不是 CM_ 前缀，已纳入索引" % entry.name)
            dirs.append(entry)
    return dirs, warnings


def build_index(root, *, output=None, check=False):
    """Build (or check) dataset_index.csv for *root*.

    Returns a JSON-serialisable dict with ``ok``, ``status``, ``rows`` ...
    Never raises for ordinary data problems; they are reported in ``errors``.
    """
    root = Path(root)
    result = {
        "root": str(root.resolve()) if root.exists() else str(root),
        "index_path": None,
        "status": "error",
        "ok": False,
        "sequence_count": 0,
        "written": False,
        "changed": None,
        "errors": [],
        "warnings": [],
        "diffs": [],
    }
    if not root.is_dir():
        result["errors"].append("dataset 根目录不存在或不是目录: %s" % root)
        return result
    index_path = Path(output) if output else root / INDEX_FILENAME
    result["index_path"] = str(index_path.resolve())

    dirs, warnings = discover_sequence_dirs(root)
    result["warnings"].extend(warnings)
    metas = []
    for d in dirs:
        mp = d / "metadata.json"
        if not mp.is_file():
            result["errors"].append("序列 %s 缺少 metadata.json，无法生成索引行" % d.name)
            continue
        try:
            meta = _read_json(mp)
        except (OSError, ValueError) as exc:
            result["errors"].append("序列 %s metadata.json 无法解析: %s" % (d.name, exc))
            continue
        if not isinstance(meta, dict):
            result["errors"].append("序列 %s metadata.json 不是 JSON 对象" % d.name)
            continue
        metas.append(meta)
    result["sequence_count"] = len(metas)
    if result["errors"]:
        result["status"] = "error"
        return result

    metas.sort(key=lambda m: str(m.get("sequence_id") or ""))
    text = cc.build_index_csv_text(metas)
    rows = [cc.index_row_for_metadata(m) for m in metas]

    if check:
        if not index_path.is_file():
            result["errors"].append("dataset_index.csv 不存在: %s" % index_path)
            result["status"] = "stale"
            return result
        try:
            raw = index_path.read_text(encoding="utf-8-sig")
        except OSError as exc:
            result["errors"].append("dataset_index.csv 无法读取: %s" % exc)
            result["status"] = "error"
            return result
        parsed = list(csv.reader(io.StringIO(raw, newline="")))
        parsed = [r for r in parsed if any(c.strip() for c in r)]
        if not parsed or parsed[0] != cc.INDEX_COLUMNS:
            result["errors"].append("dataset_index.csv 表头不符合预期")
            result["status"] = "stale"
            return result
        actual_rows = parsed[1:]
        diffs = cc.compare_index_rows(actual_rows, rows)
        result["diffs"] = diffs
        result["changed"] = bool(diffs)
        if diffs:
            result["status"] = "stale"
            return result
        result["status"] = "up_to_date"
        result["ok"] = True
        return result

    # rebuild mode
    old = None
    if index_path.is_file():
        try:
            old = index_path.read_text(encoding="utf-8-sig")
        except OSError:
            old = None
    changed = old != text
    try:
        index_path.parent.mkdir(parents=True, exist_ok=True)
        with open(index_path, "w", encoding="utf-8", newline="") as fh:
            fh.write(text)
    except OSError as exc:
        result["errors"].append("写入 %s 失败: %s" % (index_path, exc))
        result["status"] = "error"
        return result
    result["written"] = True
    result["changed"] = changed
    result["status"] = "rebuilt"
    result["ok"] = True
    result["rows"] = [
        {col: row[i] for i, col in enumerate(cc.INDEX_COLUMNS)} for row in rows
    ]
    return result


def format_text(res):
    lines = []
    status = res.get("status")
    n = res.get("sequence_count", 0)
    if status == "rebuilt":
        lines.append(
            "%s dataset_index.csv: %d 条序列 -> %s%s"
            % ("[OK]" if res["ok"] else "[FAIL]", n, res.get("index_path"),
               "" if res.get("changed") else " (内容未变化)")
        )
    elif status == "up_to_date":
        lines.append("[OK] dataset_index.csv 与 metadata 一致: %d 条序列" % n)
    elif status == "stale":
        lines.append("[STALE] dataset_index.csv 已过期: %d 条序列；可运行 build_dataset_index.py 重建" % n)
        for d in res.get("diffs", [])[:20]:
            lines.append("  - %s" % json.dumps(d, ensure_ascii=False))
    else:
        lines.append("[FAIL] 无法生成 dataset_index.csv")
    for e in res.get("errors", []):
        lines.append("ERROR: %s" % e)
    for w in res.get("warnings", []):
        lines.append("WARNING: %s" % w)
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Rebuild or check CMOTB Capture dataset_index.csv (derived from metadata.json)."
    )
    parser.add_argument("target", help="dataset 根目录（包含 CM_* 序列目录）")
    parser.add_argument("--output", default=None, help="写到指定路径（默认 <target>/dataset_index.csv）")
    parser.add_argument("--check", action="store_true", help="只检查是否最新，不写文件；过期退出码 1")
    parser.add_argument("--json", action="store_true", help="输出 JSON 摘要")
    args = parser.parse_args(argv)
    for _stream in (sys.stdout, sys.stderr):
        try:
            if not _stream.isatty():
                _stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass

    root = Path(args.target)
    if (root / "metadata.json").is_file():
        msg = "错误: %s 是单个序列目录；请传入 dataset 根目录" % root
        if args.json:
            print(json.dumps({
                "tool": "build_dataset_index",
                "root": str(root.resolve()),
                "index_path": None,
                "status": "error",
                "ok": False,
                "sequence_count": 0,
                "written": False,
                "changed": False,
                "errors": [msg],
                "warnings": [],
                "diffs": [],
            }, ensure_ascii=False, indent=2))
        else:
            sys.stderr.write(msg + "\n")
        return 2
    res = build_index(root, output=args.output, check=args.check)
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
    else:
        print(format_text(res))
    return 0 if res["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
