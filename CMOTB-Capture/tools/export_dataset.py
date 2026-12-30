#!/usr/bin/env python3
"""Lossless export of CMOTB Capture sequences (zip archive or copied directory).

The source files are only ever read; their bytes, relative paths and file
mtime (for zip entries, via ZipInfo) are preserved.  A sequence is exported as
``CM_000001/<relative path>`` so an extracted archive is again a dataset root.

Usage:
  python tools/export_dataset.py <dataset-root> -o out/CMOTB_dataset.zip
  python tools/export_dataset.py CM_000001 CM_000002 -o out/CMOTB_bundle.zip
  python tools/export_dataset.py <dataset-root> -o out/dataset_copy/
  python tools/export_dataset.py <dataset-root> -o out/x.zip --verify

Options:
  --format auto|zip|copy   default: zip when output ends with .zip else copy
  --force                  overwrite an existing zip / write into a non-empty target dir
  --verify                 re-hash exported bytes and compare with source sha256
  --no-index               do not include dataset_index.csv when exporting a dataset root
  --json                   machine-readable result summary

Exit codes: 0 = exported, 1 = error (nothing partially written as final output), 2 = usage.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path

try:
    from . import cmotb_common as cc
except ImportError:  # plain script execution
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import cmotb_common as cc

INDEX_FILENAME = "dataset_index.csv"


def _sha256_file(path, chunk=1 << 20):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            b = fh.read(chunk)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def _is_sequence_dir(path):
    return (path / "metadata.json").is_file()


def discover_targets(targets):
    """Return (sequences, root, warnings, errors).

    ``sequences`` is a list of (name, Path) sorted by name; ``root`` is the
    dataset root when exactly one dataset-root target was given (used for
    dataset_index.csv), else None.
    """
    sequences = {}
    warnings = []
    errors = []
    dataset_root = None
    if len(targets) == 1 and targets[0].is_dir() and not (targets[0] / "metadata.json").is_file():
        # a dataset root (possibly empty) - accept only if it has CM_* children
        cand = targets[0]
        kids = [c for c in cand.iterdir() if c.is_dir() and c.name.startswith("CM_") and _is_sequence_dir(c)]
        if kids:
            dataset_root = cand
    for t in targets:
        t = Path(t)
        if t.is_file() and t.name == "metadata.json":
            t = t.parent
        if not t.is_dir():
            errors.append("目标不存在或不是目录: %s" % t)
            continue
        if _is_sequence_dir(t):
            name = t.name
            if name in sequences and sequences[name].resolve() != t.resolve():
                errors.append("序列名冲突（不同目录同名）: %s"% name)
                continue
            sequences[name] = t.resolve()
            continue
        if dataset_root is not None and t.resolve() == dataset_root.resolve():
            kids = [c for c in t.iterdir() if c.is_dir() and c.name.startswith("CM_") and _is_sequence_dir(c)]
            if not kids:
                errors.append("dataset 根目录下没有含 metadata.json 的 CM_* 序列: %s" % t)
            for c in kids:
                sequences.setdefault(c.name, c.resolve())
            continue
        # maybe a root with non-CM sequence dirs: report clearly instead of silently doing nothing
        kids = [c for c in t.iterdir() if c.is_dir() and _is_sequence_dir(c)]
        if kids:
            errors.append(
                "%s 不是单个序列目录；如为 dataset 根目录请使用 CM_ 前缀子目录（发现 %d 个其它序列目录）"
                % (t, len(kids))
            )
        else:
            errors.append("不是序列目录（缺少 metadata.json）: %s" % t)
    ordered = sorted(sequences.items())
    return ordered, dataset_root, warnings, errors


def _iter_sequence_files(seq_dir):
    """Yield (relative posix path, absolute path) for every regular file."""
    out = []
    for base, dirs, files in os.walk(seq_dir):
        dirs.sort()
        files.sort()
        for fn in files:
            ap = Path(base) / fn
            rel = ap.relative_to(seq_dir).as_posix()
            out.append((rel, ap))
    return out


def export_zip(sequences, output, dataset_root=None, include_index=True):
    """Write sequences to *output* zip atomically.  Returns manifest dict."""
    output = Path(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp_fd, tmp_name = tempfile.mkstemp(prefix=output.name + ".", suffix=".tmp", dir=str(output.parent))
    os.close(tmp_fd)
    entries = []
    try:
        with zipfile.ZipFile(tmp_name, "w", compression=zipfile.ZIP_DEFLATED, allowZip64=True, compresslevel=6) as zf:
            if include_index and dataset_root is not None:
                idx = Path(dataset_root) / INDEX_FILENAME
                if idx.is_file():
                    arc = INDEX_FILENAME
                    zf.write(idx, arc)
                    entries.append({"arcname": arc, "size": idx.stat().st_size, "sha256": _sha256_file(idx), "source": str(idx)})
            for name, seq_dir in sequences:
                for rel, ap in _iter_sequence_files(seq_dir):
                    arc = name + "/" + rel
                    zf.write(ap, arc)
                    entries.append({"arcname": arc, "size": ap.stat().st_size, "sha256": _sha256_file(ap), "source": str(ap)})
        os.replace(tmp_name, str(output))
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise
    return {"path": str(output.resolve()), "format": "zip", "entries": entries, "bytes": output.stat().st_size}


def verify_zip(output, entries):
    """Re-read the archive and compare entry names, sizes and sha256 with manifest."""
    mismatches = []
    seen = set()
    with zipfile.ZipFile(output, "r") as zf:
        bad = zf.testzip()
        if bad is not None:
            mismatches.append({"entry": bad, "problem": "crc"})
        for info in zf.infolist():
            if info.is_dir():
                continue
            seen.add(info.filename)
            h = hashlib.sha256()
            with zf.open(info, "r") as fh:
                while True:
                    b = fh.read(1 << 20)
                    if not b:
                        break
                    h.update(b)
            ent = next((e for e in entries if e["arcname"] == info.filename), None)
            if ent is None:
                mismatches.append({"entry": info.filename, "problem": "unexpected entry"})
            elif ent["sha256"] != h.hexdigest() or ent["size"] != info.file_size:
                mismatches.append(
                    {"entry": info.filename, "problem": "content mismatch", "expected": ent["sha256"], "actual": h.hexdigest()}
                )
    for e in entries:
        if e["arcname"] not in seen:
            mismatches.append({"entry": e["arcname"], "problem": "missing from archive"})
    return {"ok": not mismatches, "checked_entries": len(entries), "mismatches": mismatches}


def export_copy(sequences, output, dataset_root=None, include_index=True):
    output = Path(output)
    manifest = []
    output.mkdir(parents=True, exist_ok=True)
    items = []
    if include_index and dataset_root is not None:
        idx = Path(dataset_root) / INDEX_FILENAME
        if idx.is_file():
            items.append((INDEX_FILENAME, idx, Path(dataset_root)))
    for name, seq_dir in sequences:
        for rel, ap in _iter_sequence_files(seq_dir):
            items.append((name + "/" + rel, ap, seq_dir))
    for arc, src, _base in items:
        dst = output / Path(*arc.split("/"))
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        manifest.append({"arcname": arc, "size": src.stat().st_size, "sha256": _sha256_file(src), "source": str(src)})
    return {"path": str(output.resolve()), "format": "copy", "entries": manifest, "bytes": sum(e["size"] for e in manifest)}


def verify_copy(output, entries):
    mismatches = []
    output = Path(output)
    seen = set()
    for e in entries:
        p = output / Path(*e["arcname"].split("/"))
        if not p.is_file():
            mismatches.append({"entry": e["arcname"], "problem": "missing"})
            continue
        seen.add(e["arcname"])
        if p.stat().st_size != e["size"] or _sha256_file(p) != e["sha256"]:
            mismatches.append({"entry": e["arcname"], "problem": "content mismatch"})
    return {"ok": not mismatches, "checked_entries": len(entries), "mismatches": mismatches}


def _check_output_overlap(output, sequences, dataset_root, is_zip):
    """Refuse to write the export inside a sequence directory being exported."""
    out_abs = output.resolve()
    for name, seq in sequences:
        seq_abs = Path(seq).resolve()
        try:
            out_abs.relative_to(seq_abs)
        except ValueError:
            continue
        raise ValueError("输出路径位于待导出序列目录内，会污染源数据: %s" % output)
    if not is_zip and dataset_root is not None and out_abs == Path(dataset_root).resolve():
        raise ValueError("copy 输出目录不能等于源 dataset 根目录: %s" % output)


def run_export(targets, output, *, fmt="auto", force=False, verify=False, index=True):
    result = {
        "ok": False,
        "output": str(Path(output).resolve()) if output else None,
        "format": None,
        "sequence_ids": [],
        "files": 0,
        "bytes": 0,
        "verified": None,
        "errors": [],
        "warnings": [],
    }
    output = Path(output)
    if fmt == "auto":
        fmt = "zip" if output.suffix.lower() == ".zip" else "copy"
    result["format"] = fmt
    sequences, dataset_root, warnings, errors = discover_targets([Path(t) for t in targets])
    result["warnings"].extend(warnings)
    if errors:
        result["errors"].extend(errors)
        return result
    if not sequences:
        result["errors"].append("没有找到可导出的序列（需要含 metadata.json 的序列目录）")
        return result
    result["sequence_ids"] = [n for n, _ in sequences]

    try:
        _check_output_overlap(output, sequences, dataset_root, fmt == "zip")
    except ValueError as exc:
        result["errors"].append(str(exc))
        return result

    if fmt == "zip":
        if output.exists() and not output.is_file():
            result["errors"].append("输出路径已存在且不是文件: %s" % output)
            return result
        if output.exists() and not force:
            result["errors"].append("输出文件已存在（使用 --force 覆盖）: %s" % output)
            return result
    else:
        if output.exists():
            if not output.is_dir():
                result["errors"].append("输出路径已存在且不是目录: %s" % output)
                return result
            existing = [p for p in output.iterdir() if not p.name.startswith(".")]
            if existing and not force:
                result["errors"].append("输出目录非空（使用 --force 写入/覆盖同名文件）: %s" % output)
                return result

    try:
        if fmt == "zip":
            info = export_zip(sequences, output, dataset_root=dataset_root, include_index=index)
        else:
            info = export_copy(sequences, output, dataset_root=dataset_root, include_index=index)
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        result["errors"].append("导出失败: %s: %s" % (type(exc).__name__, exc))
        return result

    result["files"] = len(info["entries"])
    result["bytes"] = info["bytes"]
    result["output"] = info["path"]
    if verify:
        try:
            if fmt == "zip":
                vr = verify_zip(output, info["entries"])
            else:
                vr = verify_copy(output, info["entries"])
        except (OSError, zipfile.BadZipFile) as exc:
            result["errors"].append("导出后校验失败: %s: %s" % (type(exc).__name__, exc))
            return result
        result["verified"] = vr
        if not vr["ok"]:
            result["errors"].append("导出后哈希校验不一致: %d 项" % len(vr["mismatches"]))
            return result
    result["ok"] = True
    return result


def format_text(res):
    lines = []
    if res.get("ok"):
        lines.append(
            "[OK] exported %d sequence(s), %d file(s), %d byte(s) -> %s (%s)"
            % (len(res.get("sequence_ids", [])), res.get("files", 0), res.get("bytes", 0), res.get("output"), res.get("format"))
        )
        if res.get("verified") is not None:
            v = res["verified"]
            lines.append(
                "verify: %s (%d entries) %s"
                % ("OK" if v.get("ok") else "FAILED", v.get("checked_entries", 0),
                   "" if v.get("ok") else json.dumps(v.get("mismatches", [])[:5], ensure_ascii=False))
            )
    else:
        lines.append("[FAIL] export failed")
    for e in res.get("errors", []):
        lines.append("ERROR: %s" % e)
    for w in res.get("warnings", []):
        lines.append("WARNING: %s" % w)
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description="Lossless export of CMOTB Capture sequences to zip or a target directory.")
    parser.add_argument("targets", nargs="+", help="dataset 根目录或一个/多个序列目录（含 metadata.json）")
    parser.add_argument("-o", "--output", required=True, help="输出 .zip 或目标目录")
    parser.add_argument("--format", choices=["auto", "zip", "copy"], default="auto", help="auto: .zip 后缀→zip，否则 copy")
    parser.add_argument("--force", action="store_true", help="覆盖已有 zip / 写入非空输出目录")
    parser.add_argument("--verify", action="store_true", help="导出后重新读取并比较 sha256（无损校验）")
    parser.add_argument("--no-index", action="store_true", help="导出 dataset 根目录时不附带 dataset_index.csv")
    parser.add_argument("--json", action="store_true", help="输出 JSON 摘要")
    args = parser.parse_args(argv)
    for _stream in (sys.stdout, sys.stderr):
        try:
            if not _stream.isatty():
                _stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    res = run_export(
        args.targets,
        args.output,
        fmt=args.format,
        force=args.force,
        verify=args.verify,
        index=not args.no_index,
    )
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2, default=str))
    else:
        print(format_text(res))
    return 0 if res["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
