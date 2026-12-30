"""Runtime compatibility patch for legacy EZVIZ firmware (e.g. CS-C6CN-3B2WFR V5.2.7).

pyEzvizApi 3.1.0 expects the newer port-8000 login response: 128-byte RSA challenge +
64-byte password seed. This camera returns only the 128-byte RSA challenge, whose
plaintext is the 32 ASCII hex chars of the challenge. The proof formula captured from
the vendor SDK (and verified against our own device/credentials) is:
  primary   = HMAC_MD5(challenge_ascii, username)
  secondary = HMAC_MD5(challenge_ascii, password)[:16]
Only the login handshake differs; all post-login control frames are unchanged.
"""
import hashlib, hmac, time
from pyezvizapi.streaming.local.hcnetsdk import api as A

LEGACY_LOGINS = []
LEGACY_PREFIX_TAIL = bytes.fromhex("183d2dd1cc020f00")  # observed client fields (same in frame1/frame2)

def _legacy_prefix(local_ip: str) -> bytes:
    return A.HCNETSDK_COMMAND_PORT_LOGIN_SEED_PREFIX + A._hcnetsdk_command_port_local_ip_word(local_ip) + LEGACY_PREFIX_TAIL

def legacy_login(self, *, password, username="admin", local_ip=None, rsa_key=None,
                 max_frame_bytes=None, deadline=None, monotonic=time.monotonic):
    if deadline is not None and rsa_key is None:
        raise A.PyEzvizError("Deadline-aware HCNetSDK command-port login requires a pre-generated rsa_key")
    sock = self.connect(
        timeout=A._remaining_timeout(deadline, monotonic) if deadline is not None else getattr(self, "timeout", None),
        deadline_limited=deadline is not None, deadline=deadline, monotonic=monotonic,
    )
    if local_ip is None:
        local_ip = str(sock.getsockname()[0])
    key = rsa_key if rsa_key is not None else A.hcnetsdk_command_port_rsa_key()
    # frame 1 uses the SDK-observed prefix for consistency with legacy firmware
    body1 = _legacy_prefix(local_ip) + A._hcnetsdk_command_port_username(username) + A.hcnetsdk_command_port_public_key_der(key)
    f1 = A.build_hcnetsdk_tcp_frame(body1, field_4=A.HCNETSDK_COMMAND_PORT_LOGIN_FAMILY, field_12=A.HCNETSDK_COMMAND_PORT_LOGIN_HEADER_FIELD_12)
    self.send_command_frame(f1, deadline=deadline, monotonic=monotonic)
    first_response = self.read_tcp_frame(max_frame_bytes=max_frame_bytes, deadline=deadline, monotonic=monotonic)
    body = first_response.body
    if len(body) >= 192:
        ch = A.decode_hcnetsdk_command_port_login_challenge(first_response, key)
        proof = A.hcnetsdk_command_port_login_proof_frame(username=username, password=password,
                challenge=ch.challenge, password_seed=ch.password_seed, local_ip=local_ip)
        challenge, seed = ch.challenge, ch.password_seed
        mode = "modern-seeded"
    elif len(body) == 128:
        challenge = A.PKCS1_v1_5.new(key).decrypt(body[:128], b"").rstrip(b"\x00")
        if not challenge:
            raise A.PyEzvizError("HCNetSDK legacy RSA challenge decrypt failed")
        pb = password if isinstance(password, bytes) else password.encode()
        primary = hmac.new(challenge, username.encode(), hashlib.md5).digest()
        secondary = hmac.new(challenge, pb, hashlib.md5).digest()[:16]
        body2 = _legacy_prefix(local_ip) + primary.ljust(32, b"\x00") + secondary
        proof = A.build_hcnetsdk_tcp_frame(body2, field_4=A.HCNETSDK_COMMAND_PORT_LOGIN_FAMILY, field_12=A.HCNETSDK_COMMAND_PORT_LOGIN_HEADER_FIELD_12)
        seed = b""
        mode = "legacy-seedless"
    else:
        raise A.PyEzvizError(f"Unexpected HCNetSDK login challenge length {len(body)}")
    self.send_command_frame(proof, deadline=deadline, monotonic=monotonic)
    second_response = self.read_tcp_frame(max_frame_bytes=max_frame_bytes, deadline=deadline, monotonic=monotonic)
    session = A.parse_hcnetsdk_command_port_login_session(first_response, second_response, challenge=challenge, password_seed=seed)
    LEGACY_LOGINS.append({"time": time.strftime("%Y-%m-%d %H:%M:%S"), "mode": mode, "challenge_len": len(challenge),
                          "session_ok": bool(session.session_id.strip(b"\x00")), "serial": session.serial})
    return session

_APPLIED = False
def apply_legacy_patch():
    global _APPLIED
    if not _APPLIED:
        A.HcNetSdkCommandPortClient.login = legacy_login
        _APPLIED = True
