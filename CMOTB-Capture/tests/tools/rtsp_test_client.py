#!/usr/bin/env python3
"""Minimal stdlib RTSP-over-TCP RTP receiver for exercising the TEST-ONLY mock server.

Used by tests/tools/test_mock_rtsp.py and handy for manual checks:

    python tests/tools/rtsp_test_client.py \
        --url rtsp://127.0.0.1:8554/live --frames 10 \
        --source tests/tools/fixtures/sample.h264

It speaks OPTIONS -> DESCRIBE -> SETUP -> PLAY -> (GET_PARAMETER) -> TEARDOWN,
handles Basic or Digest auth (qop=auth / no qop), reads interleaved RTP, and
reassembles single NAL / STAP-A / FU-A into access units so the received
H.264 bytes can be compared with the source Annex-B file.

This is a TEST helper only; it is not a production player and not evidence.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import socket
import struct
import sys
import time
from collections import OrderedDict
from pathlib import Path

_HERE = Path(__file__).resolve().parent
_TOOLS = _HERE.parents[1] / "tools"
for _p in (str(_TOOLS), str(_HERE)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from mock_rtsp_server import load_h264_annexb, parse_auth_params  # noqa: E402


class RTSPError(RuntimeError):
    pass


class Response:
    def __init__(self, code, reason, headers, body=b""):
        self.code = code
        self.reason = reason
        self.headers = headers
        self.body = body

    def __repr__(self):
        return "<Response %s %s>" % (self.code, self.reason)


def md5_hex(s):
    return hashlib.md5(s.encode("utf-8")).hexdigest()


class RTSPTestClient:
    def __init__(self, host, port, path="/live", auth="none", username=None, password=None, timeout=10.0):
        self.host = host
        self.port = port
        self.path = path
        self.url = "rtsp://%s:%d%s" % (host, port, path)
        self.auth = auth
        self.username = username
        self.password = password
        self.timeout = timeout
        self.sock = None
        self.buf = bytearray()
        self.cseq = 0
        self.rtp_events = []
        self.challenge = None
        self.challenge_scheme = None
        self.nc = 0
        self.session_id = None
        self.sdp = ""
        self.content_base = None
        self.track_url = None
        self.sprop = []
        self.public = ""
        self.rtp_info = ""
        self.responses = []  # (method, Response)
        self.auth_scheme_used = None
        self.protocol = None

    # -- socket plumbing ---------------------------------------------------
    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(self.timeout)
        return self

    def close(self):
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None

    def _fill(self, timeout=None):
        if timeout is not None:
            self.sock.settimeout(max(0.01, timeout))
        chunk = self.sock.recv(65536)
        if not chunk:
            raise EOFError("connection closed by mock RTSP server")
        self.buf += chunk

    def _take(self, n):
        while len(self.buf) < n:
            self._fill()
        data = bytes(self.buf[:n])
        del self.buf[:n]
        return data

    def _try_consume_rtp(self):
        """Consume one complete interleaved RTP frame from the head of buffer.

        Returns True (consumed), False (not an interleaved frame), None (need more data).
        """
        if not self.buf.startswith(b"$"):
            return False
        if len(self.buf) < 4:
            return None
        channel = self.buf[1]
        length = int.from_bytes(self.buf[2:4], "big")
        if len(self.buf) < 4 + length:
            return None
        frame = bytes(self.buf[4:4 + length])
        del self.buf[:4 + length]
        self.rtp_events.append({"channel": channel, "data": frame})
        return True

    def _read_response(self):
        while True:
            while True:
                r = self._try_consume_rtp()
                if r is True:
                    continue
                break
            if self.buf.startswith(b"$"):
                self._fill()
                continue
            idx = self.buf.find(b"\r\n\r\n")
            if idx < 0:
                self._fill()
                continue
            head = bytes(self.buf[:idx]).decode("latin-1")
            del self.buf[:idx + 4]
            lines = head.split("\r\n")
            m = re.match(r"RTSP/\d\.\d\s+(\d+)\s*(.*)", lines[0])
            if not m:
                raise RTSPError("unexpected RTSP response line: %r" % lines[0])
            code = int(m.group(1))
            headers = {}
            for line in lines[1:]:
                if ":" in line:
                    k, _, v = line.partition(":")
                    headers[k.strip().lower()] = v.strip()
            cl = int(headers.get("content-length", "0") or 0)
            if cl:
                while len(self.buf) < cl:
                    self._fill()
                body = bytes(self.buf[:cl])
                del self.buf[:cl]
            else:
                body = b""
            return Response(code, m.group(2), headers, body)

    # -- auth --------------------------------------------------------------
    def _consume_challenge(self, response):
        wa = response.headers.get("www-authenticate", "")
        if wa.lower().startswith("digest"):
            self.challenge_scheme = "digest"
            self.challenge = parse_auth_params(wa.partition(" ")[2])
        elif wa.lower().startswith("basic"):
            self.challenge_scheme = "basic"
            self.challenge = {"realm": wa.partition(" ")[2].strip('"')}
        else:
            raise RTSPError("401 without supported WWW-Authenticate: %r" % wa)

    def _authorization(self, method, url):
        if self.challenge_scheme == "basic":
            token = base64.b64encode(("%s:%s" % (self.username, self.password)).encode("utf-8")).decode("ascii")
            return "Basic " + token
        ch = self.challenge or {}
        realm = ch.get("realm", "")
        nonce = ch.get("nonce", "")
        ha1 = md5_hex("%s:%s:%s" % (self.username, realm, self.password))
        ha2 = md5_hex("%s:%s" % (method, url))
        qop = ch.get("qop")
        if qop:
            qop_use = "auth" if "auth" in [x.strip() for x in qop.split(",")] else qop.split(",")[0].strip()
            self.nc += 1
            nc = "%08x" % self.nc
            cnonce = secrets.token_hex(8)
            response = md5_hex("%s:%s:%s:%s:%s:%s" % (ha1, nonce, nc, cnonce, qop_use, ha2))
            return (
                'Digest username="%s", realm="%s", nonce="%s", uri="%s", response="%s", '
                'qop=%s, nc=%s, cnonce="%s", algorithm=MD5'
                % (self.username, realm, nonce, url, response, qop_use, nc, cnonce)
            )
        response = md5_hex("%s:%s:%s" % (ha1, nonce, ha2))
        return 'Digest username="%s", realm="%s", nonce="%s", uri="%s", response="%s"' % (
            self.username,
            realm,
            nonce,
            url,
            response,
        )

    # -- requests ----------------------------------------------------------
    def request(self, method, url, headers=None, body=b""):
        headers = dict(headers or {})
        attempt = 0
        while True:
            self.cseq += 1
            cseq = self.cseq
            use_headers = dict(headers)
            use_headers["CSeq"] = str(cseq)
            use_headers["User-Agent"] = "cmotb-rtsp-test-client/1.0 (TEST ONLY)"
            if self.challenge_scheme is not None and attempt == 1:
                use_headers["Authorization"] = self._authorization(method, url)
            if body:
                use_headers["Content-Length"] = str(len(body))
            lines = ["%s %s RTSP/1.0" % (method, url)]
            for k, v in use_headers.items():
                lines.append("%s: %s" % (k, v))
            raw = ("\r\n".join(lines) + "\r\n\r\n").encode("utf-8") + body
            self.sock.sendall(raw)
            resp = self._read_response()
            self.responses.append((method, resp))
            if resp.code == 401 and attempt == 0:
                self._consume_challenge(resp)
                attempt = 1
                continue
            return resp

    def _setup_flow(self):
        self.connect()
        r = self.request("OPTIONS", self.url)
        if r.code != 200:
            raise RTSPError("OPTIONS failed: %s" % r)
        self.public = r.headers.get("public", "")
        if "DESCRIBE" not in self.public.upper():
            raise RTSPError("OPTIONS Public does not advertise DESCRIBE: %r" % self.public)

        r = self.request("DESCRIBE", self.url, {"Accept": "application/sdp"})
        if r.code != 200:
            raise RTSPError("DESCRIBE failed: %s" % r)
        if self.challenge_scheme:
            self.auth_scheme_used = self.challenge_scheme
        self.sdp = r.body.decode("utf-8", "replace")
        self.content_base = r.headers.get("content-base", self.url + "/")
        self._parse_sdp()

        track = self.content_base.rstrip("/") + "/trackID=0"
        self.track_url = track
        r = self.request(
            "SETUP",
            track,
            {
                "Transport": "RTP/AVP/TCP;unicast;interleaved=0-1",
                "Session": self.session_id or "",
            },
        )
        if r.code != 200:
            raise RTSPError("SETUP failed: %s (%s)" % (r, r.body[:200]))
        tr = r.headers.get("transport", "")
        if "TCP" not in tr.upper():
            raise RTSPError("server did not agree to RTP over TCP: %r" % tr)
        self.session_id = r.headers.get("session", "").split(";")[0].strip()
        self.protocol = tr

        r = self.request("PLAY", self.url, {"Session": self.session_id, "Range": "npt=0.000-"})
        if r.code != 200:
            raise RTSPError("PLAY failed: %s (%s)" % (r, r.body[:200]))
        self.rtp_info = r.headers.get("rtp-info", "")
        time.sleep(0.02)

    def _parse_sdp(self):
        self.sprop = []
        for line in self.sdp.splitlines():
            if line.startswith("a=rtpmap:") and "H264/" in line.upper():
                pass
            if line.startswith("a=fmtp:"):
                m = re.search(r"sprop-parameter-sets=([^;\s]+)", line)
                if m:
                    self.sprop = [p for p in m.group(1).split(",") if p]

    # -- receiving ---------------------------------------------------------
    def _timestamps(self):
        out = []
        for ev in self.rtp_events:
            d = ev["data"]
            if len(d) < 12:
                continue
            ts = struct.unpack("!I", d[4:8])[0]
            if not out or out[-1] != ts:
                out.append(ts)
        return out

    def receive_frames(self, target_frames, idle_timeout=1.5, overall_timeout=30.0):
        deadline = time.monotonic() + overall_timeout
        idle = time.monotonic() + idle_timeout
        while len(self._timestamps()) < target_frames and time.monotonic() < deadline and time.monotonic() < idle:
            while True:
                r = self._try_consume_rtp()
                if r is True:
                    continue
                break
            if len(self._timestamps()) >= target_frames:
                break
            remaining = min(deadline, idle) - time.monotonic()
            if remaining <= 0:
                break
            try:
                self._fill(max(0.02, remaining))
            except (socket.timeout, TimeoutError):
                break
            idle = time.monotonic() + idle_timeout
        self.sock.settimeout(self.timeout)
        return len(self._timestamps())

    def get_parameter(self, body=b""):
        headers = {"Session": self.session_id} if self.session_id else {}
        if body:
            headers["Content-Type"] = "text/parameters"
        return self.request("GET_PARAMETER", self.url, headers, body=body)

    def teardown(self):
        try:
            return self.request("TEARDOWN", self.url, {"Session": self.session_id or ""})
        except (OSError, EOFError, RTSPError):
            return None


# ---------------------------------------------------------------------------
# RTP depacketization (single NAL / STAP-A / FU-A)
# ---------------------------------------------------------------------------


def depacketize(rtp_events):
    """Reassemble RTP payloads into per-timestamp access units.

    Returns a list of dicts: {timestamp, marker, nals: [bytes], packet_count}.
    """
    groups = OrderedDict()
    for ev in rtp_events:
        data = ev["data"]
        if len(data) < 12:
            continue
        b0, b1, seq, ts, ssrc = struct.unpack("!BBHII", data[:12])
        if (b0 >> 6) != 2:
            continue
        marker = bool(b1 & 0x80)
        payload = data[12:]
        if not payload:
            continue
        g = groups.setdefault(ts, {"timestamp": ts, "marker": False, "nals": [], "fu": None, "packet_count": 0})
        g["packet_count"] += 1
        if marker:
            g["marker"] = True
        ntype = payload[0] & 0x1F
        if 1 <= ntype <= 23:
            g["nals"].append(bytes(payload))
        elif ntype == 24:  # STAP-A
            i = 1
            while i + 2 <= len(payload):
                size = int.from_bytes(payload[i:i + 2], "big")
                i += 2
                if size <= 0 or i + size > len(payload):
                    break
                g["nals"].append(bytes(payload[i:i + size]))
                i += size
        elif ntype == 28:  # FU-A
            if len(payload) < 3:
                continue
            fu = payload[1]
            start = bool(fu & 0x80)
            end = bool(fu & 0x40)
            orig_type = fu & 0x1F
            if start:
                g["fu"] = bytearray([(payload[0] & 0xE0) | orig_type]) + bytearray(payload[2:])
            elif g["fu"] is not None:
                g["fu"].extend(payload[2:])
            if end and g["fu"] is not None:
                g["nals"].append(bytes(g["fu"]))
                g["fu"] = None
        else:
            # unknown packetization: ignore (would be an error in strict tests)
            g["unknown_type"] = ntype
    return list(groups.values())


class PullResult(dict):
    pass


def pull(host, port, *, path="/live", auth="auto", username=None, password=None, frames=10,
         idle_timeout=1.0, timeout=20.0):
    """Run the full RTSP flow and return a summary dict (also used by tests).

    auth="auto" accepts whatever the server negotiates (none / basic / digest).
    Passing "none", "basic" or "digest" makes the helper assert that this is
    what the server actually used, which is handy in tests.
    """
    c = RTSPTestClient(host, port, path=path, auth=auth, username=username, password=password, timeout=timeout)
    res = PullResult(ok=False, url=c.url)
    try:
        c._setup_flow()
        if auth not in ("auto", "none") and c.auth_scheme_used != auth:
            raise RTSPError(
                "server negotiated auth %r but auth=%r was expected" % (c.auth_scheme_used, auth)
            )
        if auth == "none" and c.auth_scheme_used:
            raise RTSPError(
                "server required %r authentication but auth='none' was requested" % c.auth_scheme_used
            )
        got = c.receive_frames(frames, idle_timeout=idle_timeout, overall_timeout=timeout)
        gp = c.get_parameter()
        if gp.code != 200:
            res["get_parameter_code"] = gp.code
        else:
            res["get_parameter_ok"] = True
        td = c.teardown()
        res["teardown_code"] = td.code if td is not None else None
        res["frames_received"] = got
        res["public"] = c.public
        res["sdp"] = c.sdp
        res["sprop"] = c.sprop
        res["auth_scheme_used"] = c.auth_scheme_used
        res["session_id"] = c.session_id
        res["rtp_info"] = c.rtp_info
        res["protocol"] = c.protocol
        res["methods_seen"] = [m for m, _ in c.responses]
        res["status_codes"] = {m: r.code for m, r in c.responses}

        packets = [ev["data"] for ev in c.rtp_events]
        seqs = [struct.unpack("!H", p[2:4])[0] for p in packets if len(p) >= 12]
        res["rtp_packets"] = len(packets)
        res["seq_first"] = seqs[0] if seqs else None
        res["seq_last"] = seqs[-1] if seqs else None
        gaps = []
        for a, b in zip(seqs, seqs[1:]):
            if (b - a) & 0xFFFF != 1:
                gaps.append([a, b])
        res["seq_gaps"] = gaps
        res["seq_contiguous"] = not gaps
        aus = depacketize(c.rtp_events)
        res["access_units"] = [
            {"timestamp": au["timestamp"], "marker": au["marker"], "packet_count": au["packet_count"],
             "nal_types": [n[0] & 0x1F for n in au["nals"]]}
            for au in aus
        ]
        res["_aus"] = aus
        res["markers"] = sum(1 for au in aus if au["marker"])
        res["missing_markers"] = [i for i, au in enumerate(aus) if not au["marker"]]
        res["sprop_matches"] = None
        res["matched_source"] = None
        res["source_aus"] = None
        res["first_nal_types"] = [au["nal_types"] for au in res["access_units"][:4]]
        res["ok"] = True
    except (OSError, EOFError, RTSPError, socket.timeout) as exc:
        res["error"] = "%s: %s" % (type(exc).__name__, exc)
    finally:
        c.close()
    return res


def compare_with_source(res, source_path):
    """Compare received AUs with source Annex-B AUs; update and return res."""
    aus = res.get("_aus") or []
    got = [au["nals"] for au in aus]
    src_aus, _info = load_h264_annexb(source_path)
    res["source_aus"] = len(src_aus)
    res["source_nal_count"] = sum(len(a) for a in src_aus)
    res["received_nal_count"] = sum(len(a) for a in got)
    n = min(len(got), len(src_aus))
    matched = 0
    first_mismatch = None
    for i in range(n):
        if got[i] == src_aus[i]:
            matched += 1
        elif first_mismatch is None:
            first_mismatch = {"au": i, "expected_types": [x[0] & 0x1F for x in src_aus[i]],
                              "actual_types": [x[0] & 0x1F for x in got[i]],
                              "expected_nals": len(src_aus[i]), "actual_nals": len(got[i])}
    res["matched_aus"] = matched
    res["first_mismatch"] = first_mismatch
    # A partial pull (first N AUs) is a match if every received AU is byte-identical
    # to the corresponding source AU.  "source_complete" additionally requires all.
    res["matched_source"] = (matched == len(got) and first_mismatch is None and len(got) > 0)
    res["source_complete"] = (len(got) == len(src_aus) and matched == len(src_aus))
    # sprop-parameter-sets must equal the SPS/PPS in the source SDP base64
    if res.get("sprop"):
        try:
            sprop_nals = [base64.b64decode(x) for x in res["sprop"]]
            src_sps = next(x for x in src_aus[0] if (x[0] & 0x1F) == 7) if src_aus else None
            src_pps = next(x for x in src_aus[0] if (x[0] & 0x1F) == 8) if src_aus else None
            res["sprop_matches"] = (len(sprop_nals) == 2 and sprop_nals[0] == src_sps and sprop_nals[1] == src_pps)
        except Exception:
            res["sprop_matches"] = False
    return res


def _main(argv=None):
    ap = argparse.ArgumentParser(description="TEST helper: pull RTP from the mock RTSP server and verify reassembly.")
    ap.add_argument("--url", required=True, help="rtsp://host:port/path")
    ap.add_argument("--frames", type=int, default=10)
    ap.add_argument("--auth", choices=["auto", "none", "basic", "digest"], default="auto")
    ap.add_argument("--username", default=None)
    ap.add_argument("--password", default=None)
    ap.add_argument("--source", default=None, help="source .h264 to compare reassembled AUs against")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args(argv)
    m = re.match(r"rtsp://([^/:]+)(?::(\d+))?(/[^\s]*)", args.url)
    if not m:
        print("error: --url must look like rtsp://host:port/live", file=sys.stderr)
        return 2
    host = m.group(1)
    port = int(m.group(2) or 554)
    path = m.group(3) or "/live"
    res = pull(host, port, path=path, auth=args.auth, username=args.username, password=args.password,
               frames=args.frames)
    if args.source and res.get("ok"):
        compare_with_source(res, args.source)
    res.pop("_aus", None)
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2, default=str))
    else:
        print("ok=%s frames=%s packets=%s access_units=%s seq_contiguous=%s auth=%s" % (
            res.get("ok"), res.get("frames_received"), res.get("rtp_packets"), len(res.get("access_units", [])),
            res.get("seq_contiguous"), res.get("auth_scheme_used")))
        if res.get("error"):
            print("error:", res["error"])
        if args.source:
            print("matched_source=%s matched_aus=%s/%s first_mismatch=%s" % (
                res.get("matched_source"), res.get("matched_aus"), res.get("source_aus"), res.get("first_mismatch")))
    return 0 if res.get("ok") and (not args.source or res.get("matched_source")) else 1


if __name__ == "__main__":
    raise SystemExit(_main())
