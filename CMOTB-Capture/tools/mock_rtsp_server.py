#!/usr/bin/env python3
"""TEST-ONLY local RTSP/RTP source for CMOTB Capture integration tests.

    ############################################################
    #  TEST ONLY - SYNTHETIC STREAM - NOT REAL CAMERA EVIDENCE  #
    ############################################################

This is a tiny RTSP-over-TCP server that replays a local H.264 Annex-B file
(e.g. produced by ffmpeg from lavfi testsrc2).  It exists so the Android
capture client can be exercised without a camera.  It does NOT connect to any
camera, cannot record anything and must never be cited as device evidence.

Supported:
  * OPTIONS / DESCRIBE / SETUP / PLAY / GET_PARAMETER / TEARDOWN
  * optional HTTP Digest (MD5, qop=auth or no qop) or Basic authentication
  * RTP over RTSP TCP interleaved (``$`` framing; SETUP must request TCP)
  * SDP with H.264 ``sprop-parameter-sets`` (profile-level-id included)
  * H.264 single NAL / STAP-A / FU-A packetization
  * paced RTP sending (default 15 fps, timestamp step 90000/fps)
  * fault injection: --marker-loss-every N, --drop-packet-every N
  * --loop for an endless (until TEARDOWN) synthetic stream
  * IPv4 loopback only by default; H.265 is NOT implemented

It is deliberately dependency-free (Python 3.9+ standard library only).

Usage::

    python tools/mock_rtsp_server.py tests/tools/fixtures/sample.h264 --port 8554
    python tools/mock_rtsp_server.py sample.h264 --port 8554 --auth digest \\
        --username mockuser --password <generated-test-password>

    ffmpeg -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 1.5 -c copy out.mp4

See docs/quality-tools.md for details and limitations.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import os
import re
import secrets
import signal
import socket
import socketserver
import struct
import sys
import threading
import time
from pathlib import Path

SERVER_NAME = "cmotb-mock-rtsp-server/TEST-ONLY"
DEFAULT_USER = "mockuser"
DEFAULT_REALM = "cmotb-mock-test"
PUBLIC_METHODS = "OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN"

BANNER = (
    "\n"
    "=======================================================================\n"
    "  CMOTB Capture - MOCK RTSP SERVER  [TEST ONLY]\n"
    "  Synthetic H.264 stream for local automation/integration tests only.\n"
    "  NOT real camera evidence. Never cite this stream as device evidence.\n"
    "=======================================================================\n"
)

_REASONS = {
    200: "OK",
    400: "Bad Request",
    401: "Unauthorized",
    404: "Not Found",
    405: "Method Not Allowed",
    454: "Session Not Found",
    455: "Method Not Valid in This State",
    459: "Aggregate Operation Not Allowed",
    461: "Unsupported Transport",
    500: "Internal Server Error",
}


# ---------------------------------------------------------------------------
# H.264 Annex-B parsing and access-unit assembly
# ---------------------------------------------------------------------------


def split_annexb(data):
    """Split Annex-B byte data into NAL units (without start codes)."""
    starts = []
    i = 0
    n = len(data)
    while i < n - 2:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                starts.append((i, 3))
                i += 3
                continue
            if i + 3 < n and data[i + 2] == 0 and data[i + 3] == 1:
                starts.append((i, 4))
                i += 4
                continue
        i += 1
    nals = []
    for k, (pos, sc) in enumerate(starts):
        begin = pos + sc
        end = starts[k + 1][0] if k + 1 < len(starts) else n
        nal = data[begin:end]
        if nal:
            nals.append(nal)
    return nals


def _unescape_rbsp(data):
    out = bytearray()
    zeros = 0
    i = 0
    while i < len(data):
        b = data[i]
        if zeros >= 2 and b == 3:
            zeros = 0
            i += 1
            continue
        out.append(b)
        zeros = zeros + 1 if b == 0 else 0
        i += 1
    return bytes(out)


def _read_ue_bits(data, bitpos):
    """Return (value, new_bitpos) for Exp-Golomb ue(v); None on malformed data."""
    zeros = 0
    nbits = len(data) * 8
    p = bitpos
    while p < nbits and zeros < 32:
        bit = (data[p >> 3] >> (7 - (p & 7))) & 1
        if bit:
            break
        zeros += 1
        p += 1
    if zeros >= 32 or p >= nbits:
        return None
    p += 1
    val = 0
    for _ in range(zeros):
        if p >= nbits:
            return None
        val = (val << 1) | ((data[p >> 3] >> (7 - (p & 7))) & 1)
        p += 1
    return (1 << zeros) - 1 + val, p


def first_mb_in_slice(nal):
    """Best-effort parse of first_mb_in_slice for a VCL NAL; None if unknown."""
    if not nal:
        return None
    rbsp = _unescape_rbsp(nal[1:])
    res = _read_ue_bits(rbsp, 0)
    return res[0] if res else None


VCL_NAL_TYPES = {1, 2, 3, 4, 5}
PARAM_NAL_TYPES = {7, 8}


def assemble_access_units(nals):
    """Group NAL units into access units (frames) for a typical x264 stream.

    Heuristic (documented limitation): a new AU starts when a VCL NAL follows
    an AU that already contains a VCL NAL and first_mb_in_slice == 0 (or the
    value cannot be parsed), or when SPS/PPS/SEI/AUD follows a VCL NAL.
    Multi-slice pictures and arbitrary non-VCL orderings are handled on a best
    effort basis only; streams produced by ffmpeg/libx264 for the mock tests
    are single-slice with prefix SPS/PPS/SEI.
    """
    aus = []
    cur = []
    cur_has_vcl = False

    def flush():
        nonlocal cur, cur_has_vcl
        if cur:
            aus.append(cur)
        cur = []
        cur_has_vcl = False

    for nal in nals:
        t = nal[0] & 0x1F
        is_vcl = t in VCL_NAL_TYPES
        if not cur:
            cur = [nal]
            cur_has_vcl = is_vcl
            continue
        new_au = False
        if is_vcl:
            if cur_has_vcl:
                fm = first_mb_in_slice(nal)
                # Only first_mb_in_slice == 0 starts a new picture; IDR slices
                # with first_mb > 0 are additional slices of the same picture.
                new_au = fm is None or fm == 0
        else:
            # non-VCL after VCL: begins the next access unit (SPS/PPS/SEI/AUD)
            if cur_has_vcl:
                new_au = True
        if new_au:
            flush()
            cur = [nal]
            cur_has_vcl = is_vcl
        else:
            cur.append(nal)
            cur_has_vcl = cur_has_vcl or is_vcl
    flush()
    return aus


def load_h264_annexb(path):
    """Load *path* and return (aus, info).  Raises ValueError on unusable input."""
    data = Path(path).read_bytes()
    if not data:
        raise ValueError("stream file is empty: %s" % path)
    nals = split_annexb(data)
    if not nals:
        raise ValueError(
            "no Annex-B start codes found in %s (expected raw H.264 .h264; "
            "convert mp4 with: ffmpeg -i in.mp4 -c copy -an -f h264 out.h264)" % path
        )
    aus = assemble_access_units(nals)
    sps = next((n for n in nals if (n[0] & 0x1F) == 7), None)
    pps = next((n for n in nals if (n[0] & 0x1F) == 8), None)
    if sps is None or pps is None:
        raise ValueError("stream has no SPS/PPS NAL units; cannot build SDP sprop-parameter-sets")
    if len(sps) < 4:
        raise ValueError("SPS too short")
    info = {
        "path": str(Path(path).resolve()),
        "bytes": len(data),
        "nal_count": len(nals),
        "access_units": len(aus),
        "sps": sps,
        "pps": pps,
        "profile_level_id": "%02x%02x%02x" % (sps[1], sps[2], sps[3]),
        "has_idr": any((n[0] & 0x1F) == 5 for n in nals),
        "types": sorted({n[0] & 0x1F for n in nals}),
    }
    return aus, info


# ---------------------------------------------------------------------------
# RTP packetization
# ---------------------------------------------------------------------------


def _rtp_header(payload, seq, timestamp, marker, ssrc, payload_type=96):
    b0 = 0x80  # V=2, P=0, X=0, CC=0
    b1 = (0x80 if marker else 0) | (payload_type & 0x7F)
    return struct.pack("!BBHII", b0, b1, seq & 0xFFFF, timestamp & 0xFFFFFFFF, ssrc & 0xFFFFFFFF) + payload


def packetize_au(nals, *, mtu=1400, timestamp=0, seq=1, ssrc=0x12345678, payload_type=96, use_stap=True):
    """Packetize one access unit into RTP packets -> list of (bytes, new_seq).

    ``mtu`` is the maximum RTP packet size in bytes (header included, assuming
    a 12-byte RTP header).  Small NAL units are aggregated into STAP-A when
    two or more fit; large NAL units are fragmented into FU-A.  The RTP marker
    bit is set on the last packet of the access unit.
    """
    max_payload = max(64, mtu - 12)
    payloads = []  # list of bytes (RTP payloads), order preserved
    batch = []  # small NAL units pending for STAP-A / single NAL

    def batch_size(items):
        return 1 + sum(2 + len(x) for x in items)

    def flush_batch():
        if not batch:
            return
        items = list(batch)
        batch.clear()
        if use_stap and len(items) >= 2:
            payloads.append(bytes([24]) + b"".join(struct.pack("!H", len(x)) + x for x in items))
        else:
            for x in items:
                payloads.append(bytes(x))

    for nal in nals:
        if len(nal) <= max_payload - 2 and len(nal) > 0 and not (use_stap and batch_size(batch + [nal]) > max_payload):
            batch.append(nal)
            continue
        # a NAL that does not fit as a small single unit: flush pending smalls first
        flush_batch()
        if len(nal) <= max_payload:
            # fits as single NAL even without STAP-A
            payloads.append(bytes(nal))
            continue
        # FU-A fragmentation of nal[1:]
        nal_type = nal[0] & 0x1F
        indicator = (nal[0] & 0xE0) | 28
        body = nal[1:]
        chunk_size = max_payload - 2
        offset = 0
        chunks = []
        while offset < len(body):
            chunk = body[offset:offset + chunk_size]
            chunks.append(chunk)
            offset += chunk_size
        for idx, chunk in enumerate(chunks):
            fu_header = (0x80 if idx == 0 else 0) | (0x40 if idx == len(chunks) - 1 else 0) | nal_type
            payloads.append(bytes([indicator, fu_header]) + chunk)
    flush_batch()

    out = []
    cur_seq = seq
    last = len(payloads) - 1
    for i, payload in enumerate(payloads):
        pkt = _rtp_header(payload, cur_seq, timestamp, i == last, ssrc, payload_type)
        out.append((pkt, cur_seq))
        cur_seq = (cur_seq + 1) & 0xFFFF
    return out, cur_seq


def build_sdp(info, *, control="*", duration_s=None, fps=15.0):
    """Build the SDP body advertised by DESCRIBE (H.264 only)."""
    sps_b64 = base64.b64encode(info["sps"]).decode("ascii")
    pps_b64 = base64.b64encode(info["pps"]).decode("ascii")
    a_range = "a=range:npt=0-%.3f\r\n" % duration_s if duration_s else ""
    lines = [
        "v=0",
        "o=- 1 1 IN IP4 127.0.0.1",
        "s=CMOTB Capture MOCK RTSP stream [TEST ONLY]",
        "i=TEST ONLY synthetic lavfi video; not real camera evidence",
        "c=IN IP4 0.0.0.0",
        "t=0 0",
        "a=tool:cmotb-mock-rtsp-server TEST-ONLY",
        "a=type:broadcast",
        "a=control:*",
        a_range.rstrip("\r\n"),
        "m=video 0 RTP/AVP 96",
        "a=rtpmap:96 H264/90000",
        "a=fmtp:96 packetization-mode=1;profile-level-id=%s;sprop-parameter-sets=%s,%s"
        % (info["profile_level_id"], sps_b64, pps_b64),
        "a=control:trackID=0",
    ]
    return "\r\n".join([ln for ln in lines if ln != ""]) + "\r\n"


# ---------------------------------------------------------------------------
# Authentication
# ---------------------------------------------------------------------------


def parse_auth_params(value):
    params = {}
    for m in re.finditer(r'([A-Za-z0-9_-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^,\s]+))', value or ""):
        v = m.group(2) if m.group(2) is not None else m.group(3)
        params[m.group(1).lower()] = v
    return params


def md5_hex(text):
    return hashlib.md5(text.encode("utf-8")).hexdigest()


def check_authorization(cfg, header_value, method, uri):
    """Validate Basic/Digest Authorization against the test server config."""
    if cfg.auth == "none":
        return True
    if not header_value:
        return False
    scheme, _, rest = header_value.strip().partition(" ")
    scheme = scheme.lower()
    if cfg.auth == "basic":
        if scheme != "basic":
            return False
        try:
            decoded = base64.b64decode(rest.strip(), validate=True).decode("utf-8")
        except Exception:
            return False
        return hmac.compare_digest(decoded, "%s:%s" % (cfg.username, cfg.password))
    if cfg.auth == "digest":
        if scheme != "digest":
            return False
        p = parse_auth_params(rest)
        if p.get("username") != cfg.username:
            return False
        if p.get("nonce") != cfg.nonce:
            return False
        req_uri = p.get("uri") or uri
        ha1 = md5_hex("%s:%s:%s" % (cfg.username, cfg.realm, cfg.password))
        ha2 = md5_hex("%s:%s" % (method, req_uri))
        qop = p.get("qop")
        if qop:
            if qop not in ("auth",):
                return False
            expected = md5_hex("%s:%s:%s:%s:%s:%s" % (ha1, cfg.nonce, p.get("nc", ""), p.get("cnonce", ""), qop, ha2))
        else:
            expected = md5_hex("%s:%s:%s" % (ha1, cfg.nonce, ha2))
        return hmac.compare_digest(expected, (p.get("response") or "").lower())
    return False


def challenge_header(cfg):
    if cfg.auth == "basic":
        return 'Basic realm="%s"' % cfg.realm
    if cfg.auth == "digest":
        return 'Digest realm="%s", nonce="%s", qop="auth", algorithm=MD5' % (cfg.realm, cfg.nonce)
    return ""


# ---------------------------------------------------------------------------
# RTSP handler / server
# ---------------------------------------------------------------------------


class RTSPHandler(socketserver.StreamRequestHandler):
    server: "RTSPServer"

    def setup(self):
        super().setup()
        self.send_lock = threading.Lock()
        self.session_id = None
        self.track_url = None
        self.interleaved = (0, 1)
        self.stream_thread = None
        self.stop_event = None
        self.next_seq = 1
        self.next_ts = 0
        self.peer = "%s:%s" % self.client_address[:2]
        try:
            self.request.settimeout(None)
        except OSError:
            pass

    # -- low-level output -------------------------------------------------
    def _send_bytes(self, data):
        with self.send_lock:
            try:
                self.request.sendall(data)
            except OSError:
                if self.stop_event is not None:
                    self.stop_event.set()
                raise

    def _send_response(self, cseq, code, headers=None, body=b""):
        reason = _REASONS.get(code, "OK" if 200 <= code < 300 else "Error")
        lines = ["RTSP/1.0 %d %s" % (code, reason), "CSeq: %s" % cseq, "Server: %s" % SERVER_NAME]
        hdrs = list(headers or [])
        names = {k.lower() for k, _ in hdrs}
        if body and "content-length" not in names:
            hdrs.append(("Content-Length", str(len(body))))
        for k, v in hdrs:
            lines.append("%s: %s" % (k, v))
        raw = ("\r\n".join(lines) + "\r\n\r\n").encode("latin-1") + (body or b"")
        self._send_bytes(raw)

    def _send_interleaved(self, rtp_bytes):
        frame = b"$" + bytes([self.interleaved[0] & 0xFF]) + struct.pack("!H", len(rtp_bytes)) + rtp_bytes
        self._send_bytes(frame)

    # -- request handling --------------------------------------------------
    def handle(self):
        cfg = self.server.cfg
        while True:
            try:
                line = self.rfile.readline()
            except OSError:
                break
            if not line:
                break
            try:
                line = line.decode("latin-1").strip()
            except Exception:
                break
            if not line:
                continue
            parts = line.split()
            if len(parts) < 3:
                self._safe_error("0", 400, "malformed request line")
                continue
            method, uri, _version = parts[0].upper(), parts[1], parts[2]
            headers = {}
            bad = False
            while True:
                h = self.rfile.readline()
                if not h:
                    bad = True
                    break
                if h in (b"\r\n", b"\n"):
                    break
                text = h.decode("latin-1", "replace").rstrip("\r\n")
                if ":" not in text:
                    continue
                k, _, v = text.partition(":")
                headers[k.strip().lower()] = v.strip()
            if bad:
                break
            body = b""
            cl = headers.get("content-length", "")
            if cl.isdigit() and int(cl) > 0:
                try:
                    body = self.rfile.read(int(cl))
                except OSError:
                    break
            cseq = headers.get("cseq", "0")

            if not cfg.quiet:
                print("[TEST ONLY] %s %s %s" % (self.peer, method, uri), flush=True)

            if method not in ("OPTIONS", "DESCRIBE", "SETUP", "PLAY", "GET_PARAMETER", "TEARDOWN"):
                self._send_response(cseq, 405, [("Allow", PUBLIC_METHODS)])
                continue

            # OPTIONS is answered without auth (lets clients discover the server).
            if method != "OPTIONS" and not check_authorization(cfg, headers.get("authorization"), method, uri):
                extra = [("WWW-Authenticate", challenge_header(cfg))] if cfg.auth != "none" else []
                if not cfg.quiet:
                    print("[TEST ONLY] %s -> 401 auth required (%s)" % (self.peer, cfg.auth), flush=True)
                self._send_response(cseq, 401, extra)
                continue

            try:
                keep = self._dispatch(method, uri, headers, body, cseq)
            except OSError:
                break
            except Exception as exc:  # never kill the whole server on one bad request
                try:
                    self._send_response(cseq, 500, body=("internal test-server error: %s" % exc).encode("utf-8"))
                except OSError:
                    pass
                if not cfg.quiet:
                    print("[TEST ONLY] error handling %s: %s" % (method, exc), flush=True)
                break
            if not keep:
                break
        self._stop_stream()

    def _safe_error(self, cseq, code, message=""):
        try:
            self._send_response(cseq, code, body=message.encode("utf-8"))
        except OSError:
            pass

    def _dispatch(self, method, uri, headers, body, cseq):
        cfg = self.server.cfg
        if method == "OPTIONS":
            self._send_response(cseq, 200, [("Public", PUBLIC_METHODS)])
            return True

        if method == "DESCRIBE":
            sdp = self.server.sdp.encode("ascii")
            base = uri if uri.endswith("/") else uri + "/"
            self._send_response(
                cseq,
                200,
                [
                    ("Content-Type", "application/sdp"),
                    ("Content-Base", base),
                    ("Cache-Control", "no-cache"),
                ],
                body=sdp,
            )
            return True

        if method == "SETUP":
            transport = headers.get("transport", "")
            tl = transport.upper()
            if "RTP/AVP/TCP" not in tl and not ("TCP" in tl and "INTERLEAVED" in tl):
                self._send_response(
                    cseq,
                    461,
                    [("Transport", "RTP/AVP/TCP;unicast;interleaved=0-1")],
                )
                return True
            m = re.search(r"interleaved\s*=\s*(\d+)\s*-\s*(\d+)", transport, re.IGNORECASE)
            a, b = (int(m.group(1)), int(m.group(2))) if m else (0, 1)
            if a < 0 or a > 255 or b < 0 or b > 255:
                self._send_response(cseq, 400)
                return True
            self.interleaved = (a, b)
            sid = headers.get("session", "").split(";")[0].strip()
            if not sid or self.session_id is None:
                sid = self.session_id or secrets.token_hex(4)
            self.session_id = sid
            self.track_url = uri if "trackid=" in uri.lower() else uri.rstrip("/") + "/trackID=0"
            transport_reply = "RTP/AVP/TCP;unicast;interleaved=%d-%d;ssrc=%08X;mode=PLAY" % (a, b, cfg.ssrc)
            self._send_response(
                cseq,
                200,
                [("Transport", transport_reply), ("Session", "%s;timeout=60" % self.session_id)],
            )
            return True

        if method == "PLAY":
            sid = headers.get("session", "").split(";")[0].strip()
            if not self.session_id or not sid or sid != self.session_id:
                self._send_response(cseq, 454)
                return True
            self._stop_stream()
            self.next_seq = 1
            self.next_ts = 0
            self.stop_event = threading.Event()
            rtp_info_url = self.track_url or (uri.rstrip("/") + "/trackID=0")
            rtp_info = "%s;seq=%d;rtptime=%d" % (rtp_info_url, self.next_seq, self.next_ts)
            self._send_response(
                cseq,
                200,
                [
                    ("Session", self.session_id),
                    ("Range", "npt=0.000-"),
                    ("RTP-Info", rtp_info),
                ],
            )
            self.stream_thread = threading.Thread(
                target=self._stream_loop, name="rtsp-test-stream", daemon=True
            )
            self.stream_thread.start()
            return True

        if method == "GET_PARAMETER":
            extra = []
            if self.session_id:
                extra.append(("Session", self.session_id))
            if body:
                extra.append(("Content-Type", "text/parameters"))
            self._send_response(cseq, 200, extra)
            return True

        if method == "TEARDOWN":
            self._stop_stream()
            extra = [("Session", self.session_id)] if self.session_id else []
            self._send_response(cseq, 200, extra)
            return False

        self._send_response(cseq, 405, [("Allow", PUBLIC_METHODS)])
        return True

    # -- streaming ---------------------------------------------------------
    def _stop_stream(self):
        ev = self.stop_event
        if ev is not None:
            ev.set()
        t = self.stream_thread
        if t is not None and t is not threading.current_thread() and t.is_alive():
            t.join(timeout=2.0)
        self.stream_thread = None

    def _stream_loop(self):
        cfg = self.server.cfg
        aus = self.server.aus
        stop = self.stop_event
        interval = 1.0 / float(cfg.fps)
        ts_step = int(round(90000.0 / float(cfg.fps))) & 0xFFFFFFFF
        seq = self.next_seq
        ts = self.next_ts
        sent_aus = 0
        packet_index = 0
        started = time.monotonic()
        first_ts = ts
        try:
            while not stop.is_set():
                for au in aus:
                    if stop.is_set():
                        return
                    target = started + sent_aus * interval
                    delay = target - time.monotonic()
                    if delay > 0 and stop.wait(delay):
                        return
                    if stop.is_set():
                        return
                    packets, seq_after = packetize_au(
                        au,
                        mtu=cfg.mtu,
                        timestamp=ts,
                        seq=seq,
                        ssrc=cfg.ssrc,
                        payload_type=cfg.payload_type,
                        use_stap=cfg.stap_a,
                    )
                    last_idx = len(packets) - 1
                    for i, (pkt, pkt_seq) in enumerate(packets):
                        packet_index += 1
                        # advance seq even for dropped packets so receivers see a gap
                        seq = (pkt_seq + 1) & 0xFFFF
                        if cfg.drop_packet_every and packet_index % cfg.drop_packet_every == 0:
                            continue
                        if cfg.marker_loss_every and (sent_aus + 1) % cfg.marker_loss_every == 0 and i == last_idx:
                            # strip marker: rebuild header with M=0
                            pkt = pkt[:1] + bytes([pkt[1] & 0x7F]) + pkt[2:]
                        self._send_interleaved(pkt)
                    self.next_seq = seq
                    ts = (ts + ts_step) & 0xFFFFFFFF
                    self.next_ts = ts
                    sent_aus += 1
                    if not cfg.loop and sent_aus >= len(aus):
                        break
                if not cfg.loop:
                    break
                if not aus:  # pragma: no cover - empty AU list rejected at load time
                    break
                # loop mode: continue with the next timestamp; keep RTP seq/ts monotonic
        except OSError:
            stop.set()
        except Exception as exc:  # pragma: no cover - diagnostics only
            if not cfg.quiet:
                print("[TEST ONLY] stream thread stopped: %s: %s" % (type(exc).__name__, exc), flush=True)
            stop.set()


class RTSPServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 16

    def __init__(self, server_address, cfg, aus, sdp):
        self.cfg = cfg
        self.aus = aus
        self.sdp = sdp
        super().__init__(server_address, RTSPHandler)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser():
    p = argparse.ArgumentParser(
        description="TEST-ONLY local RTSP-over-TCP H.264 replay server (synthetic stream; not camera evidence)."
    )
    p.add_argument("stream", help="H.264 Annex-B file (.h264) generated by ffmpeg")
    p.add_argument("--host", default="127.0.0.1", help="bind address (default 127.0.0.1; loopback recommended)")
    p.add_argument("--port", type=int, default=8554, help="TCP port (default 8554; 0 = pick a free port)")
    p.add_argument("--fps", type=float, default=15.0, help="send rate in frames/second (default 15)")
    p.add_argument("--auth", choices=["none", "basic", "digest"], default="none", help="optional RTSP authentication")
    p.add_argument("--username", default=DEFAULT_USER)
    p.add_argument("--password", default=None, help="test password (if omitted with --auth, a random one is generated and printed)")
    p.add_argument("--realm", default=DEFAULT_REALM)
    p.add_argument("--mtu", type=int, default=1400, help="max RTP packet size incl. 12-byte header (default 1400)")
    p.add_argument("--no-stap-a", dest="stap_a", action="store_false", help="disable STAP-A aggregation (single NAL / FU-A only)")
    p.add_argument("--loop", action="store_true", help="repeat the stream until TEARDOWN (default: stream once)")
    p.add_argument("--marker-loss-every", type=int, default=0, metavar="N", help="fault injection: clear the RTP marker bit on every Nth frame")
    p.add_argument("--drop-packet-every", type=int, default=0, metavar="N", help="fault injection: skip every Nth RTP packet (seq still advances)")
    p.add_argument("--quiet", action="store_true", help="suppress per-request logs (banner still printed)")
    p.add_argument("--version", action="version", version="mock_rtsp_server 1.0.0 (TEST ONLY)")
    return p


def _build_cfg(args):
    cfg = argparse.Namespace()
    cfg.host = args.host
    cfg.port = args.port
    cfg.fps = args.fps
    cfg.auth = args.auth
    cfg.username = args.username
    cfg.realm = args.realm
    cfg.mtu = args.mtu
    cfg.stap_a = bool(args.stap_a)
    cfg.loop = args.loop
    cfg.marker_loss_every = max(0, args.marker_loss_every)
    cfg.drop_packet_every = max(0, args.drop_packet_every)
    cfg.quiet = args.quiet
    cfg.ssrc = 0x5A17C0DE
    cfg.payload_type = 96
    cfg.nonce = secrets.token_hex(16)
    cfg.generated_password = False
    if args.auth != "none":
        if args.password is None:
            cfg.password = secrets.token_urlsafe(12)
            cfg.generated_password = True
        else:
            cfg.password = args.password
    else:
        cfg.password = args.password or ""
    if args.fps <= 0:
        raise ValueError("--fps must be > 0")
    if args.mtu < 64:
        raise ValueError("--mtu must be >= 64")
    if not (0 <= args.port <= 65535):
        raise ValueError("--port must be in 0..65535")
    return cfg


def main(argv=None):
    for _stream in (sys.stdout, sys.stderr):
        try:
            if not _stream.isatty():
                _stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    parser = build_parser()
    args = parser.parse_args(argv)
    print(BANNER, flush=True)
    try:
        cfg = _build_cfg(args)
    except ValueError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 2
    try:
        aus, info = load_h264_annexb(args.stream)
    except (OSError, ValueError) as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 2
    if not aus:
        print("error: stream has no access units", file=sys.stderr)
        return 2
    duration = len(aus) / cfg.fps
    sdp = build_sdp(info, duration_s=duration, fps=cfg.fps)
    try:
        server = RTSPServer((cfg.host, cfg.port), cfg, aus, sdp)
    except OSError as exc:
        print("error: cannot listen on %s:%s: %s" % (cfg.host, cfg.port, exc), file=sys.stderr)
        return 1
    host, port = server.server_address[0], server.server_address[1]
    print("stream file : %s" % info["path"], flush=True)
    print(
        "stream info : %d access unit(s), %d NAL unit(s), types=%s, SPS=%d B, PPS=%d B, profile-level-id=%s"
        % (info["access_units"], info["nal_count"], info["types"], len(info["sps"]), len(info["pps"]), info["profile_level_id"]),
        flush=True,
    )
    print("pacing      : %.3f fps, RTP timestamp step %d, mtu=%d, STAP-A=%s, loop=%s"
          % (cfg.fps, int(round(90000.0 / cfg.fps)), cfg.mtu, "on" if cfg.stap_a else "off", "on" if cfg.loop else "off"), flush=True)
    if cfg.auth != "none":
        authline = "auth        : %s, realm=%r, username=%r" % (cfg.auth, cfg.realm, cfg.username)
        if cfg.generated_password:
            authline += ", generated password=%s" % cfg.password
        else:
            authline += ", password=<as supplied>"
        print(authline, flush=True)
    if cfg.marker_loss_every:
        print("fault       : RTP marker cleared every %d frame(s)" % cfg.marker_loss_every, flush=True)
    if cfg.drop_packet_every:
        print("fault       : every %d-th RTP packet dropped (sequence number still advances)" % cfg.drop_packet_every, flush=True)
    print("", flush=True)
    print("LISTENING rtsp://%s:%d/live  [TEST ONLY - synthetic stream]" % (host if host else "127.0.0.1", port), flush=True)
    if cfg.auth != "none":
        print("  ffmpeg URL (test credentials only): rtsp://%s:%s@%s:%d/live"
              % (cfg.username, cfg.password, host if host else "127.0.0.1", port), flush=True)
    print("  ffmpeg example: ffmpeg -rtsp_transport tcp -i <url> -t %.1f -c copy out.mp4" % min(duration, 5.0), flush=True)
    print("  Press Ctrl+C to stop the TEST-ONLY server.", flush=True)

    def _shutdown(signum=None, frame=None):
        threading.Thread(target=server.shutdown, daemon=True).start()

    old_int = None
    try:
        old_int = signal.signal(signal.SIGINT, _shutdown)
    except (ValueError, OSError):
        old_int = None
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        try:
            server.server_close()
        except Exception:
            pass
        if old_int is not None:
            try:
                signal.signal(signal.SIGINT, old_int)
            except (ValueError, OSError):
                pass
    print("[TEST ONLY] mock RTSP server stopped", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
