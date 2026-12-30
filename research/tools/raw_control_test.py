import os, sys, socket, struct, time
sys.path.insert(0, os.path.dirname(__file__))
import ezviz_legacy_patch; ezviz_legacy_patch.apply_legacy_patch()
from pyezvizapi.streaming.local.hcnetsdk import api as A
from pyezvizapi.streaming.local.hcnetsdk.protocol_types.framing import build_hcnetsdk_tcp_frame

CODE=os.environ["EZVIZ_VERIFY_CODE"]; LOCAL_IP="169.254.31.178"; HOST="169.254.31.179"
def login():
    ep = A.HcNetSdkLanEndpoint(serial="CS-C6CN-3B2WFR0120190222CCCHC69634868", host=HOST, command_port=8000)
    c = A.HcNetSdkCommandPortClient(ep, timeout=8)
    s = c.login(password=CODE, username="admin", local_ip=LOCAL_IP)
    c.close()
    return s

def send_recv(frame):
    s = socket.socket(); s.settimeout(6); s.bind((LOCAL_IP,0)); s.connect((HOST,8000)); s.sendall(frame)
    buf=b""
    try:
        while len(buf) < 2000:
            d=s.recv(4096)
            if not d: break
            buf+=d
            if len(buf)>=16 and len(buf)>=struct.unpack(">I",buf[:4])[0]: break
    except socket.timeout: pass
    s.close()
    if len(buf)>=16:
        h=struct.unpack(">IIII",buf[:16]); return h, buf[16:]
    return None, buf

def legacy_control_body(sess, extra8):
    return A._hcnetsdk_command_port_local_ip_word(LOCAL_IP) + sess.session_id + extra8

for label, extra8 in [("zeros", b"\x00"*8), ("sdk8", bytes.fromhex("183d2dd1cc020001"))]:
    sess = login()
    print(f"--- {label}: login ok sid={sess.session_id.hex()} seed={sess.auth_seed:#x} chal={sess.challenge[:16]!r} serial={sess.serial[:20]}")
    body = legacy_control_body(sess, extra8)
    cmd = 0x111096
    aw = A.hcnetsdk_command_port_auth_word(session_id=sess.session_id, auth_seed=sess.auth_seed, command_id=cmd, key=sess.challenge)
    frame = build_hcnetsdk_tcp_frame(body, field_4=0x63000000, field_8=aw, field_12=cmd)
    print("req", frame.hex())
    h, b = send_recv(frame)
    print("resp hdr", h, "body_len", len(b), "body[:32]", b[:32].hex())
    if h is None: print("raw", b.hex())
