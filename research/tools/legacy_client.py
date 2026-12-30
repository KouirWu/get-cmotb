"""Pure-Python legacy EZVIZ CS-C6CN-3B2WFR (V5.2.7) port-8000 client.

Combines:
  * legacy seedless RSA login (128-byte challenge, HMAC-MD5(challenge, password)),
  * legacy control frame wrapper (SDK-observed mask seed 183d2dd1cc02 + channel word),
  * 1067 camera_param_config read / 1068 (0x111095) whole-record write with read-back.

Protocol facts were established from this device with its own credentials and the
vendor SDK's own traffic (see evidence/legacy_login_capture*.json, sdk_win_mitm*_frames.jsonl).
"""
from __future__ import annotations
import hashlib, hmac, socket, struct, time
from dataclasses import dataclass

from Crypto.PublicKey import RSA
from Crypto.Cipher import PKCS1_v1_5
from cryptography.hazmat.primitives import serialization

LOGIN_FAMILY = 0x5A000000
LOGIN_HEADER_FIELD_12 = 0x00010000
CTRL_FAMILY = 0x63000000
CMD_GET_CAMERA_PARAM = 0x111096   # NET_DVR_GetDVRConfig 1067 (NET_DVR_CAMERAPARAMCFG)
CMD_SET_CAMERA_PARAM = 0x111095   # NET_DVR_SetDVRConfig 1068 (whole 152-byte record)
LEGACY_PREFIX_TAIL = bytes.fromhex("183d2dd1cc020f00")
LEGACY_CTRL_MASK = bytes.fromhex("183d2dd1cc02")
ADDEND_DELTA = -0x4CD
CAMERA_PARAM_SIZE = 152
DAY_NIGHT_OFFSET = 72
MODE_DAY, MODE_NIGHT, MODE_AUTO, MODE_SCHEDULE = 0, 1, 2, 3

@dataclass
class LoginSession:
    session_id: bytes
    auth_seed: int
    challenge: bytes
    serial: str
    challenge_len: int

class LegacyCameraError(RuntimeError):
    pass

def _ip_word(ip: str) -> bytes:
    return bytes(int(x) for x in ip.split("."))[::-1]

def _build_frame(body: bytes, family: int, field8: int, field12: int) -> bytes:
    return struct.pack(">IIII", 16 + len(body), family, field8, field12) + body

def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        d = sock.recv(n - len(buf))
        if not d:
            raise LegacyCameraError("connection closed before full frame")
        buf += d
    return buf

def _read_frame(sock: socket.socket) -> tuple[tuple[int, int, int, int], bytes]:
    hdr = _recv_exact(sock, 16)
    total, f4, f8, f12 = struct.unpack(">IIII", hdr)
    if total < 16 or total > 8 * 1024 * 1024:
        raise LegacyCameraError(f"invalid frame length {total}")
    body = _recv_exact(sock, total - 16) if total > 16 else b""
    return (total, f4, f8, f12), body

# ---- four-round AES-128 used by the command auth word (same construction as pyEzvizApi) ----
def _make_sbox():
    sbox = [0] * 256; p = 1; q = 1
    while True:
        p = (p ^ ((p << 1) & 0xFF) ^ (0x1B if p & 0x80 else 0)) & 0xFF
        q ^= (q << 1); q ^= (q << 2); q ^= (q << 4); q &= 0xFF
        if q & 0x80: q ^= 0x09
        rot = lambda x, s: ((x << s) | (x >> (8 - s))) & 0xFF
        sbox[p] = (q ^ rot(q, 1) ^ rot(q, 2) ^ rot(q, 3) ^ rot(q, 4) ^ 0x63) & 0xFF
        if p == 1: break
    sbox[0] = 0x63
    return sbox
_SBOX = _make_sbox()
_RCON = [0x01, 0x02, 0x04, 0x08]
_SHIFT = [0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11]

def _xtime(v): return ((v << 1) ^ (0x1B if v & 0x80 else 0)) & 0xFF

def _four_round_aes(block: bytes, key: bytes) -> bytes:
    words = [[key[i], key[i+1], key[i+2], key[i+3]] for i in range(0, 16, 4)]
    while len(words) < 20:
        w = words[-1][:]
        if len(words) % 4 == 0:
            w = [_SBOX[b] for b in (w[1], w[2], w[3], w[0])]
            w[0] ^= _RCON[len(words)//4 - 1]
        prev = words[-4]
        words.append([prev[i] ^ w[i] for i in range(4)])
    rk = [bytes(sum(words[r*4:r*4+4], [])) for r in range(5)]
    s = bytearray(block[i] ^ rk[0][i] for i in range(16))
    for r in range(1, 4):
        s = bytearray(_SBOX[b] for b in s)
        s = bytearray(s[i] for i in _SHIFT)
        out = bytearray(16)
        for c in range(0, 16, 4):
            a = s[c:c+4]; d = [_xtime(x) for x in a]
            out[c] = d[0] ^ a[3] ^ a[2] ^ d[1] ^ a[1]
            out[c+1] = d[1] ^ a[0] ^ a[3] ^ d[2] ^ a[2]
            out[c+2] = d[2] ^ a[1] ^ a[0] ^ d[3] ^ a[3]
            out[c+3] = d[3] ^ a[2] ^ a[1] ^ d[0] ^ a[0]
        s = bytearray(out[i] ^ rk[r][i] for i in range(16))
    s = bytearray(_SBOX[b] for b in s)
    s = bytearray(s[i] for i in _SHIFT)
    return bytes(s[i] ^ rk[4][i] for i in range(16))

def _auth_word(session: LoginSession, command_id: int, channel: int) -> int:
    saved = session.auth_seed
    sid_word = int.from_bytes(session.session_id, "big")
    # legacy mask seed 183d2dd1cc02 interacts with the session word (6 bytes -> 30 bits)
    mask = 0
    for i in range(6):
        mask += LEGACY_CTRL_MASK[i] & ((sid_word >> (5 * i)) & 0xFF)
    input_word = (saved + 2 * command_id + mask) & 0xFFFFFFFF
    t = _four_round_aes(struct.pack("<I", input_word) + b"\x00" * 12, session.challenge[:16])
    folded = int.from_bytes(bytes(t[i] ^ t[i+4] ^ t[i+8] ^ t[i+12] for i in range(4)), "little")
    return (folded + ((sid_word + ADDEND_DELTA) & 0xFFFFFFFF)) & 0xFFFFFFFF

class LegacyEzvizCamera:
    def __init__(self, host: str, local_ip: str, code: str, username: str = "admin", timeout: float = 8.0, port: int = 8000):
        self.host, self.local_ip, self.code, self.username, self.timeout, self.port = host, local_ip, code, username, timeout, port

    def _connect(self) -> socket.socket:
        s = socket.socket(); s.settimeout(self.timeout); s.bind((self.local_ip, 0)); s.connect((self.host, self.port)); return s

    def login(self) -> LoginSession:
        key = RSA.generate(1024)
        der = serialization.load_der_private_key(key.export_key(format="DER"), password=None).public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.PKCS1)
        prefix = bytes.fromhex("05013d4b00000001") + _ip_word(self.local_ip) + LEGACY_PREFIX_TAIL
        uname = self.username.encode().ljust(48, b"\x00")
        with self._connect() as s:
            s.sendall(_build_frame(prefix + uname + der, LOGIN_FAMILY, 0, LOGIN_HEADER_FIELD_12))
            h1, b1 = _read_frame(s)
            if len(b1) != 128:
                raise LegacyCameraError(f"unexpected challenge length {len(b1)}")
            challenge = PKCS1_v1_5.new(key).decrypt(b1, b"").rstrip(b"\x00")
            if not challenge:
                raise LegacyCameraError("RSA challenge decrypt failed")
            primary = hmac.new(challenge, self.username.encode(), hashlib.md5).digest()
            secondary = hmac.new(challenge, self.code.encode(), hashlib.md5).digest()[:16]
            s.sendall(_build_frame(prefix + primary.ljust(32, b"\x00") + secondary, LOGIN_FAMILY, 0, LOGIN_HEADER_FIELD_12))
            h2, b2 = _read_frame(s)
            if len(b2) < 4 or b2[:4] == b"\x00\x00\x00\x00":
                raise LegacyCameraError(f"login rejected (header={h2}, body={b2[:16].hex()})")
            sid = b2[:4]; serial = b2[4:48].split(b"\x00", 1)[0].decode("ascii", "replace")
            return LoginSession(session_id=sid, auth_seed=h2[1], challenge=challenge, serial=serial, challenge_len=len(challenge))

    def _control(self, session: LoginSession, command_id: int, channel: int, payload: bytes, family: int = 0x63000002):
        body = _ip_word(self.local_ip) + session.session_id + LEGACY_CTRL_MASK + struct.pack(">H", channel & 0xFFFF) + payload
        frame = _build_frame(body, family, _auth_word(session, command_id, channel), command_id)
        with self._connect() as s:
            s.sendall(frame)
            hdr, resp = _read_frame(s)
        return hdr, resp

    def read_camera_param(self, channel: int = 1, session: LoginSession | None = None) -> bytes:
        session = session or self.login()
        hdr, body = self._control(session, CMD_GET_CAMERA_PARAM, channel, b"")
        if len(body) < CAMERA_PARAM_SIZE:
            raise LegacyCameraError(f"short camera_param response: header={hdr} body_len={len(body)}")
        declared = int.from_bytes(body[:4], "big")
        if declared != CAMERA_PARAM_SIZE:
            raise LegacyCameraError(f"unexpected declared size {declared}")
        return body[:CAMERA_PARAM_SIZE]

    def write_camera_param(self, payload: bytes, channel: int = 1) -> None:
        if len(payload) != CAMERA_PARAM_SIZE:
            raise LegacyCameraError("camera_param payload must be 152 bytes")
        session = self.login()
        hdr, body = self._control(session, CMD_SET_CAMERA_PARAM, channel, payload)
        if not (hdr[0] == 16 and hdr[1] == 1 and hdr[2] == 1):
            raise LegacyCameraError(f"camera_param write not acknowledged: header={hdr} body={body[:16].hex()}")

    def set_day_night_mode(self, mode: int, verify: bool = True) -> bytes:
        if mode not in (0, 1, 2, 3):
            raise ValueError("mode must be 0 (day), 1 (night), 2 (auto) or 3 (schedule)")
        before = self.read_camera_param()
        payload = bytearray(before)
        if payload[DAY_NIGHT_OFFSET] == mode:
            return bytes(payload)
        payload[DAY_NIGHT_OFFSET] = mode
        self.write_camera_param(bytes(payload))
        after = self.read_camera_param()
        if verify and after != bytes(payload):
            raise LegacyCameraError(f"read-back mismatch: mode={after[DAY_NIGHT_OFFSET]}")
        return after
