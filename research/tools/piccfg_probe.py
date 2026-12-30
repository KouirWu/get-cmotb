"""Read-only probe of NET_DVR_PICCFG_V30 through the phone relay (no writes)."""
import os, sys, socket, struct, threading, subprocess, time, json, re
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera, LegacyCameraError

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
LISTEN = ("127.0.0.1", 18000)

def pump(src, dst):
    try:
        while True:
            d = src.recv(65536) if hasattr(src, "recv") else os.read(src.fileno(), 65536)
            if not d:
                break
            dst.write(d) if hasattr(dst, "write") else dst.sendall(d)
            dst.flush() if hasattr(dst, "flush") else None
    except Exception:
        pass
    finally:
        try:
            dst.close()
        except Exception:
            pass

def relay():
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(LISTEN); srv.listen(16)
    while True:
        c, _ = srv.accept()
        proc = subprocess.Popen([ADB, "-s", SERIAL, "shell", f"nc {CAM_IP} 8000"],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
        threading.Thread(target=pump, args=(c, proc.stdin), daemon=True).start()
        threading.Thread(target=pump, args=(proc.stdout, c), daemon=True).start()

threading.Thread(target=relay, daemon=True).start()
time.sleep(0.5)

code = os.environ["EZVIZ_VERIFY_CODE"]


class RelayCam(LegacyEzvizCamera):
    def _connect(self):
        s = socket.socket(); s.settimeout(self.timeout); s.bind(("127.0.0.1", 0)); s.connect((self.host, self.port)); return s


cam = RelayCam("127.0.0.1", PHONE_IP, code, timeout=10.0)
cam.port = 18000
sess = None
for attempt in range(1, 7):
    try:
        sess = cam.login()
        break
    except Exception as e:
        print(f"login attempt {attempt} failed: {type(e).__name__}: {e}")
        time.sleep(4)
if sess is None:
    sys.exit(1)
print("login ok serial_len", len(sess.serial), "challenge_len", sess.challenge_len)

param = cam.read_camera_param(session=sess)
print("1067 ok", len(param), "mode", param[72])

# Try PICCFG GET 0x110010 with payload variants
for name, payload in [("no-tail", b""), ("ch4", struct.pack(">I", 1)), ("ch2", struct.pack(">H", 1))]:
    try:
        hdr, resp = cam._control(sess, 0x110010, 1, payload)
        declared = int.from_bytes(resp[:4], "big") if len(resp) >= 4 else None
        print(f"PICCFG {name}: hdr={hdr} len={len(resp)} declared={declared} head={resp[:16].hex()}")
        if len(resp) > 100:
            out = os.path.join(os.path.dirname(__file__), "..", "tmp", f"piccfg_{name}.bin")
            open(out, "wb").write(resp)
            # print key flag bytes
            if len(resp) > 0x798:
                print("  show_name(0x68)=", int.from_bytes(resp[0x68:0x6c], "big"),
                      " show_osd(0x78c)=", int.from_bytes(resp[0x78c:0x790], "big"),
                      " osd_xy=", struct.unpack(">HH", resp[0x790:0x794]),
                      " dayfmt=", resp[0x794], " weekday=", resp[0x795], " hour=", resp[0x797])
                print("  strings:", [s for s in re.findall(rb"[\x20-\x7e]{4,}", resp)][:10])
                print("  first64:", resp[:64].hex())
    except Exception as e:
        print(f"PICCFG {name}: error {e}")
