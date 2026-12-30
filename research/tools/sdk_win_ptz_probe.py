"""Probe PTZ via official Win64 HCNetSDK through phone relay + frame capture proxy.

Tests LEFT->RIGHT and UP->DOWN with bounded start/stop and captures phone preview
screenshots before/during/after each axis so real motor movement is verified.
"""
import ctypes, os, socket, struct, subprocess, sys, threading, time, json
from ctypes import wintypes

SDK_DIR = r"C:/RGBT/sdk-win64"
ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
RELAY_PORT = 18093
PROXY_PORT = 8000
CODE = os.environ["EZVIZ_VERIFY_CODE"]
PHONE_IP_BYTES = bytes(int(x) for x in PHONE_IP.split("."))[::-1]
EVID = os.path.join(os.path.dirname(__file__), "..", "evidence", "ptz")
os.makedirs(EVID, exist_ok=True)
TMP_ENV = {**os.environ, "TMP": r"C:\RGBT\tmp\adb_tmp", "TEMP": r"C:\RGBT\tmp\adb_tmp"}
records = []
lock = threading.Lock()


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
        proc = subprocess.Popen([ADB, "-s", SERIAL, "shell", f"nc {CAM_IP} 8000"],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0, env=TMP_ENV)
        threading.Thread(target=raw_pump, args=(c, proc.stdin), daemon=True).start()
        threading.Thread(target=raw_pump, args=(proc.stdout, c), daemon=True).start()


CID = 0
def sdk_proxy():
    global CID
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", PROXY_PORT)); srv.listen(16)
    while True:
        client, _ = srv.accept()
        CID += 1
        cid = CID
        up = socket.socket(); up.settimeout(10); up.connect(("127.0.0.1", RELAY_PORT))
        def c2p():
            buf = b""
            try:
                while True:
                    d = client.recv(65536)
                    if not d: break
                    buf += d
                    while len(buf) >= 16:
                        total, f4, f8, f12 = struct.unpack_from(">IIII", buf, 0)
                        if total < 16 or total > 8 * 1024 * 1024:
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


def screenshot(name):
    local = os.path.join(EVID, f"{name}.png")
    subprocess.run([ADB, "-s", SERIAL, "shell", f"screencap -p /sdcard/{name}.png"], env=TMP_ENV, check=True, timeout=20)
    subprocess.run([ADB, "-s", SERIAL, "pull", f"/sdcard/{name}.png", local], env=TMP_ENV, check=True, timeout=20, capture_output=True)
    print("screenshot", name, os.path.getsize(local))


def write_trace():
    with open(os.path.join(EVID, "sdk_ptz_trace.jsonl"), "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r) + "\n")


def main():
    threading.Thread(target=adb_relay, daemon=True).start()
    threading.Thread(target=sdk_proxy, daemon=True).start()
    time.sleep(0.5)

    # Sanity-check relay path with our pure-Python legacy login first.
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from legacy_client import LegacyEzvizCamera
    class RelayCam(LegacyEzvizCamera):
        def _connect(self):
            s = socket.socket(); s.settimeout(self.timeout); s.connect((self.host, self.port)); return s
    rcam = RelayCam("127.0.0.1", PHONE_IP, CODE, timeout=10.0, port=RELAY_PORT)
    try:
        rs = rcam.login()
        print("python legacy login via relay OK, session len", len(rs.session_id))
    except Exception as e:
        print("python legacy login via relay FAILED:", type(e).__name__, e)
        write_trace()
        return

    os.chdir(SDK_DIR); os.add_dll_directory(SDK_DIR)
    dll = ctypes.WinDLL(os.path.join(SDK_DIR, "HCNetSDK.dll"))
    dll.NET_DVR_Init.restype = wintypes.BOOL
    dll.NET_DVR_GetLastError.restype = wintypes.DWORD
    dll.NET_DVR_SetConnectTime.argtypes = [wintypes.DWORD, wintypes.DWORD]; dll.NET_DVR_SetConnectTime.restype = wintypes.BOOL
    dll.NET_DVR_Login_V30.argtypes = [ctypes.c_char_p, wintypes.WORD, ctypes.c_char_p, ctypes.c_char_p, ctypes.POINTER(NET_DVR_DEVICEINFO_V30)]
    dll.NET_DVR_Login_V30.restype = wintypes.LONG
    dll.NET_DVR_PTZControlWithSpeed_Other.argtypes = [wintypes.LONG, wintypes.LONG, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD]
    dll.NET_DVR_PTZControlWithSpeed_Other.restype = wintypes.BOOL
    dll.NET_DVR_PTZControl_Other.argtypes = [wintypes.LONG, wintypes.LONG, wintypes.DWORD, wintypes.DWORD]
    dll.NET_DVR_PTZControl_Other.restype = wintypes.BOOL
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
            print("login ok uid=", uid)
            break
        print(f"login attempt {attempt} failed err={dll.NET_DVR_GetLastError()}")
        time.sleep(3)
    if uid < 0:
        dll.NET_DVR_Cleanup()
        time.sleep(0.5)
        write_trace()
        for r in records[:12]:
            print("trace item:", r.get("conn"), r.get("dir"), r.get("len"), str(r.get("err", ""))[:100])
        return

    summary = []
    # UP=21, DOWN=22, LEFT=23, RIGHT=24
    for tag, cmd, back_cmd in (("left_right", 23, 24), ("up_down", 21, 22)):
        screenshot(f"{tag}_before")
        ok_s = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, cmd, 0, 4)
        err_s = dll.NET_DVR_GetLastError()
        print(f"{tag} START cmd={cmd} ok={ok_s} err={err_s}")
        time.sleep(1.0)
        screenshot(f"{tag}_during")
        ok_e = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, cmd, 1, 4)
        err_e = dll.NET_DVR_GetLastError()
        print(f"{tag} STOP cmd={cmd} ok={ok_e} err={err_e}")
        time.sleep(0.6)
        # reverse back roughly to start position
        ok_b = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, back_cmd, 0, 4)
        time.sleep(1.0)
        ok_be = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, back_cmd, 1, 4)
        print(f"{tag} RETURN ok={ok_b}/{ok_be}")
        time.sleep(0.8)
        screenshot(f"{tag}_after_return")
        summary.append((tag, bool(ok_s), int(err_s), bool(ok_e), int(err_e)))

    dll.NET_DVR_Logout(uid)
    dll.NET_DVR_Cleanup()
    time.sleep(0.4)
    with open(os.path.join(EVID, "sdk_ptz_trace.jsonl"), "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r) + "\n")

    print("=== non-login c2s frames ===")
    for r in records:
        if r["dir"] != "c2s":
            continue
        h = bytes.fromhex(r["sent_hex"])
        total, f4, f8, f12 = struct.unpack_from(">IIII", h, 0)
        if f4 == 0x5A000000:
            continue
        print(f"conn={r['conn']} total={total} f4={f4:#x} auth={f8:#x} cmd={f12:#x} body({len(h)-16})={h[16:].hex()}")
    print("summary:", summary)


if __name__ == "__main__":
    main()
