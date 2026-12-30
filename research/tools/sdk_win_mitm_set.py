"""MITM the SDK's RSA login through the proxy to learn the legacy challenge proof (own device, own credentials).

For login connections only:
  client frame1 (pubkey Ksdk) -> replace with our pubkey Kours -> camera
  camera resp1 = RSA_Kours(challenge) -> decrypt with Kours -> re-encrypt with Ksdk -> client
  client frame2 (proof) -> log, forward to camera
  camera resp2 -> log, forward to client
"""
import ctypes, os, socket, struct, threading, time, json
from ctypes import wintypes
from Crypto.PublicKey import RSA
from Crypto.Cipher import PKCS1_v1_5

SDK_DIR = r"C:/RGBT/sdk-win64"
CAM = ("169.254.31.179", 8000)
PROXY_IP = "169.254.31.178"; PROXY_PORT = 8000
CODE = os.environ["EZVIZ_VERIFY_CODE"]
EVID = os.path.join(os.path.dirname(__file__), "..", "evidence")

our_key = RSA.generate(1024)
from cryptography.hazmat.primitives import serialization
our_der = serialization.load_der_private_key(our_key.export_key(format="DER"), password=None).public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.PKCS1)
assert len(our_der) == 140
records = []; lock = threading.Lock(); stop_evt = threading.Event(); srv = None

def rec(conn, direction, data, note=""):
    with lock:
        records.append({"conn": conn, "dir": direction, "t": round(time.time(), 4), "len": len(data), "hex": data.hex(), "note": note})

def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        d = sock.recv(n - len(buf))
        if not d: raise EOFError("closed")
        buf += d
    return buf

def read_frame(sock):
    hdr = recv_exact(sock, 16)
    total = struct.unpack(">I", hdr[:4])[0]
    body = recv_exact(sock, total - 16) if total > 16 else b""
    return hdr, body

def pump(src, dst, conn, direction):
    try:
        while True:
            d = src.recv(65536)
            if not d: break
            dst.sendall(d); rec(conn, direction, d)
    except OSError:
        pass
    finally:
        try: dst.shutdown(socket.SHUT_WR)
        except OSError: pass

def handle_login(client, up, conn):
    hdr, body = read_frame(client)
    assert len(body) > 68, len(body)
    prefix_username = body[:68]
    sdk_der = body[68:]
    sdk_pub = RSA.import_key(sdk_der)
    rec(conn, "c2s", hdr + body, "login_frame1")
    new_frame = hdr + prefix_username + our_der
    up.sendall(new_frame)
    rhdr, rbody = read_frame(up)
    assert len(rbody) == 128, len(rbody)
    cipher_ours = PKCS1_v1_5.new(our_key)
    challenge = cipher_ours.decrypt(rbody, b"__FAIL__")
    assert challenge != b"__FAIL__"
    rec(conn, "camera_resp1", rhdr + rbody, "rsa_challenge_for_our_key")
    reenc = PKCS1_v1_5.new(sdk_pub).encrypt(challenge)
    assert len(reenc) == 128
    client.sendall(rhdr + reenc)
    rec(conn, "s2c", rhdr + reenc, "rsa_challenge_reencrypted_for_sdk")
    # frame2 proof
    f2hdr, f2body = read_frame(client)
    rec(conn, "c2s", f2hdr + f2body, "login_frame2_proof")
    with open(os.path.join(EVID, "legacy_login_capture3.json"), "w") as f:
        json.dump({"challenge_ascii_hex": challenge.decode("ascii", "replace"), "challenge_hex": challenge.hex(),
                   "frame1_body_prefix": prefix_username.hex(), "frame2_header": [struct.unpack(">I", f2hdr[i:i+4])[0] for i in range(0,16,4)],
                   "frame2_body_hex": f2body.hex(), "time": time.strftime("%Y-%m-%d %H:%M:%S")}, f, indent=2)
    up.sendall(f2hdr + f2body)
    r2hdr, r2body = read_frame(up)
    rec(conn, "s2c", r2hdr + r2body, "login_resp2")
    client.sendall(r2hdr + r2body)
    # rest of conn normal
    pump(client, up, conn, "c2s"); pump(up, client, conn, "s2c")

def proxy_loop():
    global srv
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((PROXY_IP, PROXY_PORT)); srv.listen(16); srv.settimeout(0.5)
    cid = 0
    while not stop_evt.is_set():
        try: client, _ = srv.accept()
        except socket.timeout: continue
        except OSError: break
        cid += 1
        up = socket.socket(); up.settimeout(10); up.connect(CAM)
        def first(c=client, u=up, id=cid):
            try:
                data = c.recv(65536)
                if not data: return
                fam = struct.unpack(">I", data[4:8])[0] if len(data) >= 8 else 0
                if len(data) == 224 and fam == 0x5A000000:
                    # need full first frame buffered with possible remainder
                    buf = data
                    if len(buf) < 224:
                        buf += recv_exact(c, 224 - len(buf))
                    _ = buf  # already read; reconstruct stream
                    # we consumed exact 224; handle via a wrapper socket
                    pass
            except Exception:
                pass
        # simpler: peek then dispatch
        c = client
        try:
            c.settimeout(8)
            head = c.recv(8, socket.MSG_PEEK)
            fam = struct.unpack(">I", head[4:8])[0] if len(head) >= 8 else 0
            total = struct.unpack(">I", head[:4])[0] if len(head) >= 4 else 0
            if fam == 0x5A000000 and total == 224:
                threading.Thread(target=handle_login, args=(c, up, cid), daemon=True).start()
            else:
                threading.Thread(target=pump, args=(c, up, cid, "c2s"), daemon=True).start()
                threading.Thread(target=pump, args=(up, c, cid, "s2c"), daemon=True).start()
        except Exception as e:
            print("first failed", e)

class NET_DVR_DEVICEINFO_V30(ctypes.Structure):
    _fields_ = [("data", ctypes.c_byte * 256)]

def main():
    os.chdir(SDK_DIR); os.add_dll_directory(SDK_DIR)
    dll = ctypes.WinDLL(os.path.join(SDK_DIR, "HCNetSDK.dll"))
    dll.NET_DVR_GetLastError.restype = wintypes.DWORD
    dll.NET_DVR_Login_V30.argtypes = [ctypes.c_char_p, wintypes.WORD, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_void_p]
    dll.NET_DVR_Login_V30.restype = wintypes.LONG
    dll.NET_DVR_Logout.argtypes = [wintypes.LONG]; dll.NET_DVR_Logout.restype = wintypes.BOOL
    dll.NET_DVR_GetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
    dll.NET_DVR_GetDVRConfig.restype = wintypes.BOOL
    threading.Thread(target=proxy_loop, daemon=True).start(); time.sleep(0.3)
    assert dll.NET_DVR_Init(), dll.NET_DVR_GetLastError()
    dll.NET_DVR_SetConnectTime(4000, 1)
    info = NET_DVR_DEVICEINFO_V30()
    uid = dll.NET_DVR_Login_V30(PROXY_IP.encode(), PROXY_PORT, b"admin", CODE.encode(), ctypes.byref(info))
    print("login uid", uid, "err", dll.NET_DVR_GetLastError())
    if uid >= 0:
        dll.NET_DVR_GetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
        dll.NET_DVR_SetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD]
        dll.NET_DVR_SetDVRConfig.restype = wintypes.BOOL
        buf = ctypes.create_string_buffer(512); struct.pack_into("<I", buf, 0, 512); got = wintypes.DWORD(0)
        ok = dll.NET_DVR_GetDVRConfig(uid, 1067, -1, buf, 512, ctypes.byref(got))
        raw = buf.raw[:got.value]
        print("1067 ok", ok, "got", got.value, "dn", raw[72] if len(raw)>72 else None, "raw[:8]", raw[:8].hex())
        open(os.path.join(EVID,"sdk_win_cfg_1067_roundtrip.bin"),"wb").write(raw)
        # build native struct: dwSize=152 LE + copy remaining wire bytes (byte fields at same offsets)
        native = bytearray(raw); struct.pack_into("<I", native, 0, 152)
        ok = dll.NET_DVR_SetDVRConfig(uid, 1068, -1, bytes(native), 152)
        print("1068 no-op set ok", ok, "err", dll.NET_DVR_GetLastError())
        buf2 = ctypes.create_string_buffer(512); struct.pack_into("<I", buf2, 0, 512); got2 = wintypes.DWORD(0)
        ok2 = dll.NET_DVR_GetDVRConfig(uid, 1067, -1, buf2, 512, ctypes.byref(got2))
        print("1067 after ok", ok2, "got", got2.value, "dn", buf2.raw[72] if got2.value>72 else None, "equal", buf2.raw[:got2.value]==raw)
        dll.NET_DVR_Logout(uid)
    dll.NET_DVR_Cleanup(); time.sleep(0.3); stop_evt.set()
    with open(os.path.join(EVID, "sdk_win_mitm3_frames.jsonl"), "w") as f:
        for r in records: f.write(json.dumps(r) + "\n")

if __name__ == "__main__":
    main()
