"""Read-only probe of logo overlay config (0x113023) with the legacy client."""
import os, sys, socket, struct, threading, subprocess, time
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
LISTEN = ("127.0.0.1", 18000)

def pump(src, dst):
    try:
        while True:
            d = src.recv(65536) if hasattr(src, "recv") else os.read(src.fileno(), 65536)
            if not d: break
            if hasattr(dst, "write"): dst.write(d); dst.flush()
            else: dst.sendall(d)
    except Exception:
        pass
    finally:
        try: dst.close()
        except Exception: pass

def relay():
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(LISTEN); srv.listen(16)
    while True:
        c, _ = srv.accept()
        proc = subprocess.Popen([ADB, "-s", SERIAL, "shell", f"nc {CAM_IP} 8000"],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
        threading.Thread(target=pump, args=(c, proc.stdin), daemon=True).start()
        threading.Thread(target=pump, args=(proc.stdout, c), daemon=True).start()

class RelayCam(LegacyEzvizCamera):
    def _connect(self):
        s = socket.socket(); s.settimeout(self.timeout); s.bind(("127.0.0.1", 0)); s.connect((self.host, self.port)); return s

threading.Thread(target=relay, daemon=True).start()
time.sleep(0.5)
cam = RelayCam("127.0.0.1", PHONE_IP, os.environ["EZVIZ_VERIFY_CODE"], timeout=10.0)
cam.port = 18000
sess = None
for attempt in range(1, 7):
    try:
        sess = cam.login(); break
    except Exception as e:
        print("login retry", attempt, type(e).__name__); time.sleep(4)
if sess is None: sys.exit(1)
for name, payload in [("tail4", struct.pack(">I", 1)), ("empty", b"")]:
    try:
        hdr, resp = cam._control(sess, 0x113023, 1, payload)
        print(name, "hdr=", hdr, "len=", len(resp), "hex=", resp[:60].hex())
    except Exception as e:
        print(name, "error", type(e).__name__, e)
