"""Tests for build_dataset_index.py and export_dataset.py.

All datasets are synthetic H.264 fixtures created by helpers.make_dataset in a
private temp directory.  Nothing here reads or writes evidence/ or android/.
"""
import csv
import hashlib
import io
import json
import shutil
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import helpers

INDEX_COLUMNS = [
    "sequence_id", "captured_at_utc", "camera_model", "resolution",
    "video_codec", "duration_s", "actual_average_fps", "total_frames",
    "switch_count", "verified_switch_count", "target_category", "scene_type",
    "capture_method", "data_quality_status",
]


def _sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _snap(root):
    root = Path(root)
    return {
        p.relative_to(root).as_posix(): (p.stat().st_size, _sha256(p))
        for p in sorted(root.rglob("*")) if p.is_file()
    }


class ExportIndexTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp(prefix="cmotb_tools_export_"))
        cls.base = cls.tmp / "base"
        cls.facts = helpers.make_dataset(
            cls.base, [("CM_000001", "normal"), ("CM_000002", "frozen")]
        )

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def _ds(self, tag):
        d = self.tmp / tag / "CMOTB_DS"
        if d.parent.exists():
            shutil.rmtree(d.parent)
        shutil.copytree(self.base, d)
        return d

    # -- index ------------------------------------------------------------
    def test_01_index_is_up_to_date_after_make_dataset(self):
        ds = self._ds("idx_ok")
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(doc["ok"], doc.get("errors"))
        self.assertEqual(doc["status"], "up_to_date")
        self.assertFalse(doc["changed"])
        self.assertEqual(doc["sequence_count"], 2)
        self.assertFalse(doc["written"])
        self.assertEqual(doc["diffs"], [])
        # check must not touch the index
        before = _snap(ds)
        helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(before, _snap(ds))
        # index header and row order exactly follow schema 1.0
        with open(ds / "dataset_index.csv", "r", encoding="utf-8-sig", newline="") as fh:
            rows = list(csv.reader(fh))
        self.assertEqual(rows[0], INDEX_COLUMNS)
        self.assertEqual([r[0] for r in rows[1:]], ["CM_000001", "CM_000002"])

    def test_02_index_stale_after_metadata_change_then_rebuild(self):
        ds = self._ds("idx_stale")
        old_index = (ds / "dataset_index.csv").read_bytes()
        # switch a valid enum value that is mirrored in the index
        helpers.mutate_json(ds / "CM_000001" / "metadata.json",
                            lambda m: m.__setitem__("capture_method", "AUTO"))

        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 1, proc.stderr)
        self.assertFalse(doc["ok"])
        self.assertEqual(doc["status"], "stale")
        self.assertTrue(doc["changed"])
        self.assertTrue(doc["diffs"], "expected a value diff after metadata edit")
        kinds = {d.get("kind") for d in doc["diffs"]}
        self.assertIn("value", kinds)
        self.assertEqual(old_index, (ds / "dataset_index.csv").read_bytes(),
                         "--check must not rewrite the index")

        # validate reports the stale index too
        vproc, vdoc = helpers.run_tool_json("validate_dataset.py", ds, "--json")
        self.assertEqual(vproc.returncode, 1)
        self.assertFalse(vdoc["valid"])
        codes = [e["code"] for e in vdoc["errors"]]
        self.assertIn("E_INDEX_ROW_VALUE", codes)

        # rebuild
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(doc["ok"])
        self.assertEqual(doc["status"], "rebuilt")
        self.assertTrue(doc["written"])
        self.assertTrue(doc["changed"])
        self.assertEqual(doc["sequence_count"], 2)
        self.assertNotEqual(old_index, (ds / "dataset_index.csv").read_bytes())
        with open(ds / "dataset_index.csv", "r", encoding="utf-8-sig", newline="") as fh:
            rows = list(csv.DictReader(fh))
        self.assertEqual([r["capture_method"] for r in rows], ["AUTO", "MANUAL"])

        # now clean: check passes, validate passes, a second rebuild is a no-op
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(doc["status"], "up_to_date")
        self.assertFalse(doc["changed"])
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertFalse(doc["changed"])
        self.assertTrue(doc["written"])
        vproc, vdoc = helpers.run_tool_json("validate_dataset.py", ds, "--json")
        self.assertEqual(vproc.returncode, 0, json.dumps(vdoc.get("errors"), ensure_ascii=False))
        self.assertTrue(vdoc["valid"])

    def test_03_missing_index_check_fails_and_rebuild_restores(self):
        ds = self._ds("idx_missing")
        (ds / "dataset_index.csv").unlink()
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["ok"])
        self.assertEqual(doc["status"], "stale")
        self.assertTrue(doc["errors"])
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(doc["ok"])
        self.assertEqual(doc["status"], "rebuilt")
        self.assertTrue(doc["changed"])
        self.assertTrue((ds / "dataset_index.csv").is_file())
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 0)
        self.assertEqual(doc["status"], "up_to_date")

    def test_04_index_tamper_is_caught_by_check_and_validate(self):
        ds = self._ds("idx_tamper")
        p = ds / "dataset_index.csv"
        text = p.read_text(encoding="utf-8")
        # change the numeric total_frames of CM_000002 in the index only
        lines = text.splitlines(keepends=True)
        for i, line in enumerate(lines):
            if line.startswith("CM_000002,"):
                cols = line.rstrip("\n").split(",")
                cols[7] = "999"
                lines[i] = ",".join(cols) + "\n"
                break
        else:
            self.fail("CM_000002 row not found")
        with open(p, "w", encoding="utf-8", newline="") as fh:
            fh.write("".join(lines))
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--check", "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertEqual(doc["status"], "stale")
        vproc, vdoc = helpers.run_tool_json("validate_dataset.py", ds, "--json")
        self.assertEqual(vproc.returncode, 1)
        self.assertTrue(any(e["code"].startswith("E_INDEX") for e in vdoc["errors"]),
                        [e["code"] for e in vdoc["errors"]])
        # --output writes a repaired copy without touching the dataset's own file
        out = ds.parent / "fixed_index.csv"
        proc, doc = helpers.run_tool_json("build_dataset_index.py", ds, "--output", out, "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(doc["ok"])
        self.assertTrue(out.is_file())
        self.assertNotEqual(out.read_bytes(), p.read_bytes())
        self.assertNotEqual(doc["index_path"], str((ds / "dataset_index.csv").resolve()))

    def test_05_build_index_rejects_sequence_dir(self):
        proc, doc = helpers.run_tool_json(
            "build_dataset_index.py", self.base / "CM_000001", "--json")
        self.assertEqual(proc.returncode, 2)
        self.assertFalse(doc["ok"])
        self.assertTrue(doc["errors"])

    # -- export zip -------------------------------------------------------
    def test_06_export_zip_verified_lossless_and_valid(self):
        ds = self._ds("zip")
        before = _snap(ds)
        out = self.tmp / "zip" / "nested" / "export.zip"
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", ds, "-o", out, "--verify", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"], doc.get("errors"))
        self.assertEqual(doc["format"], "zip")
        self.assertEqual(Path(doc["output"]), out.resolve())
        self.assertEqual(doc["sequence_ids"], ["CM_000001", "CM_000002"])
        ver = doc["verified"]
        self.assertIsNotNone(ver)
        self.assertTrue(ver["ok"])
        self.assertEqual(ver["checked_entries"], doc["files"])
        self.assertTrue(out.is_file())
        self.assertGreater(doc["bytes"], 0)
        self.assertEqual(doc["files"], len(before))
        self.assertEqual(before, _snap(ds), "export must not modify the source")
        self.assertEqual(doc["warnings"], [])

        with zipfile.ZipFile(out) as zf:
            names = zf.namelist()
            self.assertIn("dataset_index.csv", names)
            self.assertFalse(any(n.startswith("/") or ".." in n.split("/") for n in names))
            tops = {n.split("/")[0] for n in names}
            self.assertEqual(tops, {"dataset_index.csv", "CM_000001", "CM_000002"})
            self.assertEqual(len(names), len(set(names)))
            self.assertEqual(len(names), len(before))
            for n in names:
                self.assertTrue(n.startswith("CM_000001/") or n.startswith("CM_000002/")
                                or n == "dataset_index.csv", n)
            # index and report bytes are preserved exactly
            self.assertEqual(zf.read("dataset_index.csv"), (ds / "dataset_index.csv").read_bytes())
            self.assertEqual(zf.read("CM_000001/quality_report.json"),
                             (ds / "CM_000001" / "quality_report.json").read_bytes())

        ext = self.tmp / "zip" / "extracted"
        with zipfile.ZipFile(out) as zf:
            zf.extractall(ext)
        self.assertEqual(_snap(ext), before)
        vproc, vdoc = helpers.run_tool_json("validate_dataset.py", ext, "--json")
        self.assertEqual(vproc.returncode, 0, json.dumps(vdoc.get("errors"), ensure_ascii=False))
        self.assertTrue(vdoc["valid"], vdoc.get("summary"))
        # all files match the source byte for byte
        for rel, (size, digest) in before.items():
            self.assertEqual((ext / rel).stat().st_size, size, rel)
            self.assertEqual(_sha256(ext / rel), digest, rel)

    def test_07_export_copy_verified_lossless_and_force(self):
        ds = self._ds("copy")
        before = _snap(ds)
        out = self.tmp / "copy" / "out"
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", ds, "-o", out, "--verify", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"], doc.get("errors"))
        self.assertEqual(doc["format"], "copy")
        self.assertEqual(doc["sequence_ids"], ["CM_000001", "CM_000002"])
        self.assertTrue(doc["verified"]["ok"])
        self.assertEqual(doc["verified"]["checked_entries"], doc["files"])
        self.assertEqual(_snap(out), before)
        self.assertEqual(before, _snap(ds))
        vproc, vdoc = helpers.run_tool_json("validate_dataset.py", out, "--json")
        self.assertEqual(vproc.returncode, 0, json.dumps(vdoc.get("errors"), ensure_ascii=False))
        self.assertTrue(vdoc["valid"])

        # second export without --force is refused and leaves the target intact
        proc, doc = helpers.run_tool_json("export_dataset.py", ds, "-o", out, "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["ok"])
        self.assertTrue(doc["errors"])
        self.assertEqual(_snap(out), before)

        # --force overwrites in place (a corrupted previous copy is repaired)
        (out / "CM_000001" / "timestamps.csv").write_text("junk", encoding="utf-8")
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", ds, "-o", out, "--verify", "--force", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"], doc.get("errors"))
        self.assertEqual(_snap(out), before)

        # existing zip without --force is refused too
        z = self.tmp / "copy" / "again.zip"
        z.write_bytes(b"not a zip")
        proc, doc = helpers.run_tool_json("export_dataset.py", ds, "-o", z, "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["ok"])
        self.assertEqual(z.read_bytes(), b"not a zip")
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", ds, "-o", z, "--verify", "--force", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"])
        self.assertTrue(zipfile.is_zipfile(z))

    def test_08_export_rejects_missing_target(self):
        out = self.tmp / "missing" / "x.zip"
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", self.tmp / "does_not_exist", "-o", out, "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["ok"])
        self.assertTrue(doc["errors"])
        self.assertFalse(out.exists())

    def test_09_export_single_sequence_and_no_index_flag(self):
        ds = self._ds("single")
        seq = ds / "CM_000001"
        out = self.tmp / "single" / "one.zip"
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", seq, "-o", out, "--verify", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"], doc.get("errors"))
        self.assertEqual(doc["sequence_ids"], ["CM_000001"])
        with zipfile.ZipFile(out) as zf:
            names = zf.namelist()
            self.assertTrue(all(n.startswith("CM_000001/") for n in names), names)
            self.assertNotIn("dataset_index.csv", names)
            self.assertEqual(len(names), sum(1 for p in seq.rglob("*") if p.is_file()))
        self.assertTrue(doc["verified"]["ok"])

        # full dataset export with --no-index
        out2 = self.tmp / "single" / "noindex.zip"
        proc, doc = helpers.run_tool_json(
            "export_dataset.py", ds, "-o", out2, "--no-index", "--verify", "--json")
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertTrue(doc["ok"], doc.get("errors"))
        with zipfile.ZipFile(out2) as zf:
            names = zf.namelist()
        self.assertNotIn("dataset_index.csv", names)
        self.assertEqual(len(names), sum(1 for p in ds.rglob("*") if p.is_file()) - 1)
        self.assertTrue(doc["verified"]["ok"])

    def test_10_export_does_not_write_inside_source_sequence(self):
        ds = self._ds("overlap")
        before = _snap(ds)
        out = ds / "CM_000001" / "export.zip"
        proc, doc = helpers.run_tool_json("export_dataset.py", ds, "-o", out, "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["ok"])
        self.assertTrue(doc["errors"])
        self.assertEqual(_snap(ds), before)


if __name__ == "__main__":
    unittest.main(verbosity=2)
