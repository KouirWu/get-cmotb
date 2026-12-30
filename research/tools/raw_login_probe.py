import socket, time, sys
from pyezvizapi.streaming.local.hcnetsdk import api as A

s = socket.socket(); s.settimeout(6)
s.bind(("169.254.31.178", 0))
s.connect(("169.254.31.179", 8000))
key = A.hcnetsdk_command_port_rsa_key()
der = A.hcnetsdk_command_port_public_key_der(key)
frame = A.hcnetsdk_command_port_login_request_frame(der, username="admin", local_ip="169.254.31.178")
print("key bits", key.size_in_bits(), "der len", len(der), "req len", len(frame))
print("req hex", frame[:48].hex())
s.sendall(frame)
buf = b""
t0 = time.time()
try:
    while len(buf) < 4096:
        d = s.recv(4096)
        if not d: break
        buf += d
        if time.time() - t0 > 2.5: break
except socket.timeout:
    pass
print("received", len(buf), "bytes in %.2fs" % (time.time()-t0))
print(buf[:64].hex())
if len(buf) >= 16:
    import struct
    total, f4, f8, f12 = struct.unpack("<IIII", buf[:16])
    print("hdr total=%d f4=0x%08x f8=0x%08x f12=0x%08x" % (total, f4, f8, f12))
    print("body", buf[16:].hex()[:300])
s.close()
