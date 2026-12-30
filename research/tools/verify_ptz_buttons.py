"""End-to-end UI verification of PTZ cross pad on the installed v1.6.3-ptz app.

Simulates press-and-hold via stationary `input swipe`, checks stop via post-release
static-frame comparison (two frames 1.5s apart should barely differ once STOP works),
and tests the speed-cycle center button.
"""
import os
import subprocess
import time
import xml.etree.ElementTree as ET

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
PKG = "com.pocketstream.app"
TMP_UI = r"C:\RGBT\link\research\build_ptz_java\ui_ptz_verify.xml"
EVID = r"C:\RGBT\link\research\evidence\ptz\app_ui"
os.makedirs(os.path.dirname(TMP_UI), exist_ok=True)
os.makedirs(EVID, exist_ok=True)
ADB_TMP = r"C:\RGBT\link\research\tmp\adb_run"
ENV = {**os.environ, "TMP": ADB_TMP, "TEMP": ADB_TMP}


def run(*args, timeout=30):
    p = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, env=ENV, timeout=timeout)
    return p


def shell(cmd, timeout=30):
    return run("shell", cmd, timeout=timeout).stdout.decode("utf-8", "replace")


def ui_root():
    shell("uiautomator dump /sdcard/uia_ptz.xml")
    run("pull", "/sdcard/uia_ptz.xml", TMP_UI)
    return ET.parse(TMP_UI).getroot()


def find(root, rid):
    for n in root.iter("node"):
        if (n.get("resource-id") or "") == f"{PKG}:id/{rid}":
            return n
    return None


def center(n):
    b = (n.get("bounds") or "").replace("[", " ").replace("]", " ").replace(",", " ")
    x0, y0, x1, y1 = [int(v) for v in b.split()]
    return (x0 + x1) // 2, (y0 + y1) // 2


def tap_id(rid):
    root = ui_root()
    n = find(root, rid)
    assert n is not None, f"{rid} not found"
    x, y = center(n)
    shell(f"input tap {x} {y}")


def screenshot(tag):
    dev = f"/sdcard/{tag}.png"
    shell(f"screencap -p {dev}")
    local = os.path.join(EVID, f"{tag}.png")
    run("pull", dev, local)
    return local


def hold_id(rid, ms):
    root = ui_root()
    n = find(root, rid)
    assert n is not None, f"{rid} not found for hold"
    x, y = center(n)
    # Stationary swipe keeps finger inside button for the entire duration.
    p = run("shell", f"input swipe {x} {y} {x} {y} {ms}", timeout=ms // 1000 + 15)
    print(f"hold {rid} at ({x},{y}) for {ms}ms rc={p.returncode}")


def status_text():
    n = find(ui_root(), "ptzStatusText")
    return n.get("text") if n is not None else ""


def frame_mad(p1, p2):
    """Mean abs byte diff over a fixed interior byte stride (ignores PNG format via raw? No: use grayscale decode)."""
    import sys
    sys.path.insert(0, r"C:\RGBT\link\research\tools")
    from png_shift import read_png
    w1, h1, b1, d1 = read_png(p1)
    w2, h2, b2, d2 = read_png(p2)
    assert (w1, h1) == (w2, h2)
    total = 0
    cnt = 0
    # Sample interior scene grid (avoid status bar/clock overlays at top, buttons at bottom)
    for y in range(150, min(800, h1 - 450), 10):
        base = y * w1 * b1
        for x in range(450, min(2000, w1 - 450), 10):
            i = base + x * b1
            g1 = (d1[i] * 3 + d1[i + 1] * 6 + d1[i + 2]) >> 4
            g2 = (d2[i] * 3 + d2[i + 1] * 6 + d2[i + 2]) >> 4
            total += abs(g1 - g2)
            cnt += 1
    return round(total / max(1, cnt), 2)


def main():
    run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(2.0)
    # Scan to discover camera then enter preview
    root = ui_root()
    if find(root, "scanButton") is not None and find(root, "launchStreamButton") is not None:
        scan = find(root, "scanButton")
        if scan.get("enabled") == "true":
            x, y = center(scan)
            shell(f"input tap {x} {y}")
            time.sleep(28)
        tap_id("launchStreamButton")
    for _ in range(25):
        time.sleep(0.6)
        root = ui_root()
        if find(root, "ptzUpButton") is not None:
            break
    assert find(root, "ptzUpButton") is not None, "fullscreen preview with PTZ pad did not open"
    time.sleep(4)
    screenshot("app_dpad_idle")
    print("idle status:", status_text(), "speed label:", find(ui_root(), "ptzSpeedButton").get("text"))

    # Speed button test: 4 -> 5 -> back to 4
    tap_id("ptzSpeedButton")
    time.sleep(0.5)
    spd = find(ui_root(), "ptzSpeedButton").get("text")
    print("after one speed tap label =", spd)
    assert spd in ("速5", "S5"), f"speed label did not change: {spd}"
    for _ in range(6):
        tap_id("ptzSpeedButton")
        time.sleep(0.25)
    time.sleep(0.5)
    spd_back = find(ui_root(), "ptzSpeedButton").get("text")
    print("after cycling back speed label =", spd_back)

    # Horizontal hold test: LEFT 1.5s then release; verify static frames after stop
    before = screenshot("app_before_left")
    hold_id("ptzLeftButton", 1500)
    time.sleep(1.8)
    s1 = screenshot("app_left_settled_1")
    time.sleep(1.5)
    s2 = screenshot("app_left_settled_2")
    mad_h_stop = frame_mad(s1, s2)
    print("after LEFT release status:", status_text(), "post-stop frame MAD:", mad_h_stop)
    moved_mad = frame_mad(before, s1)
    print("before->after LEFT scene MAD (should be clearly nonzero):", moved_mad)

    # Move RIGHT 1.5s to return toward initial view
    hold_id("ptzRightButton", 1500)
    time.sleep(1.8)
    r1 = screenshot("app_right_settled_1")
    time.sleep(1.5)
    r2 = screenshot("app_right_settled_2")
    mad_r_stop = frame_mad(r1, r2)
    print("after RIGHT release status:", status_text(), "post-stop frame MAD:", mad_r_stop)

    # Vertical hold test: UP 1.0s then DOWN 1.0s (returns roughly)
    hold_id("ptzUpButton", 1000)
    time.sleep(1.5)
    u1 = screenshot("app_up_settled_1")
    time.sleep(1.5)
    u2 = screenshot("app_up_settled_2")
    print("after UP release status:", status_text(), "post-stop frame MAD:", frame_mad(u1, u2))
    hold_id("ptzDownButton", 1000)
    time.sleep(1.8)
    screenshot("app_final_preview")
    print("final status:", status_text())
    print("SUMMARY:",
          {"leftMovedMAD": moved_mad, "leftStopMAD": mad_h_stop, "rightStopMAD": mad_r_stop})


if __name__ == "__main__":
    main()
