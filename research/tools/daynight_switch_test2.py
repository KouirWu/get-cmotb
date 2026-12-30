"""Bidirectional switch test: DAY (color) -> NIGHT (B/W) -> DAY -> AUTO on one continuous RTSP recording."""
import base64, hashlib, json, os, subprocess, sys, time
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera, MODE_DAY, MODE_NIGHT, MODE_AUTO
HOST="169.254.31.179"; LOCAL_IP="169.254.31.178"; CODE=os.environ["EZVIZ_VERIFY_CODE"]
FFMPEG=r"E:/RGBT摄像/tools/ffmpeg.exe"
OUT=os.path.join(os.path.dirname(__file__),"..","evidence","daynight_switch2"); REC=os.path.join(OUT,"recording.mkv")
cam=LegacyEzvizCamera(HOST,LOCAL_IP,CODE); t0=time.monotonic(); events={"actions":[],"reads":[]}
def rel(): return round(time.monotonic()-t0,3)
baseline=cam.read_camera_param(); events["baseline_mode"]=baseline[72]
open(os.path.join(OUT,"camera_param_before.bin"),"wb").write(baseline)
url=f"rtsp://admin:{CODE}@{HOST}:554/h264_stream"
logf=open(os.path.join(OUT,"ffmpeg.log"),"wb")
proc=subprocess.Popen([FFMPEG,"-hide_banner","-loglevel","warning","-rtsp_transport","tcp","-i",url,"-map","0:v:0","-c","copy","-f","matroska","-y",REC],stdin=subprocess.PIPE,stdout=logf,stderr=logf)
plan=[(6.0,"force_day_1",MODE_DAY),(14.0,"force_night",MODE_NIGHT),(12.0,"force_day_2",MODE_DAY),(6.5,"restore_auto",MODE_AUTO),(9.0,"final_read",None)]
restored=False
def act(label,target):
    ts=rel()
    try:
        after=cam.set_day_night_mode(target); ok=after[72]==target
        events["actions"].append({"t_request":ts,"t_done":rel(),"label":label,"target_mode":target,"readback_mode":after[72],"readback_ok":ok,"error":None})
        return ok
    except Exception as e:
        events["actions"].append({"t_request":ts,"t_done":rel(),"label":label,"target_mode":target,"readback_mode":None,"readback_ok":False,"error":f"{type(e).__name__}: {e}"})
        return False
try:
    for wait_s,label,target in plan:
        time.sleep(wait_s)
        if target is None:
            raw=cam.read_camera_param(); events["reads"].append({"t":rel(),"label":"final","mode":raw[72],"sha":hashlib.sha256(raw).hexdigest()[:16]}); break
        if act(label,target) and target==MODE_AUTO: restored=True
finally:
    if not restored:
        try: events["emergency_restore_mode"]=cam.set_day_night_mode(MODE_AUTO)[72]
        except Exception as e: events["emergency_restore_error"]=str(e)
    events["recording_stop_t"]=rel()
    try: proc.stdin.write(b"q\n"); proc.stdin.flush()
    except Exception: pass
    try: proc.wait(timeout=15)
    except subprocess.TimeoutExpired: proc.kill(); proc.wait()
    logf.close(); events["ffmpeg_returncode"]=proc.returncode
    final=cam.read_camera_param(); events["final_mode"]=final[72]; events["final_record_equals_baseline"]= final==baseline
    json.dump(events,open(os.path.join(OUT,"switch_events.json"),"w",encoding="utf-8"),ensure_ascii=False,indent=2)
print(json.dumps(events,ensure_ascii=False,indent=2))
