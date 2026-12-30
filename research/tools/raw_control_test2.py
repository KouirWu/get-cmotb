import os, sys, socket, struct, time, json
sys.path.insert(0, os.path.dirname(__file__))
import ezviz_legacy_patch; ezviz_legacy_patch.apply_legacy_patch()
from pyezvizapi.streaming.local.hcnetsdk import api as A
from pyezvizapi.streaming.local.hcnetsdk.protocol_types.framing import build_hcnetsdk_tcp_frame

CODE=os.environ["EZVIZ_VERIFY_CODE"]; LOCAL_IP="169.254.31.178"; HOST="169.254.31.179"
MASK=bytes.fromhex("183d2dd1cc02")

def login():
    ep = A.HcNetSdkLanEndpoint(serial="CS-C6CN-3B2WFR0120190222CCCHC69634868", host=HOST, command_port=8000)
    c = A.HcNetSdkCommandPortClient(ep, timeout=8)
    s = c.login(password=CODE, username="admin", local_ip=LOCAL_IP)
    c.close(); return s

def send_recv(frame):
    s = socket.socket(); s.settimeout(6); s.bind((LOCAL_IP,0)); s.connect((HOST,8000)); s.sendall(frame)
    buf=b""
    try:
        while True:
            d=s.recv(4096)
            if not d: break
            buf+=d
            if len(buf)>=16 and len(buf)>=struct.unpack(">I",buf[:4])[0]: break
    except socket.timeout: pass
    s.close()
    if len(buf)>=16: return struct.unpack(">IIII",buf[:16]), buf[16:]
    return None, buf

sess = login()
sid = sess.session_id; seed = sess.auth_seed
print("login ok sid", sid.hex(), "seed", hex(seed), "chal", sess.challenge.decode())
cmd = 0x111096; family = 0x63000002
addend = (int.from_bytes(sid, "big") - 0x4ce) & 0xffffffff
aw = A.hcnetsdk_command_port_auth_word(session_id=sid, auth_seed=seed, command_id=cmd, key=sess.challenge, addend=addend, mask_seed=MASK)
body = A._hcnetsdk_command_port_local_ip_word(LOCAL_IP) + sid + bytes.fromhex("183d2dd1cc020001")
frame = build_hcnetsdk_tcp_frame(body, field_4=family, field_8=aw, field_12=cmd)
print("req", frame.hex())
h, b = send_recv(frame)
print("resp", h, "body_len", len(b), b[:32].hex())
if len(b) == 152:
    print("day_night@72 =", b[72], "declared_size", struct.unpack_from("<I", b, 0)[0])
    open(os.path.join(os.path.dirname(__file__), "..", "evidence", "pure_py_1067_legacy.bin"), "wb").write(b)
