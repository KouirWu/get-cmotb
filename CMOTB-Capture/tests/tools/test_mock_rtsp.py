"""Tests for the TEST-ONLY mock RTSP-over-TCP server.

Everything is synthetic: a small H.264 Annex-B stream is generated in a temp
directory with ffmpeg and replayed by the in-process mock server.  Nothing here
touches evidence/, the phone or the network beyond 127.0.0.1.

The tests cover:
  * pure packetisation/reassembly (single NAL, STAP-A, FU-A, seq wrap);
  * OPTIONS/DESCRIBE/SETUP/PLAY/GET_PARAMETER/TEARDOWN with no auth,
    Basic and Digest;
  * RTP-over-TCP interleaved framing and full byte-identical source match;
  * fault injection (marker loss, dropped packet) and --no-stap-a;
  * an ffmpeg RTSP client pulling the stream;
  * the CLI banner says TEST ONLY and the CLI server serves a client.
"""
import base64
import contextlib
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import helpers

sys.path.insert(0, str(helpers.TOOLS_DIR))
import mock_rtsp_server as mrs  # noqa: E402
import rtsp_test_client as client  # noqa: E402

USER = "cmotb_test"
PASSWORD = "unit-test-password-42"
FRAMES = 12
FPS = 15.0


def _gen_h264(path, frames, fps=FPS):
    cmd = [
        helpers.ffmpeg_bin(), "-y", "-hide_banner", "-loglevel", "error",
        "-f", "lavfi", "-i",
        "testsrc2=size=160x120:rate=%d:duration=%.2f" % (int(fps), frames / fps),
        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
        "-g", "15", "-keyint_min", "15", "-sc_threshold", "0", "-bf", "0",
        "-an", "-f", "h264", str(path),
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120)
    if proc.returncode != 0:
        raise RuntimeError("ffmpeg failed to build H.264 fixture: %s"
                           % proc.stderr.decode("utf-8", "replace")[-1500:])


def _rtp_kind(pkt):
    """Return the H.264 payload kind of an RTP packet: 24=STAP-A, 28=FU-A, else NAL type."""
    b = pkt[12]
    return b if b in (24, 28) else (b & 0x1F)


class MockRtspTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp(prefix="cmotb_tools_rtsp_"))
        cls.src = cls.tmp / "synthetic_12f.h264"
        _gen_h264(cls.src, FRAMES)
        cls.aus, cls.info = mrs.load_h264_annexb(cls.src)
        if len(cls.aus) != FRAMES:
            raise RuntimeError("fixture has %d AUs, expected %d" % (len(cls.aus), FRAMES))
        cls.sdp = mrs.build_sdp(cls.info, duration_s=len(cls.aus) / FPS, fps=FPS)

    @classmethod
    def tearDownClass(cls):
        import shutil
        shutil.rmtree(cls.tmp, ignore_errors=True)

    # -- server helper ----------------------------------------------------
    @contextlib.contextmanager
    def _server(self, *extra, src=None):
        """Start the mock server in-process on an ephemeral loopback port."""
        src = self.src if src is None else src
        argv = [str(src), "--host", "127.0.0.1", "--port", "0", "--quiet", "--fps", str(FPS)]
        argv += list(extra)
        cfg = mrs._build_cfg(mrs.build_parser().parse_args(argv))
        aus, info = (self.aus, self.info) if src == self.src else mrs.load_h264_annexb(src)
        sdp = mrs.build_sdp(info, duration_s=len(aus) / FPS, fps=FPS)
        srv = mrs.RTSPServer(("127.0.0.1", cfg.port), cfg, aus, sdp)
        port = srv.server_address[1]
        th = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        th.start()
        try:
            yield srv, port, cfg
        finally:
            srv.shutdown()
            srv.server_close()
            th.join(timeout=10)

    # -- pure packetisation ----------------------------------------------
    def test_01_packetize_stap_a_fu_a_and_depacketize(self):
        nals = [
            b"\x67" + bytes(range(40)),               # SPS, 41 bytes
            b"\x68" + bytes(range(4)),                # PPS, 5 bytes
            b"\x65" + bytes((i * 7) % 256 for i in range(5000)),  # IDR -> FU-A
            b"\x41" + bytes((i * 13) % 256 for i in range(300)),  # P slice NAL, 301 bytes
        ]
        packets, nxt = mrs.packetize_au(
            nals, mtu=1200, timestamp=9000, seq=65534, ssrc=0x11223344, payload_type=96)
        self.assertGreater(len(packets), 4)
        types = [_rtp_kind(p) for p, _ in packets]
        self.assertIn(24, types, "two small parameter-set NALs should be STAP-A")
        self.assertIn(28, types, "the 5000-byte IDR should be FU-A")
        self.assertIn(1, types, "the 300-byte NAL should be a single NAL packet")
        # sequence numbers wrap 65535 -> 0 and next_seq follows the last packet
        seqs = [s for _, s in packets]
        self.assertEqual(seqs[0], 65534)
        self.assertIn(0, seqs)
        self.assertEqual(nxt, (seqs[-1] + 1) & 0xFFFF)
        # only the very last packet of the AU sets the marker bit
        markers = [bool(p[1] & 0x80) for p, _ in packets]
        self.assertEqual(markers, [False] * (len(packets) - 1) + [True])
        # every packet fits the mtu and has the configured SSRC/payload type
        for pkt, _ in packets:
            self.assertLessEqual(len(pkt), 1200)
            self.assertEqual(pkt[8:12], (0x11223344).to_bytes(4, "big"))
            self.assertEqual(pkt[1] & 0x7F, 96)
        # depacketise -> byte-identical NALs
        events = [{"channel": 0, "data": pkt} for pkt, _ in packets]
        aus = client.depacketize(events)
        self.assertEqual(len(aus), 1)
        self.assertEqual(aus[0]["nals"], nals)
        self.assertTrue(aus[0]["marker"])
        self.assertEqual(aus[0]["timestamp"], 9000)
        self.assertEqual(aus[0]["packet_count"], len(packets))

    def test_02_packetize_without_stap_a_still_reassembles(self):
        nals = [
            b"\x67" + bytes(range(40)),
            b"\x68" + bytes(range(4)),
            b"\x65" + bytes((i * 11) % 256 for i in range(3000)),
            b"\x41" + bytes((i * 13) % 256 for i in range(260)),
        ]
        packets, _ = mrs.packetize_au(nals, mtu=1200, timestamp=1, seq=10, use_stap=False)
        types = [_rtp_kind(p) for p, _ in packets]
        self.assertNotIn(24, types)
        self.assertIn(28, types)
        self.assertIn(1, types)
        events = [{"channel": 0, "data": pkt} for pkt, _ in packets]
        aus = client.depacketize(events)
        self.assertEqual([a["nals"] for a in aus], [nals])

    def test_03_load_rejects_missing_or_non_h264_input(self):
        with self.assertRaises(OSError):
            mrs.load_h264_annexb(self.tmp / "missing.h264")
        bad = self.tmp / "not_h264.bin"
        bad.write_bytes(b"this is not an Annex-B H.264 stream at all" * 40)
        with self.assertRaises(ValueError):
            mrs.load_h264_annexb(bad)

    def test_04_sdp_advertises_h264_with_sprop_parameter_sets(self):
        sdp = self.sdp
        self.assertIn("m=video 0 RTP/AVP 96", sdp)
        self.assertIn("a=rtpmap:96 H264/90000", sdp)
        self.assertIn("a=control:trackID=0", sdp)
        m = re.search(r"sprop-parameter-sets=([^;\r\n]+)", sdp)
        self.assertIsNotNone(m, "SDP must carry sprop-parameter-sets")
        parts = [base64.b64decode(x) for x in m.group(1).split(",")]
        self.assertEqual(len(parts), 2)
        self.assertEqual(parts[0], self.info["sps"])
        self.assertEqual(parts[1], self.info["pps"])
        self.assertEqual(parts[0][0] & 0x1F, 7)
        self.assertEqual(parts[1][0] & 0x1F, 8)
        self.assertIn("TEST ONLY", sdp)

    # -- network flows ----------------------------------------------------
    def test_05_no_auth_full_pull_byte_identical(self):
        with self._server() as (_srv, port, _cfg):
            res = client.pull("127.0.0.1", port, auth="auto", frames=99,
                              idle_timeout=0.8, timeout=30.0)
            self.assertTrue(res["ok"], res.get("error"))
            client.compare_with_source(res, self.src)
            self.assertIsNone(res["auth_scheme_used"])
            self.assertEqual(res["frames_received"], FRAMES)
            self.assertEqual(len(res["_aus"]), FRAMES)
            self.assertTrue(res["matched_source"], res.get("first_mismatch"))
            self.assertTrue(res["source_complete"])
            self.assertEqual(res["matched_aus"], FRAMES)
            self.assertEqual(res["received_nal_count"], res["source_nal_count"])
            self.assertTrue(res["sprop_matches"])
            self.assertTrue(res["seq_contiguous"], res["seq_gaps"])
            self.assertEqual(res["seq_gaps"], [])
            self.assertEqual(res["missing_markers"], [])
            self.assertEqual(res["markers"], FRAMES)
            self.assertTrue(res["get_parameter_ok"])
            self.assertEqual(res["teardown_code"], 200)
            self.assertEqual(set(res["methods_seen"]),
                             {"OPTIONS", "DESCRIBE", "SETUP", "PLAY", "GET_PARAMETER", "TEARDOWN"})
            self.assertTrue(all(c == 200 for c in res["status_codes"].values()),
                            res["status_codes"])
            # RTP over TCP interleaved: the negotiated transport says TCP + interleaved
            self.assertIn("TCP", res["protocol"].upper())
            self.assertIn("interleaved", res["protocol"].lower())
            # first AU carries SPS/PPS/IDR; the other AUs are VCL only
            self.assertEqual(set(res["access_units"][0]["nal_types"]) & {7, 8, 5}, {7, 8, 5})
            self.assertTrue(all(t in (1, 5) for t in res["access_units"][1]["nal_types"]),
                            res["access_units"][1]["nal_types"])
            self.assertGreater(res["rtp_packets"], FRAMES)
            # the packet stream actually used STAP-A and FU-A
            self.assertEqual(res["rtp_packets"], sum(au["packet_count"] for au in res["access_units"]))

    def test_06_basic_auth(self):
        with self._server("--auth", "basic", "--username", USER, "--password", PASSWORD) as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="basic", username=USER,
                              password=PASSWORD, frames=4, idle_timeout=0.5, timeout=20.0)
            self.assertTrue(res["ok"], res.get("error"))
            self.assertEqual(res["auth_scheme_used"], "basic")
            self.assertGreaterEqual(res["frames_received"], 4)
            self.assertEqual(res["status_codes"].get("DESCRIBE"), 200)
            client.compare_with_source(res, self.src)
            self.assertTrue(res["matched_source"], res.get("first_mismatch"))

    def test_07_digest_auth(self):
        with self._server("--auth", "digest", "--username", USER, "--password", PASSWORD) as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="digest", username=USER,
                              password=PASSWORD, frames=4, idle_timeout=0.5, timeout=20.0)
            self.assertTrue(res["ok"], res.get("error"))
            self.assertEqual(res["auth_scheme_used"], "digest")
            self.assertGreaterEqual(res["frames_received"], 4)
            self.assertEqual(res["status_codes"].get("DESCRIBE"), 200)
            client.compare_with_source(res, self.src)
            self.assertTrue(res["matched_source"], res.get("first_mismatch"))

    def test_08_wrong_or_missing_credentials_are_rejected(self):
        with self._server("--auth", "digest", "--username", USER, "--password", PASSWORD) as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="digest", username=USER,
                              password="wrong-password", frames=2, idle_timeout=0.3, timeout=10.0)
            self.assertFalse(res["ok"])
            self.assertIn("401", res.get("error", ""))
            self.assertEqual(res.get("frames_received", 0), 0)
            self.assertEqual(res.get("rtp_packets", 0), 0)

            res2 = client.pull("127.0.0.1", port, auth="none", username=USER,
                               password=PASSWORD, frames=2, idle_timeout=0.3, timeout=10.0)
            self.assertFalse(res2["ok"])
            self.assertIn("authentication", res2.get("error", "").lower())
            self.assertEqual(res2.get("frames_received", 0), 0)

    def test_09_no_stap_a_mode_still_matches_source(self):
        with self._server("--no-stap-a") as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="none", frames=99,
                              idle_timeout=0.8, timeout=30.0)
            self.assertTrue(res["ok"], res.get("error"))
            client.compare_with_source(res, self.src)
            self.assertTrue(res["matched_source"], res.get("first_mismatch"))
            self.assertTrue(res["source_complete"])
            self.assertGreater(res["rtp_packets"], FRAMES + 2,
                               "--no-stap-a should send SPS/PPS as separate packets")
            # re-parse with network capture to prove payload type 24 is absent
            with self._server("--no-stap-a") as (_s2, port2, _c2):
                c = client.RTSPTestClient("127.0.0.1", port2, auth="none")
                try:
                    c._setup_flow()
                    c.receive_frames(9, idle_timeout=0.6, overall_timeout=20.0)
                    rtp_types = {_rtp_kind(ev["data"]) for ev in c.rtp_events if len(ev["data"]) >= 12}
                    self.assertNotIn(24, rtp_types)
                    self.assertIn(28, rtp_types)
                    self.assertIn(1, rtp_types)
                finally:
                    try:
                        c.teardown()
                    except Exception:
                        pass
                    c.close()

    def test_10_marker_loss_is_visible(self):
        with self._server("--marker-loss-every", "3") as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="none", frames=7,
                              idle_timeout=0.6, timeout=20.0)
            self.assertTrue(res["ok"], res.get("error"))
            self.assertGreaterEqual(len(res["_aus"]), 6)
            self.assertIn(2, res["missing_markers"])
            self.assertIn(5, res["missing_markers"])
            self.assertLess(res["markers"], len(res["access_units"]))
            # timestamp grouping still recovers the same AU boundaries
            client.compare_with_source(res, self.src)
            self.assertTrue(res["matched_source"], res.get("first_mismatch"))

    def test_11_dropped_packets_produce_sequence_gaps(self):
        with self._server("--drop-packet-every", "5") as (_s, port, _c):
            res = client.pull("127.0.0.1", port, auth="none", frames=7,
                              idle_timeout=0.7, timeout=20.0)
            # the pull itself may report ok=True (the RTSP session worked);
            # what matters is that the gap is visible in RTP sequence numbers
            self.assertTrue(res["ok"], res.get("error"))
            self.assertTrue(res["seq_gaps"], "expected RTP sequence gaps after packet drops")
            self.assertFalse(res["seq_contiguous"])
            self.assertGreaterEqual(len(res["_aus"]), 4)

    def test_12_ffmpeg_pulls_over_tcp_and_decodes(self):
        # A longer 30-frame (2 s) stream so ffmpeg's "-t 1.5" ends while packets
        # are still flowing; see docs/quality-tools.md (mock streams have no EOS).
        src30 = self.tmp / "synthetic_30f.h264"
        _gen_h264(src30, 30)
        out = self.tmp / "ffmpeg_pull.mp4"
        with self._server(src=src30) as (_s, port, _c):
            url = "rtsp://127.0.0.1:%d/live" % port
            proc = helpers.run([
                helpers.ffmpeg_bin(), "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-rtsp_transport", "tcp", "-i", url, "-t", "1.5", "-c", "copy", str(out),
            ], timeout=60)
            self.assertEqual(proc.returncode, 0)
            self.assertTrue(out.is_file() and out.stat().st_size > 0)
            probe = subprocess.run([
                helpers.ffprobe_bin(), "-v", "error", "-select_streams", "v:0",
                "-count_frames", "-show_entries",
                "stream=codec_name,width,height,nb_read_frames", "-of", "json", str(out),
            ], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
            self.assertEqual(probe.returncode, 0,
                             probe.stderr.decode("utf-8", "replace")[-1000:])
            import json as _json
            streams = _json.loads(probe.stdout.decode("utf-8", "replace"))["streams"]
            self.assertEqual(streams[0]["codec_name"], "h264")
            self.assertEqual((streams[0]["width"], streams[0]["height"]), (160, 120))
            self.assertGreaterEqual(int(streams[0]["nb_read_frames"]), 8)

    def test_13_cli_banner_and_cli_server(self):
        env = dict(**__import__("os").environ)
        proc = subprocess.Popen(
            [sys.executable, str(Path(mrs.__file__)), str(self.src), "--host", "127.0.0.1",
             "--port", "0", "--quiet", "--fps", str(FPS)],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
            encoding="utf-8", errors="replace", env=env,
        )
        lines = []
        port_box = {}
        ready = threading.Event()

        def _reader():
            try:
                for line in proc.stdout:
                    lines.append(line)
                    m = re.search(r"LISTENING rtsp://127\.0\.0\.1:(\d+)/live", line)
                    if m:
                        port_box["port"] = int(m.group(1))
                        ready.set()
            except Exception:
                pass
            ready.set()

        th = threading.Thread(target=_reader, daemon=True)
        th.start()
        try:
            self.assertTrue(ready.wait(15), "server did not print LISTENING within 15 s")
            text = "".join(lines)
            self.assertIn("TEST ONLY", text)
            self.assertIn("[TEST ONLY", text)
            self.assertIn("stream info", text)
            self.assertIn("port", port_box, text[-1000:])
            # the CLI server is reachable and streams the synthetic file
            res = client.pull("127.0.0.1", port_box["port"], auth="none", frames=99,
                              idle_timeout=0.8, timeout=30.0)
            self.assertTrue(res["ok"], res.get("error"))
            client.compare_with_source(res, self.src)
            self.assertTrue(res["source_complete"], res.get("first_mismatch"))
            # auth CLI also prints a clear TEST ONLY URL hint (do not leak generated
            # passwords into logs; here the password is supplied by the test)
            proc2 = subprocess.Popen(
                [sys.executable, str(Path(mrs.__file__)), str(self.src), "--port", "0",
                 "--auth", "digest", "--username", USER, "--password", PASSWORD, "--quiet"],
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                encoding="utf-8", errors="replace", env=env,
            )
            lines2 = []
            ready2 = threading.Event()

            def _reader2():
                try:
                    for line in proc2.stdout:
                        lines2.append(line)
                        if "LISTENING" in line:
                            ready2.set()
                except Exception:
                    pass
                ready2.set()

            th2 = threading.Thread(target=_reader2, daemon=True)
            th2.start()
            try:
                self.assertTrue(ready2.wait(15), "auth CLI server did not start in 15 s")
                out2 = "".join(lines2)
                self.assertIn("TEST ONLY", out2)
                self.assertIn("auth        : digest", out2)
                self.assertIn("ffmpeg URL", out2)
            finally:
                proc2.terminate()
                try:
                    proc2.wait(timeout=5)
                except Exception:
                    proc2.kill()
                try:
                    if proc2.stdout:
                        proc2.stdout.close()
                except Exception:
                    pass
                th2.join(timeout=2)
        finally:
            try:
                proc.terminate()
                proc.wait(timeout=5)
            except Exception:
                proc.kill()
            try:
                if proc.stdout:
                    proc.stdout.close()
            except Exception:
                pass
            th.join(timeout=2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
