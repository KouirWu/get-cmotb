"""Try legacy (seedless, 128-byte challenge) HCNetSDK command-port login.

Protocol (observed on CS-C6CN-3B2WFR V5.2.7):
  frame1: prefix + username(48) + RSA-1024 PKCS#1 pubkey DER
  response1: header(16) + RSA ciphertext(128) -> challenge (32 ASCII hex chars); no 64-byte seed
  frame2: prefix + HMAC-MD5(challenge, username) padded to 32 + HMAC-MD5(challenge, digest)[:16]
"""
import argparse, hashlib, hmac, os, socket, struct, sys, time
from pyezvizapi.streaming.local.hcnetsdk import api as A

HOST = "169.254.31.179"; PORT = 8000; LOCAL_IP = "169.254.31.178"

def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        d = sock.recv(n - len(buf))
        if not d: raise EOFError(f"closed after {len(buf)}/{n}")
        buf += d
    return buf

def read_frame(sock):
    hdr = recv_exact(sock, 16)
    total, f4, f8, f12 = struct.unpack(">IIII", hdr)
    body = recv_exact(sock, total - 16) if total > 16 else b""
    return (total, f4, f8, f12), body

def digest_for(mode, username, password, challenge, seed):
    ub, pb = username.encode(), password.encode()
    if mode == "no-seed":
        return hashlib.sha256(ub + pb).hexdigest().encode()
    if mode == "zero-seed":
        return hashlib.sha256(ub + b"\x00"*64 + pb).hexdigest().encode()
    if mode == "challenge-seed":
        return hashlib.sha256(ub + challenge + pb).hexdigest().encode()
    if mode == "pw-only":
        return hashlib.sha256(pb).hexdigest().encode()
    if mode == "new":
        return hashlib.sha256(ub + seed + pb).hexdigest().encode()
    raise SystemExit("unknown mode")

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", default=os.environ.get("EZVIZ_LEGACY_MODE", "no-seed"))
    ap.add_argument("--username", default="admin")
    args = ap.parse_args()
    code = os.environ["EZVIZ_VERIFY_CODE"]

    s = socket.socket(); s.settimeout(8); s.bind((LOCAL_IP, 0)); s.connect((HOST, PORT))
    key = A.hcnetsdk_command_port_rsa_key()
    der = A.hcnetsdk_command_port_public_key_der(key)
    s.sendall(A.hcnetsdk_command_port_login_request_frame(der, username=args.username, local_ip=LOCAL_IP))
    h1, b1 = read_frame(s)
    print("resp1 header", h1, "body", len(b1), "bytes")
    assert len(b1) == 128, f"unexpected challenge length {len(b1)}"
    chal = A.PKCS1_v1_5.new(key).decrypt(b1, b"").rstrip(b"\x00")
    print("challenge_len", len(chal), "ascii_hex", all(c in b"0123456789abcdefABCDEF" for c in chal))

    seed = b""
    digest = digest_for(args.mode, args.username, code, chal, seed)
    primary = hmac.new(chal, args.username.encode(), hashlib.md5).digest()
    secondary = hmac.new(chal, digest, hashlib.md5).digest()[:16]
    prefix = A._hcnetsdk_command_port_login_prefix(LOCAL_IP)
    body = prefix + primary.ljust(32, b"\x00") + secondary
    frame = A.build_hcnetsdk_tcp_frame(body, field_4=A.HCNETSDK_COMMAND_PORT_LOGIN_FAMILY, field_12=A.HCNETSDK_COMMAND_PORT_LOGIN_HEADER_FIELD_12)
    s.sendall(frame)
    h2, b2 = read_frame(s)
    s.close()
    print("mode", args.mode, "resp2 header", h2, "body_len", len(b2))
    print("resp2 body hex", b2[:64].hex())
    sid = struct.unpack(">I", b2[:4])[0] if len(b2) >= 4 else None
    print("session_id", sid, "SUCCESS" if sid else "FAILED")
    if sid:
        serial = b2[4:48].split(b"\x00", 1)[0].decode("ascii", "replace")
        print("auth_seed", h2[1], "serial", serial, "challenge", chal.decode())
        with open(os.path.join(os.path.dirname(__file__), "..", "evidence", "legacy_login_ok.json"), "w") as f:
            import json; json.dump({"header": [h2[0],h2[1],h2[2],h2[3]], "serial": serial, "challenge": chal.decode(), "time": time.strftime("%Y-%m-%d %H:%M:%S")}, f, indent=2)

if __name__ == "__main__":
    main()
