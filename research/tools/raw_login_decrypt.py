import socket, time, struct, hashlib
from pyezvizapi.streaming.local.hcnetsdk import api as A
from pyezvizapi.streaming.local.hcnetsdk.authentication import decode_hcnetsdk_command_port_login_challenge
from pyezvizapi.streaming.local.hcnetsdk.protocol_types.framing import HcNetSdkTcpFrame, HcNetSdkTcpFrameHeader

s = socket.socket(); s.settimeout(6); s.bind(("169.254.31.178", 0)); s.connect(("169.254.31.179", 8000))
key = A.hcnetsdk_command_port_rsa_key()
der = A.hcnetsdk_command_port_public_key_der(key)
s.sendall(A.hcnetsdk_command_port_login_request_frame(der, username="admin", local_ip="169.254.31.178"))
buf=b""
while len(buf)<144:
    d=s.recv(4096)
    if not d: break
    buf+=d
s.close()
print("len", len(buf))
hdr = struct.unpack(">I", buf[:4])[0]
f4 = struct.unpack("<I", buf[4:8])[0]; f8 = struct.unpack("<I", buf[8:12])[0]; f12 = struct.unpack("<I", buf[12:16])[0]
print("total(BE)",hdr,"f4(LE) 0x%08x"%f4,"f8(LE) 0x%08x"%f8,"f12(LE) 0x%08x"%f12)
body=buf[16:]
chal = A.PKCS1_v1_5.new(key).decrypt(body[:128], b"sentinel")
print("rsa decrypt ok?", chal is not b"sentinel", "len", len(chal) if isinstance(chal,(bytes,bytearray)) else None)
print("challenge hex", bytes(chal).hex())
try:
    print("ascii", bytes(chal).decode("ascii","replace"))
except Exception as e: print(e)
