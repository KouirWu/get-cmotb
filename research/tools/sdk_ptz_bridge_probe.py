"""Official HCNetSDK PTZ probe bridged over phone `nc` via thread-backed NcSocket.

PC SDK connects to 127.0.0.1:18080 (plain TCP). Each accepted TCP socket is paired
with one fresh `nc` process on the phone to camera:8000, bridged by pump threads.
Frames sent by SDK are IP-patched (declared IP 127.0.0.1 -> phone IP) and logged.
"""
import ctypes
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
from ctypes import wintypes

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from legacy_ptz_test import NcSocket

SDK_DIR = r"C:/RGBT/sdk-win64"
ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
BRIDGE_PORT = 18080
CODE = os.environ["EZVIZ_VERIFY_CODE"]
PHONE_IP_BYTES = bytes(int(x) for x in PHONE_IP.split("."))[::-1]
EVID = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "evidence", "ptz")
os.makedirs(EVID, exist_ok=True)
ENV = {**os.environ, "TMP": r"C:\RGBT\tmp\adb_tmp", "TEMP": r"C:\RGBT\tmp\adb_tmp"}
records = []
lock = threading.Lock()


class LongNcSocket(NcSocket):
    def __init__(self):
        # Longer idle timeout for persistent SDK command connections
        self.proc = subprocess.Popen(
            [ADB, "-s", SERIAL, "shell", "exec nc -w 5 -q 5 -W 60 10.136.48.203 8000"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0, env=ENV,
        )
        self.buf = bytearray()
        self.cond = threading.Condition()
        self.eof = False
        self.t = 15.0
        self.reader = threading.Thread(target=self._read_loop, daemon=True)
        self.reader.start()


def bridge_server():
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", BRIDGE_PORT))
    srv.listen(16)
    cid = 0
    while True:
        client, _ = srv.accept()
        cid += 1
        conn_id = cid
        try:
            nc = LongNcSocket()
        except Exception as e:
            client.close()
            continue

        def c2u():
            buf = b""
            try:
                while True:
                    d = client.recv(65536)
                    if not d:
                        break
                    buf += d
                    while len(buf) >= 16:
                        total, f4, f8, f12 = struct.unpack_from(">IIII", buf, 0)
                        if total < 16 or total > 8 * 1024 * 1024:
                            nc.sendall(buf)
                            buf = b""
                            break
                        if len(buf) < total:
                            break
                        frame = bytearray(buf[:total])
                        buf = buf[total:]
                        orig = bytes(frame)
                        if f4 == 0x5A000000 and total > 28:
                            frame[24:28] = PHONE_IP_BYTES
                        elif f4 in (0x63000002, 0x63000000) and total > 20:
                            frame[16:20] = PHONE_IP_BYTES
                        with lock:
                            records.append({"conn": conn_id, "dir": "c2s", "t": round(time.time(), 4),
                                            "orig_hex": orig.hex(), "sent_hex": bytes(frame).hex()})
                        nc.sendall(bytes(frame))
                if buf:
                    nc.sendall(buf)
            except Exception as e:
                with lock:
                    records.append({"conn": conn_id, "dir": "c2u_err", "err": repr(e)})
            finally:
                try:
                    nc.close()
                except Exception:
                    pass

        def u2c():
            try:
                while True:
                    d = nc.recv(65536)
                    if not d:
                        break
                    with lock:
                        records.append({"conn": conn_id, "dir": "u2c", "t": round(time.time(), 4),
                                        "len": len(d), "hex": d.hex()})
                    client.sendall(d)
            except Exception as e:
                with lock:
                    records.append({"conn": conn_id, "dir": "u2c_err", "err": repr(e)})
            finally:
                try:
                    client.close()
                except Exception:
                    pass

        threading.Thread(target=c2u, daemon=True).start()
        threading.Thread(target=u2c, daemon=True).start()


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


def screenshot(tag):
    t0 = time.monotonic()
    local = os.path.join(EVID, f"{tag}.png")
    subprocess.run([ADB, "-s", SERIAL, "shell", f"screencap -p /sdcard/ptz_{tag}.png"],
                   env=ENV, check=True, timeout=25, capture_output=True)
    subprocess.run([ADB, "-s", SERIAL, "pull", f"/sdcard/ptz_{tag}.png", local],
                   env=ENV, check=True, timeout=25, capture_output=True)
    print(f"screenshot {tag} ({time.monotonic() - t0:.2f}s): {os.path.getsize(local)}B")


def save_trace():
    with open(os.path.join(EVID, "sdk_ptz_trace.jsonl"), "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r) + "\n")


def main():
    threading.Thread(target=bridge_server, daemon=True).start()
    time.sleep(0.5)
    os.chdir(SDK_DIR)
    os.add_dll_directory(SDK_DIR)
    dll = ctypes.WinDLL(os.path.join(SDK_DIR, "HCNetSDK.dll"))
    dll.NET_DVR_Init.restype = wintypes.BOOL
    dll.NET_DVR_GetLastError.restype = wintypes.DWORD
    dll.NET_DVR_SetConnectTime.argtypes = [wintypes.DWORD, wintypes.DWORD]
    dll.NET_DVR_SetConnectTime.restype = wintypes.BOOL
    dll.NET_DVR_Login_V30.argtypes = [ctypes.c_char_p, wintypes.WORD, ctypes.c_char_p, ctypes.c_char_p, ctypes.POINTER(NET_DVR_DEVICEINFO_V30)]
    dll.NET_DVR_Login_V30.restype = wintypes.LONG
    dll.NET_DVR_PTZControlWithSpeed_Other.argtypes = [wintypes.LONG, wintypes.LONG, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD]
    dll.NET_DVR_PTZControlWithSpeed_Other.restype = wintypes.BOOL
    dll.NET_DVR_Logout.argtypes = [wintypes.LONG]
    dll.NET_DVR_Logout.restype = wintypes.BOOL
    dll.NET_DVR_Cleanup.restype = wintypes.BOOL

    if not dll.NET_DVR_Init():
        print("init failed", dll.NET_DVR_GetLastError())
        return
    dll.NET_DVR_SetConnectTime(8000, 1)
    uid = -1
    for attempt in range(1, 5):
        info = NET_DVR_DEVICEINFO_V30()
        uid = dll.NET_DVR_Login_V30(b"127.0.0.1", BRIDGE_PORT, b"admin", CODE.encode(), ctypes.byref(info))
        if uid >= 0:
            print("SDK login ok uid=", uid)
            break
        print(f"SDK login attempt {attempt} err={dll.NET_DVR_GetLastError()}")
        time.sleep(2)
    if uid < 0:
        dll.NET_DVR_Cleanup()
        save_trace()
        return

    # Clean single-axis isolated tests, screenshot WHILE motor is running.
    # Return to reference between each direction so effects cannot overlap.
    for tag, cmd, rev in (("R", 23, 24), ("L", 24, 23), ("U", 21, 22), ("D", 22, 21)):
        screenshot(f"sdk_{tag}_before")
        ok_s = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, cmd, 0, 4)
        err_s = dll.NET_DVR_GetLastError()
        time.sleep(1.5)
        screenshot(f"sdk_{tag}_moving")
        ok_e = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, cmd, 1, 4)
        err_e = dll.NET_DVR_GetLastError()
        print(f"SDK PTZ {tag} cmd={cmd} START ok={ok_s} err={err_s} STOP ok={ok_e} err={err_e}")
        time.sleep(0.8)
        # reverse back to starting angle
        ok_b = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, rev, 0, 4)
        time.sleep(1.5)
        ok_be = dll.NET_DVR_PTZControlWithSpeed_Other(uid, 1, rev, 1, 4)
        time.sleep(1.0)
        screenshot(f"sdk_{tag}_restored")

    dll.NET_DVR_Logout(uid)
    dll.NET_DVR_Cleanup()
    time.sleep(0.5)
    save_trace()
    print("=== non-login c2s frames (field12 and tail) ===")
    for r in records:
        if r["dir"] != "c2s":
            continue
        h = bytes.fromhex(r["sent_hex"])
        total, f4, f8, f12 = struct.unpack_from(">IIII", h, 0)
        if f4 == 0x5A000000:
            continue
        print(f"conn={r['conn']} total={total} f4={f4:#x} auth={f8:#x} field12={f12:#x} body_after_16prefix={h[32:].hex()}")


if __name__ == "__main__":
    main()
