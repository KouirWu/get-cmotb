"""Read-only LAN diagnostics for an operator-specified EZVIZ camera."""

import argparse
import base64
import errno
import getpass
import hashlib
import http.client
import ipaddress
import json
import os
import re
import secrets
import socket
import ssl
import sys
import time
import warnings
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit, urlunsplit
from urllib.request import (
    HTTPDigestAuthHandler,
    HTTPPasswordMgrWithDefaultRealm,
    HTTPRedirectHandler,
    ProxyHandler,
    Request,
    build_opener,
)
from xml.sax.saxutils import escape

PORTS = (80, 443, 554, 8000, 8899)
SOAP = "http://www.w3.org/2003/05/soap-envelope"
DEVICE = "http://www.onvif.org/ver10/device/wsdl"
MEDIA = "http://www.onvif.org/ver10/media/wsdl"
IMAGING = "http://www.onvif.org/ver20/imaging/wsdl"
SCHEMA = "http://www.onvif.org/ver10/schema"
WSSE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd"
WSU = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd"
WSSE_PROFILE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0"
WSSE_MESSAGE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0"
MAX_XML_BYTES = 1024 * 1024


def local_name(tag):
    return tag.rsplit("}", 1)[-1]


def value(node, name):
    if node is None:
        return None
    return next((item.text for item in node.iter() if local_name(item.tag) == name), None)


def tcp_status(host, port, timeout):
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return "open"
    except OSError as error:
        if isinstance(error, TimeoutError):
            return "timed_out"
        if error.errno in (errno.ECONNREFUSED, 10061):
            return "refused"
        if error.errno in (errno.EACCES, errno.EPERM, 10013):
            return "access_denied"
        return f"network_error_{error.errno}"


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class CameraProbe:
    def __init__(self, host, timeout, credentials=None):
        self.host = host
        self.timeout = timeout
        self.credentials = credentials
        self.clock_offset = timedelta()
        self.results = {
            "camera_ip": host,
            "model_from_label": "CS-C6CN-3B2WFR",
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "credential_supplied": credentials is not None,
            "checks": [],
            "rtsp": [],
        }

    def safe_url(self, url, schemes):
        try:
            parts = urlsplit(url)
            if parts.scheme not in schemes or parts.hostname != self.host:
                return None
            port = parts.port
        except ValueError:
            return None
        authority = self.host if port is None else f"{self.host}:{port}"
        return urlunsplit((parts.scheme, authority, parts.path, parts.query, ""))

    def request_xml(self, url, check, body=None, headers=None, digest=False):
        entry = {"check": check, "port": urlsplit(url).port or (443 if url.startswith("https:") else 80)}
        self.results["checks"].append(entry)
        handlers = [ProxyHandler({}), NoRedirects()]
        if self.credentials and digest:
            passwords = HTTPPasswordMgrWithDefaultRealm()
            passwords.add_password(None, url, *self.credentials)
            handlers.append(HTTPDigestAuthHandler(passwords))
        opener = build_opener(*handlers)
        try:
            with opener.open(Request(url, data=body, headers=headers or {}), timeout=self.timeout) as response:
                entry["http_status"] = response.status
                payload = response.read(MAX_XML_BYTES + 1)
        except HTTPError as error:
            with error:
                entry["http_status"] = error.code
                challenge = error.headers.get_all("WWW-Authenticate", [])
                schemes = re.findall(r"(?:^|,\s*)(Digest|Basic|Bearer|Negotiate|NTLM)\b", ", ".join(challenge), re.I)
                if schemes:
                    entry["advertised_auth"] = sorted({scheme.lower() for scheme in schemes})
                if body is None or error.code not in (400, 401, 500):
                    entry["status"] = "http_error"
                    return None
                try:
                    payload = error.read(MAX_XML_BYTES + 1)
                except (OSError, http.client.HTTPException):
                    entry["status"] = "http_error"
                    return None
        except (OSError, ValueError) as error:
            reason = error.reason if isinstance(error, URLError) else error
            entry["status"] = "tls_verification_failed" if isinstance(reason, ssl.SSLCertVerificationError) else type(reason).__name__
            return None
        except http.client.HTTPException as error:
            entry["status"] = type(error).__name__
            return None
        if len(payload) > MAX_XML_BYTES:
            entry["status"] = "response_too_large"
            return None
        try:
            root = ET.fromstring(payload)
        except ET.ParseError:
            entry["status"] = "not_xml"
            return None
        entry["status"] = "xml_received"
        return root

    def username_token(self):
        username, password = self.credentials
        nonce = secrets.token_bytes(16)
        created = (datetime.now(timezone.utc) + self.clock_offset).strftime("%Y-%m-%dT%H:%M:%SZ")
        digest = base64.b64encode(hashlib.sha1(nonce + created.encode() + password.encode()).digest()).decode()
        return (
            f'<s:Header><wsse:Security xmlns:wsse="{WSSE}" xmlns:wsu="{WSU}">'
            f'<wsse:UsernameToken><wsse:Username>{escape(username)}</wsse:Username>'
            f'<wsse:Password Type="{WSSE_PROFILE}#PasswordDigest">{digest}</wsse:Password>'
            f'<wsse:Nonce EncodingType="{WSSE_MESSAGE}#Base64Binary">{base64.b64encode(nonce).decode()}</wsse:Nonce>'
            f'<wsu:Created>{created}</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>'
        )

    def onvif(self, url, namespace, operation, content="", authenticated=True):
        modes = ("anonymous", "digest", "username_token") if self.credentials and authenticated else ("anonymous",)
        digest_advertised = False
        for mode in modes:
            if mode == "digest" and not digest_advertised:
                continue
            header = self.username_token() if mode == "username_token" else ""
            envelope = (
                f'<s:Envelope xmlns:s="{SOAP}" xmlns:m="{namespace}" xmlns:tt="{SCHEMA}">'
                f'{header}<s:Body><m:{operation}>{content}</m:{operation}></s:Body></s:Envelope>'
            )
            response = self.request_xml(
                url, f"ONVIF {operation}", envelope.encode(),
                {"Content-Type": f'application/soap+xml; charset=utf-8; action="{namespace}/{operation}"'},
                digest=mode == "digest" or (mode == "username_token" and digest_advertised),
            )
            entry = self.results["checks"][-1]
            entry["auth_attempt"] = mode
            digest_advertised = digest_advertised or "digest" in entry.get("advertised_auth", [])
            if response is not None:
                result = response.find(f"{{{SOAP}}}Body/{{{namespace}}}{operation}Response")
                if result is not None:
                    entry["status"] = "onvif_response"
                    return result
                fault = response.find(f"{{{SOAP}}}Body/{{{SOAP}}}Fault")
                entry["status"] = "soap_fault" if fault is not None else "unexpected_xml"
                fault_codes = [item.text or "" for item in fault.iter(f"{{{SOAP}}}Value")] if fault is not None else []
                auth_fault = any(code.rsplit(":", 1)[-1] in ("NotAuthorized", "FailedAuthentication") for code in fault_codes)
                if not auth_fault and entry.get("http_status") != 401:
                    return None
            elif entry.get("http_status") != 401:
                return None
        return None

    def onvif_clock(self, url):
        response = self.onvif(url, DEVICE, "GetSystemDateAndTime", authenticated=False)
        utc = response.find(f".//{{{SCHEMA}}}UTCDateTime") if response is not None else None
        if utc is None:
            return
        try:
            camera_time = datetime(*(int(value(utc, name)) for name in (
                "Year", "Month", "Day", "Hour", "Minute", "Second",
            )), tzinfo=timezone.utc)
        except (ValueError, TypeError):
            return
        self.clock_offset = camera_time - datetime.now(timezone.utc)

    def probe_onvif(self, origins):
        self.results["onvif"] = {"responded": False, "imaging": [], "profiles": []}
        info = self.results["onvif"]
        for origin in origins:
            url = f"{origin}/onvif/device_service"
            if self.credentials:
                self.onvif_clock(url)
            services = self.onvif(url, DEVICE, "GetServices", "<m:IncludeCapability>false</m:IncludeCapability>")
            device = self.onvif(url, DEVICE, "GetDeviceInformation")
            capabilities = self.onvif(url, DEVICE, "GetCapabilities", "<m:Category>All</m:Category>")
            if all(response is None for response in (services, device, capabilities)):
                continue
            info["responded"] = True
            info["identity"] = {key: value(device, key) for key in ("Manufacturer", "Model", "FirmwareVersion")}
            addresses = {}
            if services is not None:
                addresses.update({value(service, "Namespace"): value(service, "XAddr") for service in services})
            info["media2_advertised"] = "http://www.onvif.org/ver20/media/wsdl" in addresses
            if capabilities is not None:
                for key, namespace in (("Imaging", IMAGING), ("Media", MEDIA)):
                    element = capabilities.find(f".//{{{SCHEMA}}}{key}")
                    addresses.setdefault(namespace, value(element, "XAddr"))
            info["media_v1_advertised"] = bool(addresses.get(MEDIA))
            info["imaging_advertised"] = bool(addresses.get(IMAGING))
            media_url = self.safe_url(addresses.get(MEDIA) or "", ("http", "https"))
            imaging_url = self.safe_url(addresses.get(IMAGING) or "", ("http", "https"))
            if media_url:
                return self.probe_media(media_url, imaging_url, info)
            break
        return {}

    def probe_media(self, media_url, imaging_url, info):
        profile_response = self.onvif(media_url, MEDIA, "GetProfiles")
        sources = self.onvif(media_url, MEDIA, "GetVideoSources")
        tokens = {item.get("token") for item in sources} - {None} if sources is not None else set()
        rtsp = {}
        for profile in profile_response if profile_response is not None else ():
            if local_name(profile.tag) != "Profiles" or not profile.get("token"):
                continue
            token = profile.get("token")
            source = value(profile, "SourceToken")
            if source:
                tokens.add(source)
            encoder = profile.find(f"{{{SCHEMA}}}VideoEncoderConfiguration")
            profile_info = {key: value(encoder, key) for key in ("Encoding", "Width", "Height", "FrameRateLimit")}
            profile_info["name"] = value(profile, "Name")
            setup = (
                '<m:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport>'
                '<tt:Protocol>RTSP</tt:Protocol></tt:Transport></m:StreamSetup>'
                f'<m:ProfileToken>{escape(token)}</m:ProfileToken>'
            )
            uri = value(self.onvif(media_url, MEDIA, "GetStreamUri", setup), "Uri")
            candidate = self.safe_url(uri or "", ("rtsp",))
            profile_info["rtsp_uri_on_target"] = candidate is not None
            info["profiles"].append(profile_info)
            if candidate:
                rtsp.setdefault(candidate, []).append(len(info["profiles"]))
        if imaging_url:
            for index, token in enumerate(sorted(tokens), 1):
                request = f"<m:VideoSourceToken>{escape(token)}</m:VideoSourceToken>"
                settings = self.onvif(imaging_url, IMAGING, "GetImagingSettings", request)
                options = self.onvif(imaging_url, IMAGING, "GetOptions", request)
                modes = [mode.text for mode in options.iter(f"{{{SCHEMA}}}IrCutFilterModes")] if options is not None else []
                info["imaging"].append({
                    "source_index": index,
                    "current_ir_cut_filter": value(settings, "IrCutFilter"),
                    "advertised_ir_cut_filter_modes": modes,
                })
        return rtsp

    def probe_isapi(self, origins):
        for origin in origins:
            response = self.request_xml(f"{origin}/ISAPI/System/deviceInfo", "ISAPI deviceInfo", digest=True)
            if response is None or local_name(response.tag) != "DeviceInfo":
                continue
            result = {"identity": {key: value(response, key) for key in ("model", "firmwareVersion")}}
            self.results["isapi"] = result
            self.request_xml(f"{origin}/ISAPI/System/capabilities", "ISAPI system capabilities", digest=True)
            streams = self.request_xml(f"{origin}/ISAPI/Streaming/channels", "ISAPI streaming channels", digest=True)
            result["streams"] = [
                {name: value(item, name) for name in ("id", "channelName", "videoCodecType", "videoResolutionWidth", "videoResolutionHeight", "maxFrameRate")}
                for item in streams if local_name(item.tag) == "StreamingChannel"
            ] if streams is not None else []
            for suffix, field in (("capabilities", "image_capabilities"), ("IrcutFilter", "ir_cut_filter")):
                response = self.request_xml(f"{origin}/ISAPI/Image/channels/1/{suffix}", f"ISAPI {suffix}", digest=True)
                result[field] = None if response is None else local_name(response.tag)
                if suffix == "IrcutFilter" and result[field] != "ResponseStatus":
                    result["ir_cut_mode"] = value(response, "IrcutFilterType")
            return

    def run(self, seconds):
        ports = {str(port): tcp_status(self.host, port, self.timeout) for port in PORTS}
        self.results["tcp_ports"] = ports
        origins = [f"{scheme}://{self.host}:{port}" for port, scheme in (
            (80, "http"), (443, "https"), (8000, "http"), (8899, "http"),
        ) if ports[str(port)] == "open"]
        candidates = self.probe_onvif(origins)
        self.probe_isapi(origins)
        for url, profiles in candidates.items():
            self.results["rtsp"].append({"onvif_profile_indexes": profiles, **self.probe_stream(url, seconds)})
        if ports["554"] == "open" and not any(item["status"] == "video_decoded" for item in self.results["rtsp"]):
            url = f"rtsp://{self.host}:554/h264_stream"
            if url not in candidates:
                self.results["rtsp"].append({"candidate": "EZVIZ /h264_stream", **self.probe_stream(url, seconds)})
        self.results["completed_at_utc"] = datetime.now(timezone.utc).isoformat()
        return self.results

    def probe_stream(self, url, seconds):
        try:
            import av
        except ImportError:
            return {"status": "pyav_unavailable"}
        av.logging.set_level(av.logging.PANIC)
        if self.credentials:
            parts = urlsplit(url)
            username, password = (quote(item, safe="") for item in self.credentials)
            url = urlunsplit(parts._replace(netloc=f"{username}:{password}@{parts.netloc}"))
        try:
            with av.open(url, timeout=(self.timeout, self.timeout), options={"rtsp_transport": "tcp"}) as container:
                video = next(iter(container.streams.video), None)
                if video is None:
                    return {"status": "no_video_stream"}
                data = sample_video(container, video, seconds, av.error.InvalidDataError)
        except (av.FFmpegError, OSError, ValueError) as error:
            # FFmpeg exceptions can embed the connection URL and its credentials.
            return {"status": "rtsp_error", "error_type": type(error).__name__, "error_number": getattr(error, "errno", None)}
        return data


def sample_video(container, video, seconds, decode_error):
    ctx = video.codec_context
    data = {
        "codec": ctx.name,
        "resolution": [ctx.width, ctx.height],
        "declared_fps": float(video.average_rate) if video.average_rate else None,
        "decoded_frames": 0,
        "decode_errors": 0,
        "pts_missing": 0,
        "pts_nonincreasing": 0,
    }
    first = previous = None
    start = time.monotonic()
    for packet in container.demux(video):
        try:
            frames = packet.decode()
        except decode_error:
            data["decode_errors"] += 1
            frames = ()
        for frame in frames:
            data["decoded_frames"] += 1
            data["resolution"] = [frame.width, frame.height]
            if frame.pts is None or frame.time_base is None:
                data["pts_missing"] += 1
                continue
            current = frame.pts * frame.time_base
            if first is None:
                first = current
            if previous is not None and current <= previous:
                data["pts_nonincreasing"] += 1
            previous = current
        if time.monotonic() - start >= seconds:
            break
    data["sample_wall_seconds"] = round(time.monotonic() - start, 3)
    data["status"] = "video_decoded" if data["decoded_frames"] else "no_decoded_frames"
    if first is not None and previous > first and not (data["pts_nonincreasing"] or data["pts_missing"]):
        data["sample_pts_fps"] = round(float((data["decoded_frames"] - 1) / (previous - first)), 3)
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("camera_ip", type=ipaddress.IPv4Address, help="one authorized camera's LAN IPv4 address")
    auth = parser.add_mutually_exclusive_group()
    auth.add_argument("--prompt-auth", action="store_true", help="read credentials interactively without echoing the password")
    auth.add_argument("--env-auth", action="store_true", help="read EZVIZ_CAMERA_USER and EZVIZ_CAMERA_PASSWORD")
    parser.add_argument("--timeout", type=int, choices=range(1, 11), default=3, metavar="1-10")
    parser.add_argument("--sample-seconds", type=int, choices=range(1, 21), default=6, metavar="1-20")
    parser.add_argument("--output", type=Path, help="also save a JSON diagnostic report to this path")
    args = parser.parse_args()

    ip = args.camera_ip
    if not ip.is_private or ip.is_loopback or ip.is_unspecified or ip.is_reserved:
        parser.error("supply the camera's private LAN IPv4 address")
    credentials = None
    if args.prompt_auth:
        username = input("Camera local username: ").strip()
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            try:
                password = getpass.getpass("Camera local password or verification code: ")
            except getpass.GetPassWarning:
                parser.error("secure input is unavailable; use a local interactive PowerShell window")
        credentials = (username, password)
    if args.env_auth:
        credentials = (os.environ.get("EZVIZ_CAMERA_USER"), os.environ.get("EZVIZ_CAMERA_PASSWORD"))
    if credentials and not all(credentials):
        parser.error("both camera username and password must be supplied")

    report = CameraProbe(str(ip), args.timeout, credentials).run(args.sample_seconds)
    output = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output + "\n", encoding="utf-8")
    print(output)
    return 2 if all(state != "open" for state in report["tcp_ports"].values()) else 0


if __name__ == "__main__":
    sys.exit(main())
