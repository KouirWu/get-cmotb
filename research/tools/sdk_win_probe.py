"""Use official Hikvision HCNetSDK (Win64) through a logging TCP proxy to test LAN login + 1067 read."""
import ctypes, os, socket, struct, sys, threading, time, json
from ctypes import wintypes

SDK_DIR = r"C:/RGBT/sdk-win64"
CAM = ("169.254.31.179", 8000)
PROXY_IP = "169.254.31.178"; PROXY_PORT = 8000
CODE = os.environ["EZVIZ_VERIFY_CODE"]
LOG = os.path.join(os.path.dirname(__file__), "..", "evidence", "sdk_win_proxy_frames.jsonl")

records = []
lock = threading.Lock()
stop_evt = threading.Event()
srv = None

def pump(src, dst, conn_id, direction):
    try:
        while True:
            data = src.recv(65536)
            if not data: break
            dst.sendall(data)
            with lock:
                records.append({"conn": conn_id, "dir": direction, "t": round(time.time(), 4), "len": len(data), "hex": data.hex()})
    except OSError:
        pass
    finally:
        try: dst.shutdown(socket.SHUT_WR)
        except OSError: pass

def proxy_loop():
    global srv
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((PROXY_IP, PROXY_PORT)); srv.listen(16); srv.settimeout(0.5)
    cid = 0
    while not stop_evt.is_set():
        try:
            client, addr = srv.accept()
        except socket.timeout:
            continue
        except OSError:
            break
        cid += 1
        up = socket.socket(); up.settimeout(8); up.connect(CAM)
        threading.Thread(target=pump, args=(client, up, cid, "c2s"), daemon=True).start()
        threading.Thread(target=pump, args=(up, client, cid, "s2c"), daemon=True).start()
    srv.close()

class NET_DVR_SDK_PATH(ctypes.Structure):
    _fields_ = [("sPath", ctypes.c_char * 256), ("byRes", ctypes.c_byte * 128)]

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
    os.chdir(SDK_DIR)
    os.add_dll_directory(SDK_DIR)
    dll = ctypes.WinDLL(os.path.join(SDK_DIR, "HCNetSDK.dll"))
    dll.NET_DVR_Init.restype = wintypes.BOOL
    dll.NET_DVR_GetLastError.restype = wintypes.DWORD
    dll.NET_DVR_SetConnectTime.argtypes = [wintypes.DWORD, wintypes.DWORD]; dll.NET_DVR_SetConnectTime.restype = wintypes.BOOL
    dll.NET_DVR_Login_V30.argtypes = [ctypes.c_char_p, wintypes.WORD, ctypes.c_char_p, ctypes.c_char_p, ctypes.POINTER(NET_DVR_DEVICEINFO_V30)]
    dll.NET_DVR_Login_V30.restype = wintypes.LONG
    dll.NET_DVR_GetDVRConfig.argtypes = [wintypes.LONG, wintypes.DWORD, wintypes.LONG, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
    dll.NET_DVR_GetDVRConfig.restype = wintypes.BOOL
    dll.NET_DVR_Logout.argtypes = [wintypes.LONG]; dll.NET_DVR_Logout.restype = wintypes.BOOL
    dll.NET_DVR_Cleanup.restype = wintypes.BOOL

    th = threading.Thread(target=proxy_loop, daemon=True); th.start(); time.sleep(0.3)
    print("sdk_ver_path=", SDK_DIR)
    if not dll.NET_DVR_Init():
        print("init failed err", dll.NET_DVR_GetLastError()); return
    dll.NET_DVR_SetConnectTime(4000, 1)
    info = NET_DVR_DEVICEINFO_V30()
    uid = dll.NET_DVR_Login_V30(PROXY_IP.encode(), PROXY_PORT, b"admin", CODE.encode(), ctypes.byref(info))
    print("login uid=", uid, "err=", dll.NET_DVR_GetLastError())
    if uid >= 0:
        serial = bytes(info.sSerialNumber).split(b"\x00", 1)[0].decode("ascii", "replace")
        print("serial=", serial, "chans=", info.byChanNum, "dchan=", info.byIPChanNum, "devtype=", info.wDevType)
        for cmd in (1067,):
            buf = ctypes.create_string_buffer(512)
            struct.pack_into("<I", buf, 0, 512)
            got = wintypes.DWORD(0)
            ok = dll.NET_DVR_GetDVRConfig(uid, cmd, 1, buf, 512, ctypes.byref(got))
            err = dll.NET_DVR_GetLastError()
            raw = buf.raw[:got.value]
            print(f"GetDVRConfig {cmd}: ok={ok} err={err} got={got.value}")
            if ok:
                print("  raw[:24]=", raw[:24].hex(), "daynight@72=", raw[72] if len(raw) > 72 else None, "size=", struct.unpack_from("<I", raw, 0)[0])
                open(os.path.join(os.path.dirname(__file__), "..", "evidence", f"sdk_win_cfg_{cmd}.bin"), "wb").write(raw)
        dll.NET_DVR_Logout(uid)
    dll.NET_DVR_Cleanup()
    time.sleep(0.3); stop_evt.set()
    with open(LOG, "w", encoding="utf-8") as f:
        for r in records: f.write(json.dumps(r) + "\n")
    conns = sorted(set(r["conn"] for r in records))
    print("proxy connections:", len(conns), "records:", len(records))
    for c in conns:
        rs = [r for r in records if r["conn"] == c]
        print(" conn", c, [(r["dir"], r["len"]) for r in rs][:10])

if __name__ == "__main__":
    main()
