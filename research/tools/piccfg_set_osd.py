"""Set PICCFG dwShowOsd flag on the camera through the phone relay (with read-back)."""
import os, sys, socket, struct, threading, subprocess, time, json, re
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
LISTEN = ("127.0.0.1", 18000)
DESIRED = int(sys.argv[1]) if len(sys.argv) > 1 else 0
GET_CMD = 0x110010
SET_CMD = 0x110011
SHOW_OSD = 0x78C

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

class RelayCam(LegacyEzvizCamera):
    def _connect(self):
        s = socket.socket(); s.settimeout(self.timeout); s.bind(("127.0.0.1", 0)); s.connect((self.host, self.port)); return s

def login_retry(cam):
    for attempt in range(1, 7):
        try:
            return cam.login()
        except Exception as e:
            print(f"login attempt {attempt} failed: {type(e).__name__}: {e}")
            time.sleep(4)
    raise SystemExit("login failed")

def get_pic(cam, sess):
    hdr, resp = cam._control(sess, GET_CMD, 1, struct.pack(">I", 1))
    if len(resp) != 0x7B0 or int.from_bytes(resp[:4], "big") != 0x7B0:
        raise RuntimeError(f"bad PICCFG response hdr={hdr} len={len(resp)}")
    return resp

if __name__ == "__main__":
    threading.Thread(target=relay, daemon=True).start()
    time.sleep(0.5)
    cam = RelayCam("127.0.0.1", PHONE_IP, os.environ["EZVIZ_VERIFY_CODE"], timeout=10.0)
    cam.port = 18000
    sess = login_retry(cam)
    before = get_pic(cam, sess)
    print("before show_osd=", int.from_bytes(before[SHOW_OSD:SHOW_OSD+4], "big"),
          "show_name=", int.from_bytes(before[0x68:0x6c], "big"))
    evid_dir = os.path.join(os.path.dirname(__file__), "..", "evidence", "osd")
    os.makedirs(evid_dir, exist_ok=True)
    open(os.path.join(evid_dir, "piccfg_before.bin"), "wb").write(before)
    if int.from_bytes(before[SHOW_OSD:SHOW_OSD+4], "big") == DESIRED:
        print("already at desired value; nothing to write")
        sys.exit(0)
    after_req = bytearray(before)
    after_req[SHOW_OSD:SHOW_OSD+4] = DESIRED.to_bytes(4, "big")
    payload = struct.pack(">I", 1) + bytes(after_req)
    hdr, resp = cam._control(sess, SET_CMD, 1, payload)
    print("set response hdr=", hdr, "body_len=", len(resp), "head=", resp[:16].hex())
    time.sleep(0.5)
    check = get_pic(cam, sess)
    open(os.path.join(evid_dir, "piccfg_after.bin"), "wb").write(check)
    print("after show_osd=", int.from_bytes(check[SHOW_OSD:SHOW_OSD+4], "big"),
          "readback_equal=", check == bytes(after_req))
    if check != bytes(after_req):
        # restore baseline
        print("read-back mismatch, restoring baseline")
        cam._control(sess, SET_CMD, 1, struct.pack(">I", 1) + bytes(before))
