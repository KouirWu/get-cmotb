import json, os, subprocess, statistics, sys
FFMPEG = r"E:/RGBT摄像/tools/ffmpeg.exe"
FFPROBE = r"E:/RGBT摄像/vendor/ffmpeg/verified-extracted/ffmpeg-9.0.2-essentials_build/bin/ffprobe.exe"
REC = os.path.join(os.path.dirname(__file__), "..", "evidence", sys.argv[1] if len(sys.argv) > 1 else "daynight_switch", "recording.mkv")
W, H = 160, 90

# 1) decoded frame timestamps from ffprobe (decode frames)
p = subprocess.run([FFPROBE, "-v", "error", "-select_streams", "v:0", "-show_entries",
                    "frame=best_effort_timestamp_time,pict_type", "-of", "csv=p=0", REC], capture_output=True, text=True)
pts = []; pict = []
for line in p.stdout.strip().splitlines():
    parts = line.split(",")
    try:
        pts.append(float(parts[0]))
    except Exception:
        pts.append(None)
    pict.append(parts[1] if len(parts) > 1 else "")
# 2) decode rgb24 at low res
p2 = subprocess.run([FFMPEG, "-v", "error", "-i", REC, "-vf", f"scale={W}:{H}", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"], capture_output=True)
raw = p2.stdout
n = len(raw) // (W * H * 3)
frames = []
for i in range(n):
    f = raw[i*W*H*3:(i+1)*W*H*3]
    rs = f[0::3]; gs = f[1::3]; bs = f[2::3]
    chroma = sum(abs(rs[j] - gs[j]) + abs(gs[j] - bs[j]) for j in range(0, W*H, 7)) / (W*H/7)
    luma = sum((rs[j]*0.299 + gs[j]*0.587 + bs[j]*0.114) for j in range(0, W*H, 7)) / (W*H/7)
    frames.append({"i": i, "chroma": round(chroma, 3), "luma": round(luma, 2)})

valid_pts = [x for x in pts if x is not None]
deltas = [round(valid_pts[i+1]-valid_pts[i], 4) for i in range(len(valid_pts)-1)]
med = statistics.median(deltas)
big = [(i, valid_pts[i], deltas[i]) for i in range(len(deltas)) if deltas[i] > 1.8*med or deltas[i] <= 0]
# color detection: threshold midway between B&W noise and color floor
color = [fr["chroma"] > 3.0 for fr in frames]
runs = []
for i, c in enumerate(color):
    if not runs or runs[-1]["color"] != c:
        runs.append({"start": i, "end": i, "color": c, "min_chroma": frames[i]["chroma"], "max_chroma": frames[i]["chroma"]})
    else:
        runs[-1]["end"] = i
        runs[-1]["min_chroma"] = min(runs[-1]["min_chroma"], frames[i]["chroma"])
        runs[-1]["max_chroma"] = max(runs[-1]["max_chroma"], frames[i]["chroma"])
for r in runs:
    r["start_t"] = round(valid_pts[r["start"]], 3) if r["start"] < len(valid_pts) else None
    r["end_t"] = round(valid_pts[r["end"]], 3) if r["end"] < len(valid_pts) else None
    r["frames"] = r["end"] - r["start"] + 1
out = {
    "decoded_frames": len(frames), "probed_frames": len(pts), "pts_valid": len(valid_pts),
    "first_pts": valid_pts[0] if valid_pts else None, "last_pts": valid_pts[-1] if valid_pts else None,
    "median_delta_s": round(med, 4), "max_delta_s": max(deltas) if deltas else None,
    "delta_gt_1.8x_median": big[:20], "delta_count": len(big),
    "chroma_min": min(f["chroma"] for f in frames), "chroma_max": max(f["chroma"] for f in frames),
    "color_runs": runs,
    "frames_around_transitions": [],
}
# dump frames around each color boundary (+-25)
bounds = set()
for r in runs[1:]:
    bounds.add(r["start"])
for b in sorted(bounds):
    for i in range(max(0, b-12), min(len(frames), b+13)):
        out["frames_around_transitions"].append({**frames[i], "t": round(valid_pts[i], 3) if i < len(valid_pts) else None, "color": color[i]})
json.dump({"summary": out, "frames": [{**frames[i], "t": round(valid_pts[i], 3) if i < len(valid_pts) else None, "color": color[i]} for i in range(len(frames))]},
          open(os.path.join(os.path.dirname(REC), "video_analysis.json"), "w"), indent=1)
print(json.dumps({k: v for k, v in out.items() if k != "frames_around_transitions"}, indent=2))
print("--- around transitions (i, t, chroma, luma, color) ---")
for f in out["frames_around_transitions"][:80]:
    print(f["i"], f["t"], f["chroma"], f["luma"], "COLOR" if f["color"] else "B/W")
