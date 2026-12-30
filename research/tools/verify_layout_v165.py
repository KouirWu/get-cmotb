"""Verify v1.6.5 layout: PTZ pad bottom-right; Screenshot+Record stacked to its left;
AUTO/RGB/NIR stacked vertically at old right-side column above the pad."""
import os
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
PKG = "com.pocketstream.app"
TMP = r"C:\RGBT\link\research\tmp"
UI_PATH = os.path.join(TMP, "uia_v165.xml")
ENV = {**os.environ, "TMP": r"C:\RGBT\link\research\tmp\adb_run", "TEMP": r"C:\RGBT\link\research\tmp\adb_run"}


def run(*args, timeout=30):
    return subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, env=ENV, timeout=timeout)


def shell(cmd, timeout=30):
    return run("shell", cmd, timeout=timeout).stdout.decode("utf-8", "replace")


def ui_root():
    shell("uiautomator dump /sdcard/uia_v165.xml")
    run("pull", "/sdcard/uia_v165.xml", UI_PATH)
    return ET.parse(UI_PATH).getroot()


def find(root, rid):
    for n in root.iter("node"):
        if (n.get("resource-id") or "") == f"{PKG}:id/{rid}":
            return n
    return None


def bounds(n):
    b = (n.get("bounds") or "").replace("[", " ").replace("]", " ").replace(",", " ").split()
    return [int(v) for v in b]


def center(n):
    x0, y0, x1, y1 = bounds(n)
    return (x0 + x1) // 2, (y0 + y1) // 2


def shot(name):
    shell(f"screencap -p /sdcard/{name}.png")
    local = os.path.join(TMP, f"{name}.png")
    run("pull", f"/sdcard/{name}.png", local)
    return local


def mad(p1, p2):
    sys.path.insert(0, r"C:\RGBT\link\research\tools")
    from png_shift import read_png
    w1, h1, b1, d1 = read_png(p1)
    w2, h2, b2, d2 = read_png(p2)
    tot = cnt = 0
    for y in range(150, 780, 10):
        base = y * w1 * b1
        for x in range(450, 1900, 10):
            i = base + x * b1
            tot += abs(((d1[i] * 3 + d1[i + 1] * 6 + d1[i + 2]) >> 4) - ((d2[i] * 3 + d2[i + 1] * 6 + d2[i + 2]) >> 4))
            cnt += 1
    return round(tot / max(1, cnt), 2)


def main():
    run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(2)
    root = ui_root()
    if find(root, "scanButton") is not None and find(root, "launchStreamButton") is not None:
        scan = find(root, "scanButton")
        if scan.get("enabled") == "true":
            x, y = center(scan)
            shell(f"input tap {x} {y}")
            time.sleep(28)
        x, y = center(find(root, "launchStreamButton"))
        shell(f"input tap {x} {y}")
    for _ in range(25):
        time.sleep(0.6)
        root = ui_root()
        if find(root, "ptzUpButton") is not None:
            break
    assert find(root, "ptzUpButton") is not None, "preview not open"
    time.sleep(3.5)

    # Single atomic UI snapshot for all bounds so coordinates are comparable.
    root = ui_root()
    ids = ["fullscreenPlayerView", "screenshotButton", "recordButton", "ptzPadContainer", "ptzUpButton", "ptzDownButton",
           "ptzLeftButton", "ptzRightButton", "ptzSpeedButton", "ptzStatusText", "modalityBar",
           "modalityAutoButton", "modalityRgbButton", "modalityNirButton"]
    bb = {}
    for rid in ids:
        n = find(root, rid)
        assert n is not None, f"missing {rid}"
        bb[rid] = bounds(n)
        print(f"{rid:22s} bounds={bb[rid]} center={center(n)}")

    pad = bb["ptzPadContainer"]
    player = bb["fullscreenPlayerView"]
    print("checks:")
    print("  pad bottom-right of player:", abs(player[2] - pad[2]) in range(40, 130), abs(player[3] - pad[3]) in range(20, 100))
    print("  pad width fixed (~146dp=438px):", 420 <= (pad[2] - pad[0]) <= 460, "actual", pad[2] - pad[0])
    print("  screenshot above record:", bb["screenshotButton"][3] <= bb["recordButton"][1] + 2)
    print("  screenshot+record left of pad:", bb["screenshotButton"][2] <= pad[0] + 2 and bb["recordButton"][2] <= pad[0] + 2)
    print("  modality right column above pad:",
          bb["modalityBar"][2] <= player[2] + 2 and bb["modalityNirButton"][3] <= pad[1] + 2)
    print("  modality top->bottom AUTO,RGB,NIR:",
          bb["modalityAutoButton"][3] <= bb["modalityRgbButton"][1] + 2 and bb["modalityRgbButton"][3] <= bb["modalityNirButton"][1] + 2)
    print("  status stays within pad width:", (bb["ptzStatusText"][2] - bb["ptzStatusText"][0]) <= (pad[2] - pad[0]) + 2)

    preview = shot("v165_preview")
    print("saved", preview)

    # Quick functional check: hold LEFT and verify status/motion, then return with RIGHT
    before = shot("v165_before")
    lx, ly = center(find(ui_root(), "ptzLeftButton"))
    run("shell", f"input swipe {lx} {ly} {lx} {ly} 1200", timeout=20)
    time.sleep(1.6)
    after = shot("v165_after_left")
    st = find(ui_root(), "ptzStatusText").get("text")
    print("after hold status:", st, "scene MAD:", mad(before, after))
    rx, ry = center(find(ui_root(), "ptzRightButton"))
    run("shell", f"input swipe {rx} {ry} {rx} {ry} 1200", timeout=20)
    time.sleep(1.5)
    print("after return status:", find(ui_root(), "ptzStatusText").get("text"))

    # Modality button check: tap AUTO, watch modalityStatus update
    ax, ay = center(find(ui_root(), "modalityAutoButton"))
    shell(f"input tap {ax} {ay}")
    time.sleep(3.0)
    print("modalityStatus after AUTO tap:", find(ui_root(), "modalityStatus").get("text"))


if __name__ == "__main__":
    main()
