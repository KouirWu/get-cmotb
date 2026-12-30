"""Probe NET_DVR_LOGO_OVERLAYCFG (3234/3235) via the official Win64 HCNetSDK.

Network path: SDK -> 127.0.0.1:8000 (framing proxy, patches declared client IP to
the phone IP) -> 127.0.0.1:18000 (adb relay) -> phone adb shell nc -> camera:8000.
Logs every frame so the wire command id for 3234/3235 can be read from the trace.
"""
import ctypes, os, socket, struct, sys, threading, time, json
from ctypes import wintypes

SDK_DIR = r"C:/RGBT/sdk-win64"
ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
RELAY_PORT = 18000
PROXY_PORT = 8000
CODE = os.environ["EZVIZ_VERIFY_CODE"]
PHONE_IP_BYTES = bytes(int(x) for x in PHONE_IP.split("."))[::-1]
EVID = os.path.join(os.path.dirname(__file__), "..", "evidence", "osd")
os.makedirs(EVID, exist_ok=True)
records = []
lock = threading.Lock()

# ---------- low level relays ----------
def raw_pump(src, dst):
    try:
        while True:
            d = src.recv(65536) if hasattr(src, "recv") else os.read(src.fileno(), 65536)
            if not d:
                break
            if hasattr(dst, "write"):
                dst.write(d); dst.flush()
            else:
                dst.sendall(d)
    except Exception:
        pass
    finally:
        try: dst.close()
        except Exception: pass

def adb_relay():
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", RELAY_PORT)); srv.listen(16)
    while True:
        c, _ = srv.accept()
        proc = subprocess_popen(f"nc {CAM_IP} 8000")
        threading.Thread(target=raw_pump, args=(c, proc.stdin), daemon=True).start()
        threading.Thread(target=raw_pump, args=(proc.stdout, c), daemon=True).start()

import subprocess
def subprocess_popen(remote_cmd):
    return subprocess.Popen([ADB, "-s", SERIAL, "shell", remote_cmd],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)

CID = 0
def sdk_proxy():
    """Parse frames from the SDK, patch the declared client IP, forward to relay."""
    global CID
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", PROXY_PORT)); srv.listen(16)
    while True:
        client, _ = srv.accept()
        CID += 1
        cid = CID
        up = socket.socket(); up.settimeout(8); up.connect(("127.0.0.1", RELAY_PORT))
        def c2p():
            buf = b""
            try:
                while True:
                    d = client.recv(65536)
                    if not d: break
                    buf += d
                    # parse complete frames in buf; forward patched frames
                    while len(buf) >= 16:
                        total, f4, f8, f12 = struct.unpack_from(">IIII", buf, 0)
                        if total < 16 or total > 8 * 1024 * 1024:
                            # not frame-aligned: forward raw
                            up.sendall(buf); buf = b""; break
                        if len(buf) < total:
                            break
                        frame = bytearray(buf[:total]); buf = buf[total:]
                        orig = bytes(frame)
                        if f4 == 0x5A000000 and total > 28:
                            frame[16 + 8:16 + 12] = PHONE_IP_BYTES
                        elif f4 in (0x63000002, 0x63000000) and total > 20:
                            frame[16:20] = PHONE_IP_BYTES
                        with lock:
                            records.append({"conn": cid, "dir": "c2s", "t": round(time.time(), 4), "len": total,
                                            "orig_hex": orig.hex(), "sent_hex": bytes(frame).hex()})
                        up.sendall(frame)
                if buf:
                    up.sendall(buf)
            except Exception as e:
                with lock: records.append({"conn": cid, "dir": "c2s_err", "err": repr(e)})
            finally:
                try: up.shutdown(socket.SHUT_WR)
                except Exception: pass
        def p2c():
            try:
                while True:
                    d = up.recv(65536)
                    if not d: break
                    with lock:
                        records.append({"conn": cid, "dir": "s2c", "t": round(time.time(), 4), "len": len(d), "hex": d.hex()})
                    client.sendall(d)
            except Exception as e:
                with lock: records.append({"conn": cid, "dir": "s2c_err", "err": repr(e)})
            finally:
                try: client.close()
                except Exception: pass
        threading.Thread(target=c2p, daemon=True).start()
        threading.Thread(target=p2c, daemon=True).start()

# ---------- SDK ----------
class NET_DVR_DEVICEINFO_V30(ctypes.Structure):
    _fields_ = [("sSerialNumber", ctypes.c_byte * 48), ("byAlarmInPortNum", ctypes.c_byte), ("byAlarmOutPortNum", ctypes.c_byte),
                ("byDiskNum", ctypes.c_byte), ("byDVRType", ctypes.c_byte), ("byChanNum", ctypes.c_byte), ("byStartChan", ctypes.c_byte),
                ("byAudioChanNum", ctypes.c_byte), ("byIPChanNum", ctypes.c_byte), ("byZeroChanNum", ctypes.c_byte),
                ("byMainProto", ctypes.c_byte), ("bySubProto", ctypes.c_byte), ("bySupport", ctypes.c_byte), ("bySupport1", ctypes.c_byte),
                ("bySupport2", ctypes.c_byte), ("wDevType", ctypes.c_ushort), ("bySupport3", ctypes.c_byte), ("byMultiStreamProto", ctypes.c_byte),
                ("byStartDChan", ctypes.c_byte), ("byStartDTalkChan", ctypes.c_byte), ("byHighDChanNum", ctypes.c_byte),
                ("bySupport4", ctypes.c_byte), ("byLanguageType", ctypes.c_byte), ("byVoiceInChanNum", ctypes.c_byte),
                ("byStartVoiceInChanNo", ctypes.c_byte), ("bySupport5", ctypes.c_byte), ("bySupport6", ctypes.c_byte),
                ("byMirrorChanNum", ctypes.c_byte), ("wStartMirrorChanNo", ctypes.c_ushort), ("bySupport7", ctypes.c_byte),
                ("byRes2", ctypes.c_byte), ("byRes2x", ctypes.c_byte * 61)]

def main():
    threading.Thread(target=adb_relay, daemon=True).start()
    threading.Thread(target=sdk_proxy, daemon=True).start()
    time.sleep(0.5)
    os.chdir(SDK_DIR); os.add_dll_directory(SDK_DIR)
    dll = ctypes.WinDLL(os.path.join(SDK_DIR, "HCNetSDK.dll"))
    dll.NET_DVR_Init.restype = wintypes.BOOL
    dll.NET_DVR_GetLastError.restype = wintypes.DWORD
    dll.NET_DVR_SetConnectTime.argtypes = [wintypes.DWORD, wintypes.DWORD]; dll.NET_DVR_SetConnectTime.restype = wintypes.BOOL
    dll.NET_DVR_Login_V30.argtypes = [ctypes.c_char_p, wintypes.WORD, ctypes.c_char_p, ctypes.c_char_p, ctypes.POINTER(NET_DVR_DEVICEINFO_V30)]
    dll.NET_DVR_Login_V30.restype = wintypes.LONG
    dll.NET_DVR_GetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
    dll.NET_DVR_GetDVRConfig.restype = wintypes.BOOL
    dll.NET_DVR_SetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD]
    dll.NET_DVR_SetDVRConfig.restype = wintypes.BOOL
    dll.NET_DVR_Logout.argtypes = [wintypes.LONG]; dll.NET_DVR_Logout.restype = wintypes.BOOL
    dll.NET_DVR_Cleanup.restype = wintypes.BOOL

    if not dll.NET_DVR_Init():
        print("sdk init failed", dll.NET_DVR_GetLastError()); return
    dll.NET_DVR_SetConnectTime(5000, 1)
    uid = -1
    for attempt in range(1, 5):
        info = NET_DVR_DEVICEINFO_V30()
        uid = dll.NET_DVR_Login_V30(b"127.0.0.1", PROXY_PORT, b"admin", CODE.encode(), ctypes.byref(info))
        if uid >= 0:
            serial = bytes(info.sSerialNumber).split(b"\x00", 1)[0].decode("ascii", "replace")
            print("login ok uid=", uid, "serial_len=", len(serial), "chan=", info.byChanNum)
            break
        print(f"login attempt {attempt} failed err={dll.NET_DVR_GetLastError()}")
        time.sleep(3)
    if uid < 0:
        dll.NET_DVR_Cleanup(); return

    buf = ctypes.create_string_buffer(256)
    struct.pack_into("<I", buf, 0, 256)
    got = wintypes.DWORD(0)
    ok = dll.NET_DVR_GetDVRConfig(uid, 3234, 1, buf, 256, ctypes.byref(got))
    err = dll.NET_DVR_GetLastError()
    raw = buf.raw[:got.value]
    print(f"GetDVRConfig 3234: ok={ok} err={err} got={got.value} raw={raw.hex()}")
    if ok and len(raw) >= 8:
        print("  declared_size=", struct.unpack_from("<I", raw, 0)[0], "byEnable=", raw[4])
    open(os.path.join(EVID, "sdk_logo_3234_read.bin"), "wb").write(raw)

    action = sys.argv[1] if len(sys.argv) > 1 else "read"
    if action in ("off", "on") and ok and len(raw) >= 36:
        want = 1 if action == "on" else 0
        wbuf = bytearray(raw[:36])
        wbuf[4] = want
        w = ctypes.create_string_buffer(bytes(wbuf), 36)
        okw = dll.NET_DVR_SetDVRConfig(uid, 3235, 1, w, 36)
        errw = dll.NET_DVR_GetLastError()
        print(f"SetDVRConfig 3235 byEnable={want}: ok={okw} err={errw}")
        time.sleep(0.6)
        rbuf = ctypes.create_string_buffer(256); struct.pack_into("<I", rbuf, 0, 256)
        got2 = wintypes.DWORD(0)
        ok2 = dll.NET_DVR_GetDVRConfig(uid, 3234, 1, rbuf, 256, ctypes.byref(got2))
        raw2 = rbuf.raw[:got2.value]
        print(f"readback 3234: ok={ok2} got={got2.value} raw={raw2.hex()}")
        if ok2 and len(raw2) >= 36:
            print("  byEnable=", raw2[4], " equal_to_written=", raw2[:36] == bytes(wbuf))
        open(os.path.join(EVID, f"sdk_logo_3234_readback_{action}.bin"), "wb").write(raw2)

    dll.NET_DVR_Logout(uid)
    dll.NET_DVR_Cleanup()
    time.sleep(0.4)
    with open(os.path.join(EVID, "sdk_logo_trace.jsonl"), "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r) + "\n")
    print("records:", len(records))
    for r in records:
        if r["dir"] == "c2s":
            h = bytes.fromhex(r["orig_hex"])
            total, f4, f8, f12 = struct.unpack_from(">IIII", h, 0)
            print(f"  c2s conn={r['conn']} total={total} family={f4:#x} field12={f12:#x} body_len={total-16}")

if __name__ == "__main__":
    main()
