"""Clean 4-direction PTZ verification using exact frame format for Kotlin port.

Frame family = 0x63000000, command = 0x030203.
Body = ipWord(localIp) + sessionId + 8x00 + u32be(channel) + i32be(signedCmd) + u32be(speed).
signedCmd = cmd for START, -(cmd+1) for STOP.
Auth word: four-round AES with mask_seed = 6x00 and addend = session_word (delta = 0).
"""
import os
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from legacy_client import (
    LegacyEzvizCamera, _build_frame, _ip_word, _read_frame, _four_round_aes, _recv_exact,
)
from legacy_ptz_test import NcSocket, login_retry, screenshot
from png_shift import profiles, best_x, best_y

PTZ_CMD = 0x030203
FAMILY_63_0 = 0x63000000
EVID = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "evidence", "ptz")


def ptz_auth(session, cmd_id):
    sid = int.from_bytes(session.session_id, "big")
    input_word = (session.auth_seed + 2 * cmd_id) & 0xFFFFFFFF  # zero mask seed
    t = _four_round_aes(struct.pack("<I", input_word) + b"\x00" * 12, session.challenge[:16])
    folded = int.from_bytes(bytes(t[i] ^ t[i + 4] ^ t[i + 8] ^ t[i + 12] for i in range(4)), "little")
    return (folded + sid) & 0xFFFFFFFF


def send_ptz(cam, session, channel, cmd, stop, speed=4, timeout=6.0):
    signed = -(cmd + 1) if stop else cmd
    body = _ip_word(PHONE_IP) + session.session_id + (b"\x00" * 8) + struct.pack(">IiI", channel, signed, speed)
    frame = _build_frame(body, FAMILY_63_0, ptz_auth(session, PTZ_CMD), PTZ_CMD)
    s = NcSocket()
    s.settimeout(timeout)
    try:
        s.sendall(frame)
        hdr = _read_frame(s)
        # _read_frame expects sock.recv(n-len(buf)) — NcSocket.recv returns up to n, handled by loop
        return hdr[0], hdr[1]
    finally:
        s.close()


PHONE_IP = os.environ.get("PHONE_IP", "10.136.48.83")
CAM_IP = os.environ.get("CAM_IP", "10.136.48.203")


def main():
    cam = LegacyEzvizCamera("127.0.0.1", PHONE_IP, os.environ["EZVIZ_VERIFY_CODE"], timeout=8.0)
    # Patch _connect to NcSocket on phone
    cam._connect = lambda: NcSocket()
    session = login_retry(cam, tries=5)
    print("session id", session.session_id.hex())

    # Also verify logo/timestamp read or camera param via 0x63000000 zero-mask formula? Not needed.

    def safe_stop_all():
        for c in (21, 22, 23, 24):
            try:
                hdr, _ = send_ptz(cam, session, 1, c, True, speed=4, timeout=4.0)
                print("cleanup stop cmd", c, "hdr", hdr)
            except Exception as e:
                print("cleanup stop err", c, type(e).__name__, e)
            time.sleep(0.15)

    dirs = {"up": 21, "down": 22, "left": 23, "right": 24}
    try:
        for pair in (("left", "right"), ("up", "down")):
            a_name, b_name = pair
            screenshot(f"k_{a_name}_base")
            # First direction
            hdr_s, _ = send_ptz(cam, session, 1, dirs[a_name], False, speed=4)
            print(f"{a_name} START hdr={hdr_s}")
            time.sleep(1.4)
            screenshot(f"k_{a_name}_moving")
            hdr_e, _ = send_ptz(cam, session, 1, dirs[a_name], True, speed=4)
            print(f"{a_name} STOP hdr={hdr_e}")
            time.sleep(0.5)
            # Opposite direction from same reference point
            screenshot(f"k_{b_name}_before")
            hdr_s2, _ = send_ptz(cam, session, 1, dirs[b_name], False, speed=4)
            print(f"{b_name} START hdr={hdr_s2}")
            time.sleep(1.4)
            screenshot(f"k_{b_name}_moving")
            hdr_e2, _ = send_ptz(cam, session, 1, dirs[b_name], True, speed=4)
            print(f"{b_name} STOP hdr={hdr_e2}")
            time.sleep(0.5)
    finally:
        safe_stop_all()

    names = [f"k_{d}_{k}" for d in ("left", "right", "up", "down") for k in (("base", "moving") if d in ("left", "up") else ("before", "moving"))]
    # Compute shifts relative to common base of each axis
    P = {}
    for n in set(names + ["k_right_base", "k_down_base"]):
        p = os.path.join(EVID, n + ".png")
        if os.path.exists(p):
            P[n] = profiles(p)
    print("LEFT  base->moving:", best_x(P["k_left_base"][0], P["k_left_moving"][0]))
    print("RIGHT base->moving:", best_x(P["k_right_before"][0], P["k_right_moving"][0]))
    print("UP    before->moving:", best_y(P["k_up_base"][1], P["k_up_moving"][1]))
    print("DOWN  before->moving:", best_y(P["k_down_before"][1], P["k_down_moving"][1]))
    screenshot("k_final")


if __name__ == "__main__":
    main()
