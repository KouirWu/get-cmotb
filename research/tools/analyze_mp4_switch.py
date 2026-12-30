import json, os, subprocess, statistics, sys
FFMPEG = r"E:/RGBT摄像/tools/ffmpeg.exe"
FFPROBE = r"E:/RGBT摄像/vendor/ffmpeg/verified-extracted/ffmpeg-9.0.2-essentials_build/bin/ffprobe.exe"
REC = os.path.abspath(sys.argv[1]); OUTJSON = os.path.abspath(sys.argv[2])
W, H = 160, 90
p = subprocess.run([FFPROBE, "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=best_effort_timestamp_time,pict_type", "-of", "csv=p=0", REC], capture_output=True, text=True)
pts = []
for line in p.stdout.strip().splitlines():
    parts = line.split(",")
    try: pts.append(float(parts[0]))
    except Exception: pts.append(None)
p2 = subprocess.run([FFMPEG, "-v", "error", "-i", REC, "-fps_mode", "passthrough", "-vf", f"scale={W}:{H}", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"], capture_output=True)
raw = p2.stdout; n = len(raw)//(W*H*3); frames=[]
for i in range(n):
    f = raw[i*W*H*3:(i+1)*W*H*3]; rs=f[0::3]; gs=f[1::3]; bs=f[2::3]
    chroma = sum(abs(rs[j]-gs[j])+abs(gs[j]-bs[j]) for j in range(0, W*H, 7))/(len(range(0,W*H,7)))
    luma = sum(0.299*rs[j]+0.587*gs[j]+0.114*bs[j] for j in range(0, W*H, 7))/(len(range(0,W*H,7)))
    frames.append({"i": i, "chroma": round(chroma,3), "luma": round(luma,2)})
valid = [x for x in pts if x is not None]
deltas = [round(valid[i+1]-valid[i],4) for i in range(len(valid)-1)]
med = statistics.median(deltas) if deltas else None
gaps = [(i, valid[i], deltas[i]) for i in range(len(deltas)) if deltas[i] > 1.8*med or deltas[i] <= 0]
thr = 3.0
color = [fr["chroma"] > thr for fr in frames]
runs=[]
for i,c in enumerate(color):
    if not runs or runs[-1]["color"] != c:
        runs.append({"start": i, "end": i, "color": c, "min_chroma": frames[i]["chroma"], "max_chroma": frames[i]["chroma"]})
    else:
        runs[-1]["end"]=i; runs[-1]["min_chroma"]=min(runs[-1]["min_chroma"], frames[i]["chroma"]); runs[-1]["max_chroma"]=max(runs[-1]["max_chroma"], frames[i]["chroma"])
for r in runs:
    r["start_t"] = round(valid[r["start"]],3) if r["start"]<len(valid) else None
    r["end_t"] = round(valid[r["end"]],3) if r["end"]<len(valid) else None
    r["frames"] = r["end"]-r["start"]+1
out = {"file": os.path.basename(REC), "decoded_rgb_frames": len(frames), "ffprobe_frames": len(pts), "first_pts": valid[0] if valid else None,
       "last_pts": valid[-1] if valid else None, "duration_s": round(valid[-1]-valid[0],3) if valid else None,
       "median_delta_s": round(med,4) if med else None, "max_delta_s": max(deltas) if deltas else None,
       "gaps_gt_1.8x_or_nonpositive": gaps, "gap_count": len(gaps),
       "chroma_min": min(f["chroma"] for f in frames), "chroma_max": max(f["chroma"] for f in frames), "color_runs": runs}
# frames around color boundaries
bounds=sorted({r["start"] for r in runs[1:]})
around=[]
for b in bounds:
    for i in range(max(0,b-8), min(len(frames), b+9)):
        around.append({**frames[i], "t": round(valid[i],3) if i<len(valid) else None, "color": color[i]})
json.dump({"summary": out, "around_boundaries": around, "frames": [{**frames[i], "t": round(valid[i],3) if i<len(valid) else None, "color": color[i]} for i in range(len(frames))]}, open(OUTJSON,"w"), indent=1)
print(json.dumps(out, indent=2))
print("--- around boundaries (i, t, chroma, luma, color) ---")
for f in around[:60]:
    print(f["i"], f["t"], f["chroma"], f["luma"], "COLOR" if f["color"] else "B/W")
