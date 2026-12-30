"""Compile PtzTestMain.java -> DEX -> push to phone -> run via app_process (native TCP sockets)."""
import json
import os
import re
import collections
import shutil
import subprocess
import sys

JAVA_HOME = r"C:\RGBT\jdk\jdk-21"
SDK = r"C:\RGBT\link\.toolchain\android-sdk"
ADB = os.path.join(SDK, "platform-tools", "adb.exe")
JAVAC = os.path.join(JAVA_HOME, "bin", "javac.exe")
JAR = os.path.join(JAVA_HOME, "bin", "jar.exe")
D8 = os.path.join(SDK, "build-tools", "35.0.0", "d8.bat")
ANDROID_JAR = os.path.join(SDK, "platforms", "android-35", "android.jar")
WORK = r"C:\RGBT\link\research\build_ptz_java"
OUT_EVID = r"C:\RGBT\link\research\evidence\ptz\java"
SERIAL = os.environ.get("PHONE_SERIAL", "192.168.137.43:5555")
ENV = {**os.environ, "TMP": r"C:\RGBT\link\research\tmp\adb_run", "TEMP": r"C:\RGBT\link\research\tmp\adb_run", "JAVA_HOME": JAVA_HOME}


def get_code():
    p = r"C:\Users\KouirWu\.workbuddy\projects\e-RGBT摄像\f82f5a00-71ae-4925-be9c-aeafa7a77cee.jsonl"
    pat = re.compile(r'EZVIZ_VERIFY_CODE=\\?"([A-Z]{6})\\?"')
    cnt = collections.Counter()

    def walk(o):
        if isinstance(o, str):
            for m in pat.finditer(o):
                cnt[m.group(1)] += 1
        elif isinstance(o, dict):
            for v in o.values():
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)

    for line in open(p, encoding="utf-8"):
        try:
            walk(json.loads(line))
        except Exception:
            pass
    return cnt.most_common(1)[0][0]


def main():
    import time as _t
    run_id = str(int(_t.time()))
    cdir = os.path.join(WORK, "classes_" + run_id)
    ddir = os.path.join(WORK, "dex_" + run_id)
    os.makedirs(cdir, exist_ok=True)
    os.makedirs(ddir, exist_ok=True)
    os.makedirs(OUT_EVID, exist_ok=True)

    src_path = os.path.join(r"C:\RGBT\link\research\tools\java_ptz", "PtzTestMain.java")
    subprocess.run([JAVAC, "-encoding", "UTF-8", "-d", cdir, src_path], env=ENV, check=True)
    jar_path = os.path.join(WORK, "ptz_" + run_id + ".jar")
    subprocess.run([JAR, "cf", jar_path, "-C", cdir, "."], env=ENV, check=True)
    subprocess.run(["cmd", "/c", D8, "--min-api", "26", "--lib", ANDROID_JAR, "--output", ddir, jar_path],
                   env=ENV, check=True)
    dex = os.path.join(ddir, "classes.dex")
    print("dex size", os.path.getsize(dex))

    subprocess.run([ADB, "-s", SERIAL, "push", dex, "/data/local/tmp/ptz_test.dex"], env=ENV, check=True)
    code = get_code()
    extra = " ".join(sys.argv[1:]) if len(sys.argv) > 1 else ""
    cmd = f"CLASSPATH=/data/local/tmp/ptz_test.dex EZVIZ_VERIFY_CODE='{code}' app_process / PtzTestMain {extra}".strip()
    p = subprocess.run([ADB, "-s", SERIAL, "shell", cmd], env=ENV, capture_output=True, text=True, timeout=180)
    print("app_process rc=", p.returncode)
    print(p.stdout)
    if p.stderr.strip():
        print("stderr:", p.stderr[:500])

    # Pull screenshots
    ls = subprocess.run([ADB, "-s", SERIAL, "shell", "ls /sdcard/jptz_*.png"], env=ENV, capture_output=True, text=True, check=True)
    for dev in ls.stdout.split():
        name = os.path.basename(dev.strip())
        subprocess.run([ADB, "-s", SERIAL, "pull", dev.strip(), os.path.join(OUT_EVID, name)], env=ENV, check=True, capture_output=True)
    print("pulled screenshots")


if __name__ == "__main__":
    main()
