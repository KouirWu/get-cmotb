"""Positive and (mainly) negative tests for tools/validate_dataset.py (schema 1.0).

All fixtures are synthetic ffmpeg-generated sequences created under the OS temp
directory by helpers.make_dataset(); nothing here is real-device evidence.
Run from CMOTB-Capture:  python -m unittest discover -s tests/tools -p "test_*.py" -v
"""
import csv
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import helpers

NORMAL = "CM_000001"
SWITCH = "CM_000002"


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, doc):
    Path(path).write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


class ValidateDatasetTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmp = Path(tempfile.mkdtemp(prefix="cmotb-test-validate-"))
        cls.base = cls._tmp / "base"
        cls.facts = helpers.make_dataset(cls.base, [(NORMAL, "normal"), (SWITCH, "switch")])

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls._tmp, ignore_errors=True)

    def setUp(self):
        self._ws = Path(tempfile.mkdtemp(dir=str(self._tmp)))
        self.ds = self._ws / "ds"
        shutil.copytree(self.base, self.ds)

    def tearDown(self):
        shutil.rmtree(self._ws, ignore_errors=True)

    # -- helpers ---------------------------------------------------------
    def validate(self, target=None, *extra):
        proc, doc = helpers.run_tool_json("validate_dataset.py", target or self.ds, "--json", *extra)
        return proc, doc

    @staticmethod
    def codes(doc):
        return {e["code"] for e in doc["errors"]}

    def seq(self, name=NORMAL):
        return self.ds / name

    def meta_path(self, name=NORMAL):
        return self.seq(name) / "metadata.json"

    def test_01_valid_dataset_passes(self):
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout[-1000:])
        self.assertTrue(doc["valid"])
        self.assertTrue(doc["passed"])
        self.assertEqual(doc["errors"], [])
        self.assertEqual(doc["kind"], "dataset")
        self.assertEqual(doc["summary"]["sequences"], 2)
        self.assertEqual(doc["summary"]["valid_sequences"], 2)
        self.assertTrue(doc["summary"]["index_valid"])
        self.assertEqual(len(doc["sequences"]), 2)
        for seq in doc["sequences"]:
            self.assertTrue(seq["valid"], seq.get("errors"))

    def test_02_single_sequence_passes(self):
        proc, doc = self.validate(self.seq(SWITCH))
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout[-1000:])
        self.assertTrue(doc["valid"])
        self.assertEqual(doc["kind"], "sequence")
        self.assertEqual(doc["sequence_id"], SWITCH)

    def test_03_missing_video_file(self):
        (self.seq() / "video.mp4").unlink()
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["valid"])
        self.assertIn("E_FILE_MISSING", self.codes(doc))

    def test_04_missing_metadata_file(self):
        (self.seq() / "metadata.json").unlink()
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_FILE_MISSING", self.codes(doc))

    def test_05_sequence_id_mismatch(self):
        meta = read_json(self.meta_path())
        meta["sequence_id"] = "CM_999999"
        write_json(self.meta_path(), meta)
        proc, doc = self.validate(self.seq())
        self.assertEqual(proc.returncode, 1)
        self.assertTrue(
            {"E_SEQUENCE_ID_MISMATCH", "E_SEQUENCE_DIR_NAME"} & self.codes(doc),
            self.codes(doc),
        )

    def test_06_missing_metadata_field(self):
        meta = read_json(self.meta_path())
        meta.pop("operator_id")
        write_json(self.meta_path(), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_FIELD_MISSING", self.codes(doc))
        self.assertTrue(any(e.get("field") == "operator_id" for e in doc["errors"]))

    def test_07_wrong_metadata_field_type(self):
        meta = read_json(self.meta_path())
        meta["target_fps"] = "15"  # must be a number
        write_json(self.meta_path(), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_FIELD_TYPE", self.codes(doc))
        self.assertTrue(any(e.get("field") == "target_fps" for e in doc["errors"]))

    def test_08_unsupported_schema_version(self):
        meta = read_json(self.meta_path())
        meta["schema_version"] = "2.0"
        write_json(self.meta_path(), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_SCHEMA_VERSION_INVALID", self.codes(doc))

    def test_09_csv_header_reordered(self):
        path = self.seq() / "timestamps.csv"
        lines = path.read_text(encoding="utf-8").splitlines()
        head = lines[0].split(",")
        i, j = head.index("relative_timestamp"), head.index("receive_monotonic_timestamp")
        head[i], head[j] = head[j], head[i]
        lines[0] = ",".join(head)
        path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_TIMESTAMP_HEADER", self.codes(doc))

    def test_10_csv_relative_timestamp_inconsistent(self):
        path = self.seq() / "timestamps.csv"
        with path.open(encoding="utf-8", newline="") as fh:
            rows = list(csv.reader(fh))
        col = rows[0].index("relative_timestamp")
        rows[5][col] = "9.000000"
        with path.open("w", encoding="utf-8", newline="") as fh:
            csv.writer(fh, lineterminator="\n").writerows(rows)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_RELATIVE_TIMESTAMP_MISMATCH", self.codes(doc))

    def test_11_csv_row_removed(self):
        path = self.seq() / "timestamps.csv"
        lines = path.read_text(encoding="utf-8").splitlines()
        del lines[10]
        path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_CSV_FRAME_COUNT_MISMATCH", self.codes(doc))
        self.assertIn("E_REPORT_FRAME_COUNT_MISMATCH", self.codes(doc))

    def test_12_verified_switch_without_actual_frames(self):
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        ev = doc_in["events"][0]
        ev["actual_transition_start_frame"] = None
        ev["actual_transition_end_frame"] = None
        write_json(path, doc_in)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_EVENT_VERIFIED_WITHOUT_FRAMES", self.codes(doc))

    def test_13_verified_switch_with_only_start_frame(self):
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        doc_in["events"][0]["actual_transition_end_frame"] = None
        write_json(path, doc_in)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_EVENT_TRANSITION_PARTIAL", self.codes(doc))

    def test_14_unsent_switch_cannot_have_command_or_response(self):
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        doc_in["events"][0]["response_status"] = "NOT_SENT_UNSUPPORTED"
        write_json(path, doc_in)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        codes = self.codes(doc)
        self.assertIn("E_EVENT_UNSENT_HAS_COMMAND", codes)
        self.assertIn("E_EVENT_UNSENT_HAS_RESPONSE", codes)
        self.assertIn("E_EVENT_UNSENT_VERIFIED", codes)

    def test_15_unsent_switch_clean_is_valid(self):
        """A consistently NOT_SENT event with null command/response must be accepted."""
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        ev = doc_in["events"][0]
        ev.update(
            response_status="NOT_SENT_UNSUPPORTED",
            command_timestamp=None,
            command_monotonic_ms=None,
            response_timestamp=None,
            response_monotonic_ms=None,
            response_latency_ms=None,
            verification_status="unverified",
            actual_transition_start_frame=None,
            actual_transition_end_frame=None,
            estimated_transition_start=None,
            estimated_transition_end=None,
            video_frame_at_command=None,
            video_relative_command_s=None,
        )
        write_json(path, doc_in)
        meta = read_json(self.meta_path(SWITCH))
        meta.update(
            verified_switch_count=0,
            modality_verification_status="unverified",
            last_requested_modality=None,
        )
        write_json(self.meta_path(SWITCH), meta)
        report = read_json(self.seq(SWITCH) / "quality_report.json")
        report["modality_switch_verification"] = "unverified"
        report["modality_switch_command_success_rate"] = None
        report["modality_switch_details"].update(
            commands_sent=0, commands_ok=0, verified_switches=0, failed_or_unsent=1
        )
        write_json(self.seq(SWITCH) / "quality_report.json", report)
        # capture.log must explain NOT_SENT_* statuses
        log = self.seq(SWITCH) / "capture.log"
        log.write_text(log.read_text(encoding="utf-8") + "2026-12-30T01:02:04.500Z WARN control MANUAL switch NOT_SENT_UNSUPPORTED\n", encoding="utf-8")
        proc, doc = self.validate(self.seq(SWITCH))
        self.assertEqual(proc.returncode, 0, json.dumps(doc["errors"], ensure_ascii=False, indent=1)[:2000])

    def test_16_command_before_click(self):
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        ev = doc_in["events"][0]
        ev["command_timestamp"] = "2026-12-30T01:02:03.900Z"
        ev["command_monotonic_ms"] = 900
        ev["response_timestamp"] = "2026-12-30T01:02:03.950Z"
        ev["response_monotonic_ms"] = 950
        ev["response_latency_ms"] = 50.0
        write_json(path, doc_in)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_EVENT_COMMAND_BEFORE_CLICK", self.codes(doc))

    def test_17_response_before_command(self):
        path = self.seq(SWITCH) / "switch_events.json"
        doc_in = read_json(path)
        ev = doc_in["events"][0]
        ev["response_timestamp"] = "2026-12-30T01:02:04.100Z"
        ev["response_monotonic_ms"] = 1100
        ev["response_latency_ms"] = -300.0
        write_json(path, doc_in)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        codes = self.codes(doc)
        self.assertIn("E_EVENT_RESPONSE_BEFORE_COMMAND", codes)
        self.assertIn("E_EVENT_LATENCY_NEGATIVE", codes)

    def test_18_quality_report_total_frames_mismatch(self):
        path = self.seq() / "quality_report.json"
        report = read_json(path)
        report["total_frames"] = self.facts[NORMAL]["n"] + 1
        write_json(path, report)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_REPORT_FRAME_COUNT_MISMATCH", self.codes(doc))

    def test_19_stale_index_detected_then_rebuild_fixes(self):
        meta = read_json(self.meta_path(SWITCH))
        meta["target_category"] = "bus"  # valid enum value, but dataset_index.csv still says "car"
        write_json(self.meta_path(SWITCH), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        codes = self.codes(doc)
        self.assertIn("E_INDEX_ROW_VALUE", codes)
        self.assertTrue(doc["summary"]["index_valid"] is False)
        # rebuild with the index tool, then the dataset is valid again
        rb = helpers.run_tool("build_dataset_index.py", self.ds)
        self.assertEqual(rb.returncode, 0, rb.stderr + rb.stdout)
        proc2, doc2 = self.validate()
        self.assertEqual(proc2.returncode, 0, json.dumps(doc2["errors"], ensure_ascii=False)[:1500])
        self.assertTrue(doc2["valid"])

    def test_20_index_missing_and_row_missing(self):
        (self.ds / "dataset_index.csv").unlink()
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_INDEX_MISSING", self.codes(doc))
        # rebuild, then drop one data row -> row count + missing row errors
        rb = helpers.run_tool("build_dataset_index.py", self.ds)
        self.assertEqual(rb.returncode, 0, rb.stderr + rb.stdout)
        idx = self.ds / "dataset_index.csv"
        lines = idx.read_text(encoding="utf-8").splitlines()
        idx.write_text("\n".join(lines[:-1]) + "\n", encoding="utf-8")
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_INDEX_ROW_COUNT", self.codes(doc))
        self.assertIn("E_INDEX_ROW_MISSING", self.codes(doc))

    def test_21_metadata_unknown_field_warning_and_strict(self):
        meta = read_json(self.meta_path())
        meta["zzz_unknown_extra"] = 1
        write_json(self.meta_path(), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 0, json.dumps(doc["errors"], ensure_ascii=False)[:800])
        self.assertIn("W_UNKNOWN_FIELD", {w["code"] for w in doc["warnings"]})
        self.assertTrue(doc["valid"])
        strict, doc_s = self.validate(None, "--strict")
        self.assertEqual(strict.returncode, 1)
        self.assertTrue(doc_s["valid"])
        self.assertFalse(doc_s["passed"])
        self.assertIn("W_UNKNOWN_FIELD", {w["code"] for w in doc_s["warnings"]})

    def test_22_forged_decode_verified_without_on_device_report(self):
        path = self.seq() / "quality_report.json"
        report = read_json(path)
        report["generator"] = "cmotb-capture-tools"
        report["verification_level"] = "decode_verified"
        report["frozen_frames"] = 0
        report["decode_errors"] = 0
        report.pop("on_device_report", None)
        write_json(path, report)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_DECODE_VERIFIED_WITHOUT_ON_DEVICE", self.codes(doc))

    def test_23_decode_verified_wrong_generator(self):
        path = self.seq() / "quality_report.json"
        report = read_json(path)
        original = json.loads(json.dumps(report))  # on-device snapshot before mutation
        report["verification_level"] = "decode_verified"
        report["frozen_frames"] = 0
        report["decode_errors"] = 0
        report["on_device_report"] = original
        # generator deliberately left as the Android app
        write_json(path, report)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_DECODE_VERIFIED_GENERATOR_MISMATCH", self.codes(doc))

    def test_24_frozen_frames_claimed_without_decode_verification(self):
        path = self.seq() / "quality_report.json"
        report = read_json(path)  # on-device: verification_level=on_device_stream_metrics
        report["frozen_frames"] = 0
        write_json(path, report)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_FROZEN_FRAMES_UNVERIFIED", self.codes(doc))

    def test_25_rtsp_credentials_in_capture_log(self):
        log = self.seq() / "capture.log"
        secret = "S3cretPassw0rd"
        log.write_text(
            log.read_text(encoding="utf-8")
            + "2026-12-30T01:02:05.000Z INFO rtsp rtsp://admin:%s@169.254.31.179:554/h264_stream\n" % secret,
            encoding="utf-8",
        )
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_SECRET_LEAK", self.codes(doc))
        # the validator must not repeat the secret in its own output
        self.assertNotIn(secret, proc.stdout)
        self.assertNotIn(secret, proc.stderr)

    def test_26_authorization_header_in_metadata_notes(self):
        meta = read_json(self.meta_path())
        meta["notes"] = ["Authorization: Basic QWRtaW46U3VwZXJTZWNyZXQ="]
        write_json(self.meta_path(), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_SECRET_LEAK", self.codes(doc))
        self.assertNotIn("QWRtaW46U3VwZXJTZWNyZXQ=", proc.stdout)

    def test_27_garbage_metadata_json_does_not_crash(self):
        self.meta_path().write_text("{not valid json!!", encoding="utf-8")
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertIn("E_JSON_INVALID", self.codes(doc))
        self.assertNotIn("Traceback", proc.stderr)

    def test_28_missing_target_reports_error(self):
        proc, doc = helpers.run_tool_json("validate_dataset.py", self._ws / "nope", "--json")
        self.assertEqual(proc.returncode, 1)
        self.assertFalse(doc["valid"])
        self.assertIn("E_TARGET_NOT_FOUND", self.codes(doc))

    def test_29_switch_count_and_verification_conflict(self):
        meta = read_json(self.meta_path(SWITCH))
        meta["verified_switch_count"] = 0
        write_json(self.meta_path(SWITCH), meta)
        proc, doc = self.validate()
        self.assertEqual(proc.returncode, 1)
        self.assertTrue(
            {"E_VERIFIED_SWITCH_COUNT_MISMATCH", "E_MODALITY_VERIFICATION_CONFLICT"} & self.codes(doc),
            self.codes(doc),
        )

    def test_30_text_output_mentions_ok(self):
        proc = helpers.run_tool("validate_dataset.py", self.ds)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(proc.stdout.strip())
        self.assertNotIn("Traceback", proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
