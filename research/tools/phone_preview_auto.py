"""Drive PocketStream on the phone to fullscreen preview with HUD on (or off)."""
import re, subprocess, sys, time, os
ADB = r"E:/RGBT摄像/.toolchain/android-sdk/platform-tools/adb.exe"
W = "10.19.105.130:5555"
TMP = r"E:/RGBT摄像/research/tmp"

def adb(*args, timeout=30):
    return subprocess.run([ADB, "-s", W, *args], capture_output=True, timeout=timeout)

def ui():
    adb("shell", "uiautomator dump /sdcard/ui.xml", timeout=20)
    adb("pull", "/sdcard/ui.xml", os.path.join(TMP, "auto_ui.xml"), timeout=20)
    return open(os.path.join(TMP, "auto_ui.xml"), encoding="utf-8").read()

def center(xml, rid):
    m = re.search(r'resource-id="[^"]*' + rid + r'"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if not m:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*?resource-id="[^"]*' + rid + r'"', xml)
    if not m: return None
    a, b, c, d = map(int, m.groups()); return ((a + c)//2, (b + d)//2)

def wait_for(rid, tries=20, swipe=False):
    for i in range(tries):
        x = ui(); c = center(x, rid)
        if c: return x, c
        if swipe and i in (3, 7): adb("shell", "input swipe 600 1900 600 500 300")
        time.sleep(0.7)
    return None, None

def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "open"
    adb("shell", "am force-stop com.pocketstream.app")
    adb("logcat", "-c")
    r = adb("shell", "am start -n com.pocketstream.app/.MainActivity")
    time.sleep(3)
    if mode == "open":
        x, c = wait_for("scanButton")
        if not c: print("no scanButton"); return 1
        print("tap CONNECT", c); adb("shell", f"input tap {c[0]} {c[1]}")
        time.sleep(13)
        x, c = wait_for("launchStreamButton", tries=8, swipe=True)
        if not c: print("no stream button"); return 1
        print("tap STREAM", c); adb("shell", f"input tap {c[0]} {c[1]}")
        time.sleep(8)
    x, c = wait_for("modalityStatus", tries=10)
    if not c: print("no modalityStatus"); return 1
    print("long-press status", c); adb("shell", f"input swipe {c[0]} {c[1]} {c[0]} {c[1]} 800")
    time.sleep(1)
    print("done")
    return 0

if __name__ == "__main__":
    sys.exit(main())
