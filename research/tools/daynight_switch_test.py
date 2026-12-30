"""Active day/night switching test on CS-C6CN-3B2WFR with continuous RTSP recording.

Records the same RTSP session throughout; the only device writes are the day/night
mode byte within the full 152-byte camera param record (read-modify-write + readback),
and AUTO (2) is restored at the end.
"""
import json, os, subprocess, sys, threading, time
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera, MODE_DAY, MODE_NIGHT, MODE_AUTO

HOST = "169.254.31.179"; LOCAL_IP = "169.254.31.178"
CODE = os.environ["EZVIZ_VERIFY_CODE"]
FFMPEG = r"E:/RGBT摄像/tools/ffmpeg.exe"
OUT = os.path.join(os.path.dirname(__file__), "..", "evidence", "daynight_switch")
REC = os.path.join(OUT, "recording.mkv")
EVENTS = os.path.join(OUT, "switch_events.json")
LOG = os.path.join(OUT, "ffmpeg.log")

cam = LegacyEzvizCamera(HOST, LOCAL_IP, CODE)
t0 = time.monotonic()
events = {"host": HOST, "started_at": time.strftime("%Y-%m-%d %H:%M:%S"), "t0_monotonic": t0, "actions": [], "reads": []}

def rel(): return round(time.monotonic() - t0, 3)

def record_read(label, raw, ts):
    events["reads"].append({"t": ts, "label": label, "mode": raw[72], "record_sha256": __import__("hashlib").sha256(raw).hexdigest()[:16]})

# initial backup (read-only)
baseline = cam.read_camera_param()
events["baseline_mode"] = baseline[72]
events["baseline_b64"] = __import__("base64").b64encode(baseline).decode()
open(os.path.join(OUT, "camera_param_baseline.bin"), "wb").write(baseline)

url = f"rtsp://admin:{CODE}@{HOST}:554/h264_stream"
cmd = [FFMPEG, "-hide_banner", "-loglevel", "warning", "-rtsp_transport", "tcp", "-i", url,
       "-map", "0:v:0", "-c", "copy", "-f", "matroska", "-y", REC]
logf = open(LOG, "wb")
proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=logf, stderr=logf)
events["recording_start_t"] = rel()

plan = [  # (wait_before, label, target_mode)
    (9.0, "force_day", MODE_DAY),
    (13.0, "force_night", MODE_NIGHT),
    (16.0, "restore_auto", MODE_AUTO),
    (13.0, "final_read", None),
]
restored = False
try:
    events["baseline_read_t"] = rel(); record_read("baseline_after_rec_start", cam.read_camera_param(), events["baseline_read_t"])
    for wait_s, label, target in plan:
        time.sleep(wait_s)
        if target is None:
            ts = rel(); raw = cam.read_camera_param(); record_read("final", raw, ts); break
        ts = rel()
        try:
            after = cam.set_day_night_mode(target)
            ok = after[72] == target
            if target == MODE_AUTO and ok: restored = True
            events["actions"].append({"t_request": ts, "t_done": rel(), "label": label, "target_mode": target,
                                       "readback_mode": after[72], "readback_ok": ok, "error": None})
        except Exception as e:
            events["actions"].append({"t_request": ts, "t_done": rel(), "label": label, "target_mode": target,
                                       "readback_mode": None, "readback_ok": False, "error": f"{type(e).__name__}: {e}"})
finally:
    try:
        if not restored:
            after = cam.set_day_night_mode(MODE_AUTO)
            events["emergency_restore"] = {"mode": after[72]}
    except Exception as e:
        events["emergency_restore_error"] = f"{type(e).__name__}: {e}"
    events["recording_stop_t"] = rel()
    try:
        proc.stdin.write(b"q\n"); proc.stdin.flush()
    except Exception:
        pass
    try:
        proc.wait(timeout=15)
    except subprocess.TimeoutExpired:
        proc.kill(); proc.wait(timeout=5)
    logf.close()
    events["ffmpeg_returncode"] = proc.returncode
    final = cam.read_camera_param()
    events["final_mode"] = final[72]
    events["finished_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
    json.dump(events, open(EVENTS, "w", encoding="utf-8"), ensure_ascii=False, indent=2)

print(json.dumps({k: v for k, v in events.items() if k not in ("baseline_b64",)}, ensure_ascii=False, indent=2)[:3000])
