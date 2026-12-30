"""Verify CS-C6CN-3B2WFR local PTZ over legacy port-8000 login via phone adb nc.

Uses one nc process per TCP socket (matching Kotlin's fresh socket per login/control),
with a background stdout reader thread so Windows pipe handles never touch select().
"""
import os
import struct
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from legacy_client import LegacyEzvizCamera

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")
PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
CODE = os.environ["EZVIZ_VERIFY_CODE"]
ENV = {**os.environ, "TMP": r"C:\RGBT\tmp\adb_tmp", "TEMP": r"C:\RGBT\tmp\adb_tmp"}
EVID = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "evidence", "ptz")
os.makedirs(EVID, exist_ok=True)

PTZ_CMD_ID = 0x030203
UP, DOWN, LEFT, RIGHT = 21, 22, 23, 24


class NcSocket:
    """Minimal socket-like wrapper over one `adb shell nc` child process."""

    def __init__(self, remote_ip=CAM_IP, remote_port=8000):
        self.proc = subprocess.Popen(
            [ADB, "-s", SERIAL, "shell", "nc", f"-w 3 -q 2 -W 12 {remote_ip} {remote_port}".split()[0], remote_ip.split()[0]] if False else
            [ADB, "-s", SERIAL, "shell", f"exec nc -w 3 -q 2 -W 12 {remote_ip} {remote_port}"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0, env=ENV,
        )
        self.buf = bytearray()
        self.cond = threading.Condition()
        self.eof = False
        self.t = 8.0
        self.reader = threading.Thread(target=self._read_loop, daemon=True)
        self.reader.start()

    def _read_loop(self):
        try:
            while True:
                d = os.read(self.proc.stdout.fileno(), 65536)
                with self.cond:
                    if d:
                        self.buf.extend(d)
                    else:
                        self.eof = True
                    self.cond.notify_all()
                    if not d:
                        break
        except Exception:
            with self.cond:
                self.eof = True
                self.cond.notify_all()

    def settimeout(self, t):
        self.t = t

    def bind(self, addr):
        pass

    def getsockname(self):
        return (PHONE_IP, 0)

    def sendall(self, data):
        self.proc.stdin.write(data)
        self.proc.stdin.flush()

    def send(self, data):
        self.sendall(data)
        return len(data)

    def recv(self, n):
        with self.cond:
            deadline = time.monotonic() + (self.t or 8.0)
            while not self.buf:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    raise TimeoutError(f"nc socket recv timeout (want {n} bytes)")
                self.cond.wait(rem)
            if not self.buf and self.eof:
                raise ConnectionError("nc socket EOF")
            take = min(n, len(self.buf))
            out = bytes(self.buf[:take])
            del self.buf[:take]
            return out

    def shutdown(self, how):
        try:
            self.proc.stdin.close()
        except Exception:
            pass

    def close(self):
        try:
            self.proc.stdin.close()
        except Exception:
            pass
        try:
            self.proc.terminate()
        except Exception:
            pass

    def __enter__(self):
        return self

    def __exit__(self, *a):
        self.close()


class NcLegacyCam(LegacyEzvizCamera):
    def _connect(self):
        return NcSocket(CAM_IP, 8000)


def login_retry(cam, tries=4):
    for i in range(tries):
        try:
            sess = cam.login()
            print(f"login ok (attempt {i + 1}), serial={sess.serial}")
            return sess
        except Exception as e:
            print(f"login attempt {i + 1} failed: {type(e).__name__}: {e}")
            time.sleep(1.5)
    raise RuntimeError("camera login failed")


def send_ptz_raw(cam, sess, channel, hik_cmd, stop, speed):
    """Send one PTZ command over the legacy control() framing and read its ack."""
    # Same prefix as day/night and OSD: mask 183d2dd1cc02 + u16 channel,
    # payload = u32be channel + i32be signed command + u32be speed.
    tail = struct.pack(">IiI", channel, cmd_signed := (-(hik_cmd + 1) if stop else hik_cmd), speed)
    return cam._control(sess, PTZ_CMD_ID, channel, tail)


def screenshot(tag):
    local = os.path.join(EVID, f"{tag}.png")
    subprocess.run([ADB, "-s", SERIAL, "shell", f"screencap -p /sdcard/ptz_{tag}.png"],
                   env=ENV, check=True, timeout=25, capture_output=True)
    subprocess.run([ADB, "-s", SERIAL, "pull", f"/sdcard/ptz_{tag}.png", local],
                   env=ENV, check=True, timeout=25, capture_output=True)
    print(f"screenshot {tag}: {os.path.getsize(local)} bytes")


def move_for(sess_obj, channel, hik_cmd, speed, seconds, tag):
    """Start -> bounded sleep -> always STOP (up to 2 stop attempts)."""
    cam = sess_obj["cam"]
    sess = sess_obj["sess"]
    # Login a fresh control session right before start if needed (share session works for sequential commands).
    hdr_s, _ = send_ptz_raw(cam, sess, channel, hik_cmd, stop=False, speed=speed)
    print(f"{tag} START cmd={hik_cmd} hdr={hdr_s}")
    t0 = time.monotonic()
    time.sleep(seconds)
    ok_stop = False
    for attempt in range(3):
        try:
            hdr_e, _ = send_ptz_raw(cam, sess, channel, hik_cmd, stop=True, speed=speed)
            print(f"{tag} STOP cmd={hik_cmd} hdr={hdr_e} attempt={attempt + 1}")
            if (hdr_e[0], hdr_e[1], hdr_e[2]) == (16, 1, 1):
                ok_stop = True
                break
        except Exception as e:
            print(f"{tag} STOP error: {type(e).__name__}: {e}")
        time.sleep(0.3)
    print(f"{tag} elapsed move={time.monotonic() - t0:.2f}s start_hdr={hdr_s[:3]} stop_ok={ok_stop}")
    return hdr_s, ok_stop


def main():
    cam = NcLegacyCam("127.0.0.1", PHONE_IP, CODE, timeout=8.0)
    # connect() in legacy_client binds to local_ip 10.136.48.83 — NcSocket ignores bind, fine.
    sess = login_retry(cam)

    # Verify existing camera-param read still works on this transport (1067).
    param = cam.read_camera_param(channel=1, session=sess)
    print("1067 read ok mode=", param[72])

    results = []
    # 1) LEFT (23) 1.2s -> stop -> RIGHT (24) 1.2s -> stop
    screenshot("before_h")
    move_for({"cam": cam, "sess": sess}, 1, LEFT, 4, 1.2, "LEFT")
    time.sleep(0.8)
    screenshot("during_after_left_stop")
    move_for({"cam": cam, "sess": sess}, 1, RIGHT, 4, 1.2, "RIGHT_return")
    time.sleep(1.2)
    screenshot("after_h_return")

    # 2) UP (21) 1.2s -> stop -> DOWN (22) 1.2s -> stop
    screenshot("before_v")
    move_for({"cam": cam, "sess": sess}, 1, UP, 4, 1.2, "UP")
    time.sleep(0.8)
    screenshot("during_after_up_stop")
    move_for({"cam": cam, "sess": sess}, 1, DOWN, 4, 1.2, "DOWN_return")
    time.sleep(1.2)
    screenshot("after_v_return")
    print("ALL PTZ COMMANDS SENT")


if __name__ == "__main__":
    main()
