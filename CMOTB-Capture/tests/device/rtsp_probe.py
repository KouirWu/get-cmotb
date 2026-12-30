#!/usr/bin/env python3
"""Read-only RTSP-over-TCP diagnostic for one explicitly authorized camera.

This is a *transport and authentication* smoke test, not a substitute for the
Android app's recording/quality pipeline.  It performs only:

    OPTIONS -> DESCRIBE (authenticated if credentials are supplied)
            -> optional SETUP/PLAY (interleaved TCP) -> TEARDOWN

It never changes camera settings and never writes a password to its output.
Credentials are read interactively (default), from the environment, or from
``--password-env``.  Do not put a real password on the command line: command
lines may be saved in shell history or process listings.

Example (Windows PowerShell):

    $env:CMOTB_RTSP_USER = "admin"
    $env:CMOTB_RTSP_PASSWORD = "<local device password>"
    python tests\\device\\rtsp_probe.py --host 169.254.31.179 --port 554 `
        --path /h264_stream --port-limit 554 --sample-seconds 3 `
        --json-out evidence\\rtsp-probe.json
    Remove-Item Env:CMOTB_RTSP_PASSWORD
"""

from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import json
import os
import re
import secrets
import socket
import sys
import time
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple


USER_AGENT = "CMOTB-Capture-RTSP-Probe/1.0"
MAX_HEADER_BYTES = 128 * 1024


class ProbeError(Exception):
    pass


def split_head(data: bytes) -> Tuple[Dict[str, str], bytes]:
    """Return (case-insensitive single-value header map, remaining bytes)."""
    marker = data.find(b"\r\n\r\n")
    if marker < 0:
        raise ProbeError("incomplete RTSP response header")
    raw = data[:marker].decode("iso-8859-1", "replace")
    lines = raw.split("\r\n")
    headers: Dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            key, value = line.split(":", 1)
            key = key.strip().lower()
            value = value.strip()
            # A 401 may carry separate Digest and Basic challenges. Keep all
            # values for WWW-Authenticate instead of silently keeping only one.
            if key == "www-authenticate" and key in headers:
                headers[key] = headers[key] + "\n" + value
            else:
                headers[key] = value
    headers["__status_line__"] = lines[0].strip()
    return headers, data[marker + 4 :]


def read_head(sock: socket.socket, timeout: float) -> Tuple[Dict[str, str], bytes]:
    sock.settimeout(timeout)
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = sock.recv(4096)
        if not chunk:
            raise ProbeError("connection closed before complete response header")
        data += chunk
        if len(data) > MAX_HEADER_BYTES:
            raise ProbeError("response header exceeded safety limit")
    return split_head(data)


def status_code(headers: Dict[str, str]) -> int:
    line = headers.get("__status_line__", "")
    match = re.match(r"RTSP/\d\.\d\s+(\d{3})", line)
    return int(match.group(1)) if match else 0


def parse_challenges(values: List[str]) -> List[Dict[str, str]]:
    challenges: List[Dict[str, str]] = []
    for value in values:
        scheme_match = re.match(r"\s*(Digest|Basic)\b", value, re.I)
        if not scheme_match:
            continue
        scheme = scheme_match.group(1).lower()
        item: Dict[str, str] = {"scheme": scheme}
        rest = value[scheme_match.end() :].strip()
        if scheme == "digest":
            for match in re.finditer(
                r'([A-Za-z0-9_-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^,\s]+))', rest
            ):
                item[match.group(1).lower()] = (
                    match.group(2) if match.group(2) is not None else match.group(3)
                )
        challenges.append(item)
    return challenges


def md5_hex(value: str) -> str:
    return hashlib.md5(value.encode("utf-8")).hexdigest()


def make_auth_header(
    challenges: List[Dict[str, str]],
    username: str,
    password: str,
    method: str,
    uri: str,
    nc: int = 1,
) -> Optional[str]:
    """Build a Digest (preferred) or Basic Authorization value."""
    digest = next((c for c in challenges if c.get("scheme") == "digest"), None)
    if digest is not None:
        realm = digest.get("realm", "")
        nonce = digest.get("nonce", "")
        algorithm = digest.get("algorithm", "MD5").upper()
        if algorithm not in ("MD5", "MD5-SESS"):
            # MD5-sess without a saved cnonce is not implemented; let caller know.
            raise ProbeError("unsupported digest algorithm: " + algorithm)
        qop_choices = [q.strip().lower() for q in digest.get("qop", "").split(",") if q.strip()]
        opaque = digest.get("opaque")
        cnonce = secrets.token_hex(8)
        ha1 = md5_hex(f"{username}:{realm}:{password}")
        if algorithm == "MD5-SESS":
            ha1 = md5_hex(f"{ha1}:{nonce}:{cnonce}")
        ha2 = md5_hex(f"{method}:{uri}")
        fields = [
            f'username="{username}"',
            f'realm="{realm}"',
            f'nonce="{nonce}"',
            f'uri="{uri}"',
            f"algorithm={algorithm}",
        ]
        if "auth" in qop_choices:
            nc_str = f"{nc:08x}"
            response = md5_hex(f"{ha1}:{nonce}:{nc_str}:{cnonce}:auth:{ha2}")
            fields += [
                f"qop=auth",
                f"nc={nc_str}",
                f'cnonce="{cnonce}"',
                f'response="{response}"',
            ]
        else:
            response = md5_hex(f"{ha1}:{nonce}:{ha2}")
            fields.append(f'response="{response}"')
        if opaque is not None:
            fields.append(f'opaque="{opaque}"')
        return "Digest " + ", ".join(fields)
    if any(c.get("scheme") == "basic" for c in challenges):
        token = base64.b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
        return "Basic " + token
    return None


@dataclass
class Session:
    sock: socket.socket
    host: str
    port: int
    base_url: str
    timeout: float
    username: str = ""
    password: str = ""
    cseq: int = 0
    session_id: str = ""
    challenges: List[Dict[str, str]] = field(default_factory=list)
    nc: int = 0
    events: List[dict] = field(default_factory=list)
    pending: bytes = b""

    def authorization_for(self, method: str, uri: str) -> str:
        """Build per-request Digest/Basic credentials.

        Digest covers the HTTP method and the request URI, so an Authorization
        value built for DESCRIBE is NOT valid for SETUP (different URI) or
        PLAY.  It also uses a fresh nonce-count for each request when qop=auth.
        """
        if not self.challenges or not self.username:
            return ""
        self.nc += 1
        return (
            make_auth_header(
                self.challenges, self.username, self.password, method, uri, self.nc
            )
            or ""
        )

    def _adopt_challenge(self, head: Dict[str, str]) -> bool:
        values = [
            item
            for item in head.get("www-authenticate", "").split("\n")
            if item.strip()
        ]
        fresh = parse_challenges(values)
        if not fresh:
            return False
        self.challenges = fresh
        return True

    def request(
        self,
        method: str,
        uri: str,
        extra: Optional[Dict[str, str]] = None,
        with_auth: bool = True,
    ) -> Tuple[int, Dict[str, str], bytes]:
        status = 0
        head: Dict[str, str] = {}
        # A 401 may be a stale-nonce challenge; retry exactly once after
        # adopting the fresh challenge. Never loop or guess credentials.
        for attempt in (0, 1):
            self.cseq += 1
            headers = {
                "CSeq": str(self.cseq),
                "User-Agent": USER_AGENT,
            }
            if extra:
                headers.update(extra)
            if self.session_id and method not in ("SETUP",):
                headers["Session"] = self.session_id
            if with_auth:
                authorization = self.authorization_for(method, uri)
                if authorization:
                    headers["Authorization"] = authorization
            text = f"{method} {uri} RTSP/1.0\r\n" + "".join(
                f"{key}: {value}\r\n" for key, value in headers.items()
            ) + "\r\n"
            self.sock.sendall(text.encode("iso-8859-1"))
            head, self.pending = read_head(self.sock, self.timeout)
            status = status_code(head)
            if (
                status == 401
                and with_auth
                and attempt == 0
                and self._adopt_challenge(head)
            ):
                # Drop a possible 401 body so it cannot be mistaken for SDP.
                try:
                    length = int(head.get("content-length", "0") or 0)
                except ValueError:
                    length = 0
                while len(self.pending) < length:
                    chunk = self.sock.recv(4096)
                    if not chunk:
                        break
                    self.pending += chunk
                self.pending = self.pending[length:] if length else self.pending
                continue
            break
        return status, head, self.pending

    def describe(self, username: str, password: str) -> Tuple[int, Dict[str, str], bytes]:
        status, head, rest = self.request(
            "DESCRIBE",
            self.base_url,
            {"Accept": "application/sdp"},
            with_auth=False,
        )
        if status == 401 and username:
            if not self._adopt_challenge(head):
                raise ProbeError(
                    "401 response had no parseable WWW-Authenticate challenge"
                )
            status, head, rest = self.request(
                "DESCRIBE", self.base_url, {"Accept": "application/sdp"}
            )
        return status, head, rest


def summarize_sdp(sdp: str) -> dict:
    result: dict = {"media": [], "session_control": None}
    current: Optional[dict] = None
    for raw_line in sdp.splitlines():
        line = raw_line.strip()
        if line.startswith("m="):
            parts = line[2:].split()
            current = {
                "type": parts[0] if parts else "",
                "port": parts[1] if len(parts) > 1 else "",
                "protocol": parts[2] if len(parts) > 2 else "",
                "payload_types": parts[3:] if len(parts) > 3 else [],
                "control": None,
                "rtpmap": {},
                "fmtp": {},
            }
            result["media"].append(current)
        elif line.startswith("a=control:"):
            value = line[len("a=control:") :].strip()
            if current is None:
                result["session_control"] = value
            else:
                current["control"] = value
        elif line.startswith("a=rtpmap:") and current is not None:
            value = line[len("a=rtpmap:") :].strip()
            if " " in value:
                pt, encoding = value.split(" ", 1)
                current["rtpmap"][pt] = encoding
        elif line.startswith("a=fmtp:") and current is not None:
            value = line[len("a=fmtp:") :].strip()
            match = re.match(r"(\d+)\s+(.*)", value)
            if match:
                current["fmtp"][match.group(1)] = match.group(2)
        elif line.startswith("a=range:"):
            result.setdefault("range", []).append(line[len("a=range:") :].strip())
    return result


def combine_uri(base: str, control: Optional[str]) -> str:
    if not control or control == "*":
        return base
    if control.lower().startswith("rtsp://"):
        return control
    if control.startswith("/"):
        # base is rtsp://host:port/path
        match = re.match(r"(rtsp://[^/]+)", base)
        return (match.group(1) if match else base) + control
    return base.rsplit("/", 1)[0] + "/" + control


def read_interleaved(
    sock: socket.socket, pending: bytes, sample_seconds: float, timeout: float
) -> dict:
    """Count interleaved RTP packets for a short, read-only sample window."""
    start = time.monotonic()
    deadline = start + max(0.1, sample_seconds)
    buf = pending
    rtp_packets = 0
    rtp_bytes = 0
    rtcp_packets = 0
    errors = 0
    payload_types: Dict[str, int] = {}
    first_rtp_at: Optional[float] = None
    last_rtp_at: Optional[float] = None
    while time.monotonic() < deadline:
        # consume complete interleaved frames from buffer
        while True:
            if len(buf) < 4:
                break
            if buf[0:1] != b"$":
                # Unexpected data: drop up to next '$' to recover frame boundary.
                idx = buf.find(b"$", 1)
                buf = buf[idx:] if idx >= 0 else b""
                if len(buf) < 4:
                    break
                continue
            channel = buf[1]
            length = int.from_bytes(buf[2:4], "big")
            if len(buf) < 4 + length:
                break
            packet, buf = buf[4 : 4 + length], buf[4 + length :]
            if channel == 0 and length >= 12 and (packet[0] >> 6) == 2:
                rtp_packets += 1
                rtp_bytes += length
                now = time.monotonic()
                first_rtp_at = first_rtp_at or now
                last_rtp_at = now
                pt = packet[1] & 0x7F
                key = str(pt)
                payload_types[key] = payload_types.get(key, 0) + 1
            elif channel == 1:
                rtcp_packets += 1
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        sock.settimeout(min(timeout, remaining))
        try:
            chunk = sock.recv(65536)
        except socket.timeout:
            break
        if not chunk:
            break
        buf += chunk
    return {
        "rtp_packets": rtp_packets,
        "rtp_bytes": rtp_bytes,
        "rtcp_packets": rtcp_packets,
        "rtp_payload_types": payload_types,
        "first_rtp_after_play_s": (
            round(first_rtp_at - start, 3) if first_rtp_at is not None else None
        ),
        "last_rtp_after_play_s": (
            round(last_rtp_at - start, 3) if last_rtp_at is not None else None
        ),
        "errors": errors,
    }


def probe(args: argparse.Namespace) -> dict:
    started = time.time()
    report: dict = {
        "tool": USER_AGENT,
        "scope": "read-only RTSP-over-TCP transport and auth probe",
        "host": args.host,
        "port": args.port,
        "path": args.path,
        "authenticated": False,
        "steps": [],
        "success": False,
    }
    username = args.user or os.environ.get("CMOTB_RTSP_USER", "")
    password = ""
    if args.password_env:
        password = os.environ.get(args.password_env, "")
    elif "CMOTB_RTSP_PASSWORD" in os.environ:
        password = os.environ["CMOTB_RTSP_PASSWORD"]
    elif username and not args.no_prompt:
        password = getpass.getpass("Camera local password: ")
    if username and not password:
        raise ProbeError("username supplied but password is empty")

    base_url = f"rtsp://{args.host}:{args.port}{args.path}"
    sock = socket.create_connection((args.host, args.port), timeout=args.timeout)
    sock.settimeout(args.timeout)
    session = Session(
        sock,
        args.host,
        args.port,
        base_url,
        args.timeout,
        username=username,
        password=password,
    )
    try:
        report["steps"].append({"step": "tcp_connect", "ok": True})
        status, head, _ = session.request(
            "OPTIONS", base_url, with_auth=False
        )
        report["options_status"] = status
        report["public_methods"] = head.get("public")
        report["steps"].append(
            {"step": "options", "status": status, "public": head.get("public")}
        )
        if status not in (200, 401):
            report["steps"].append({"step": "options", "ok": False})
        if status == 401 and username:
            # OPTIONS may itself require auth; retry once with a challenge.
            if session._adopt_challenge(head):
                status, head, _ = session.request("OPTIONS", base_url)
                report["options_status_after_auth"] = status

        status, head, rest = session.describe(username, password)
        report["describe_status"] = status
        report["authenticated"] = status == 200
        report["steps"].append(
            {"step": "describe", "status": status, "authenticated": status == 200}
        )
        if status != 200:
            report["error"] = (
                "authentication required or failed"
                if status == 401
                else f"DESCRIBE returned HTTP {status}"
            )
        else:
            sdp = rest.decode("utf-8", "replace")
            report["sdp"] = summarize_sdp(sdp)
            report["server"] = head.get("server")
            if args.sample_seconds > 0:
                video_tracks = [m for m in report["sdp"]["media"] if m["type"] == "video"]
                if not video_tracks:
                    report["error"] = "SDP has no video track"
                else:
                    track = video_tracks[0]
                    track_url = combine_uri(
                        base_url, track.get("control") or report["sdp"].get("session_control")
                    )
                    status, head, rest = session.request(
                        "SETUP",
                        track_url,
                        {"Transport": "RTP/AVP/TCP;unicast;interleaved=0-1"},
                    )
                    report["setup_status"] = status
                    report["steps"].append({"step": "setup", "status": status})
                    if status == 200:
                        session.session_id = (
                            head.get("session", "").split(";", 1)[0].strip()
                        )
                        status, head, rest = session.request(
                            "PLAY", base_url, {"Range": "npt=0.000-"}
                        )
                        report["play_status"] = status
                        report["steps"].append({"step": "play", "status": status})
                        if status == 200:
                            report["rtp_sample"] = read_interleaved(
                                sock, rest, args.sample_seconds, args.timeout
                            )
                            session.pending = b""
                            session.cseq += 1
                            teardown = (
                                f"TEARDOWN {base_url} RTSP/1.0\r\n"
                                f"CSeq: {session.cseq}\r\n"
                                f"User-Agent: {USER_AGENT}\r\n"
                                f"Session: {session.session_id}\r\n\r\n"
                            )
                            teardown_authorization = session.authorization_for(
                                "TEARDOWN", base_url
                            )
                            if teardown_authorization:
                                teardown = teardown.replace(
                                    "\r\n\r\n",
                                    f"\r\nAuthorization: {teardown_authorization}\r\n\r\n",
                                )
                            try:
                                sock.sendall(teardown.encode("iso-8859-1"))
                                # RTP may still be in flight; find the RTSP
                                # response after any remaining '$' frames.
                                tail = b""
                                until = time.monotonic() + min(args.timeout, 2.0)
                                while time.monotonic() < until:
                                    chunk = sock.recv(65536)
                                    if not chunk:
                                        break
                                    tail += chunk
                                    if b"RTSP/" in tail:
                                        idx = tail.find(b"RTSP/")
                                        head_t, _ = split_head(tail[idx:])
                                        report["teardown_status"] = status_code(head_t)
                                        break
                                if "teardown_status" not in report:
                                    report["teardown_status"] = None
                            except (OSError, ProbeError) as error:
                                report["teardown_status"] = None
                                report["teardown_warning"] = str(error)
                        report["success"] = status == 200
                    else:
                        report["error"] = f"SETUP returned HTTP {status}"
            else:
                report["success"] = True
    finally:
        try:
            sock.close()
        except OSError:
            pass
    report["elapsed_s"] = round(time.time() - started, 3)
    report["finished_at_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    if args.json_out:
        out = os.path.abspath(args.json_out)
        with open(out, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
    return report


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--host", required=True, help="camera IPv4/hostname")
    parser.add_argument("--port", type=int, default=554)
    parser.add_argument("--path", default="/h264_stream")
    parser.add_argument("--user", default="", help="RTSP user (or env CMOTB_RTSP_USER)")
    parser.add_argument(
        "--password-env",
        default="",
        help="name of env var holding password; otherwise CMOTB_RTSP_PASSWORD is used",
    )
    parser.add_argument("--no-prompt", action="store_true")
    parser.add_argument("--timeout", type=float, default=5.0)
    parser.add_argument(
        "--sample-seconds",
        type=float,
        default=0,
        help="0 = no SETUP/PLAY; >0 = collect interleaved RTP for this many seconds (max 10)",
    )
    parser.add_argument("--json-out", default="")
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    args.sample_seconds = min(max(args.sample_seconds, 0.0), 10.0)
    if args.timeout <= 0:
        parser.error("--timeout must be positive")
    try:
        report = probe(args)
    except (ProbeError, OSError, socket.timeout) as error:
        print(
            json.dumps(
                {
                    "success": False,
                    "error": str(error),
                    "error_type": type(error).__name__,
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return 1
    # Report intentionally excludes any credential material and request headers.
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report.get("success") else 1


if __name__ == "__main__":
    sys.exit(main())
