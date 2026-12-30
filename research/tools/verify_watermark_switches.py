"""Drive the installed PocketStream app by resource-id to verify both watermark switches."""
import os
import subprocess
import time
import xml.etree.ElementTree as ET

ADB = r"C:\RGBT\link\.toolchain\android-sdk\platform-tools\adb.exe"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
TMP_UI = r"C:\RGBT\link\research\tmp\uia_verify.xml"
EVID = r"C:\RGBT\link\research\evidence\osd"
PKG = "com.pocketstream.app"
ENV = {**os.environ, "TMP": r"C:\RGBT\tmp\adb_tmp", "TEMP": r"C:\RGBT\tmp\adb_tmp"}


def run(*args, check=True):
    p = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, env=ENV, timeout=30)
    if check and p.returncode != 0:
        raise RuntimeError(f"adb {args} failed: {p.stderr.decode('utf-8', 'replace')}")
    return p


def shell(cmd):
    return run("shell", cmd).stdout.decode("utf-8", "replace")


def ui_root():
    shell("uiautomator dump /sdcard/uia_verify.xml")
    run("pull", "/sdcard/uia_verify.xml", TMP_UI)
    return ET.parse(TMP_UI).getroot()


def find(root, rid=None, text=None):
    for n in root.iter("node"):
        nr = n.get("resource-id") or ""
        if rid and nr == f"{PKG}:id/{rid}":
            return n
        if text and (n.get("text") or "") == text:
            return n
    return None


def center(n):
    b = (n.get("bounds") or "").replace("[", " ").replace("]", " ").replace(",", " ")
    x0, y0, x1, y1 = [int(v) for v in b.split()]
    return (x0 + x1) // 2, (y0 + y1) // 2


def tap_node(n):
    x, y = center(n)
    shell(f"input tap {x} {y}")


def state(root, rid):
    n = find(root, rid=rid)
    if n is None:
        return None
    return (n.get("enabled") == "true", n.get("checked") == "true")


def status_text(root):
    n = find(root, rid="watermarkStatusText")
    return n.get("text") if n is not None else ""


def screenshot(name):
    png_dev = f"/sdcard/{name}.png"
    shell(f"screencap -p {png_dev}")
    local_png = os.path.join(EVID, f"{name}.png")
    run("pull", png_dev, local_png)
    print("saved", local_png)


def main():
    run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    root = ui_root()
    for _ in range(20):
        if find(root, rid="scanButton") is not None and find(root, rid="action_settings") is not None:
            break
        time.sleep(1.0)
        root = ui_root()
    print("on main:", find(root, rid="scanButton") is not None)
    assert find(root, rid="action_settings") is not None, "MainActivity not in foreground"

    # Open settings drawer via its toolbar menu item (single tap, then poll for drawer nodes).
    for attempt in range(3):
        n = find(root, rid="action_settings")
        if n is None:
            break
        tap_node(n)
        for _ in range(10):
            time.sleep(0.5)
            root = ui_root()
            if find(root, rid="timestampWatermarkSwitch") is not None:
                break
        if find(root, rid="timestampWatermarkSwitch") is not None:
            break
    assert find(root, rid="timestampWatermarkSwitch") is not None, "drawer did not open"

    # Scroll the settings scroll view until watermark controls are visible.
    for _ in range(4):
        root = ui_root()
        sv = find(root, rid="settingsScrollView")
        ip_node = find(root, rid="watermarkCameraIpInput")
        if ip_node is not None:
            b = [int(v) for v in ip_node.get("bounds").replace("[", " ").replace("]", " ").replace(",", " ").split()]
            if b[3] < 2450:
                break
        if sv is None:
            break
        sb = [int(v) for v in sv.get("bounds").replace("[", " ").replace("]", " ").replace(",", " ").split()]
        x = (sb[0] + sb[2]) // 2
        shell(f"input swipe {x} {sb[3] - 200} {x} {sb[1] + 500} 400")
        time.sleep(0.8)

    root = ui_root()
    print("ts switch before:", state(root, "timestampWatermarkSwitch"),
          "logo switch before:", state(root, "logoWatermarkSwitch"),
          "status:", status_text(root))

    # Make sure fresh state is read first.
    tap_node(find(root, rid="watermarkRefreshButton"))
    for _ in range(20):
        time.sleep(0.5)
        root = ui_root()
        ts = state(root, "timestampWatermarkSwitch")
        lg = state(root, "logoWatermarkSwitch")
        if ts and lg and ts[0] and lg[0]:
            break
    print("after refresh:", ts, lg, status_text(root))
    assert ts and lg and ts[0] and lg[0], "switches did not become ready"

    # Turn off whichever watermark is currently on.
    for rid, idx in (("timestampWatermarkSwitch", 0), ("logoWatermarkSwitch", 1)):
        root = ui_root()
        st = state(root, rid)
        if st and st[1]:
            tap_node(find(root, rid=rid))
            for _ in range(24):
                time.sleep(0.5)
                root = ui_root()
                st2 = state(root, rid)
                if st2 and st2[0] and not st2[1] and "已写入相机" in status_text(root):
                    break
            print(f"turned off {rid}:", state(root, rid), status_text(root))
            assert state(root, rid) == (True, False), f"{rid} not off"

    screenshot("app_switches_both_off")

    # Enter preview and capture clean frame.
    shell("input keyevent 4")
    for _ in range(10):
        time.sleep(0.5)
        root = ui_root()
        if find(root, rid="launchStreamButton") is not None:
            break
    assert find(root, rid="launchStreamButton") is not None, "not back on main"
    tap_node(find(root, rid="launchStreamButton"))
    for _ in range(20):
        time.sleep(0.6)
        root = ui_root()
        if find(root, rid="modalityRgbButton") is not None:
            break
    time.sleep(5)
    screenshot("preview_both_off_final")
    print("done")


if __name__ == "__main__":
    main()
