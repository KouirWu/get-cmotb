"""Record one local RTSP session and timestamp two separately executed mode changes."""
import csv
import argparse
import getpass
import json
import math
from pathlib import Path
import queue
import statistics
import threading
import time
import tkinter as tk
import warnings
from tkinter import ttk
from urllib.parse import quote
from datetime import datetime, timezone

import av

from wired_preview import HOST, preview_image

MIN_SECONDS = 65
MAX_SECONDS = 150


def record(source, dest, state, stop, pictures, seconds=None):
    """Copy H.264 packets once, while independently decoding frames for measurements."""
    start = first_pts = last_pts = None
    preview_at = 0
    samples = []
    read_errors = 0
    corrupt_frames = 0
    packets = 0
    skipped = 0
    error = None
    limits_hit = False
    options = {"rtsp_transport": "tcp"} if seconds is None else {}
    try:
        with av.open(source, timeout=(6, 8), options=options) as src:
            track = src.streams.video[0]
            width, height = track.codec_context.width, track.codec_context.height
            codec = track.codec_context.name
            with av.open(str(dest / "stream.mkv"), "w", format="matroska") as output:
                saved = output.add_stream_from_template(track)
                waiting_from = time.monotonic()
                for packet in src.demux(track):
                    now = time.monotonic()
                    if stop.is_set() or (start is not None and now-start >= (seconds or MAX_SECONDS)):
                        limits_hit = not stop.is_set()
                        break
                    if not packet.size:
                        continue
                    if start is None:
                        if not packet.is_keyframe or packet.pts is None:
                            skipped += 1
                            if now-waiting_from > 18:
                                raise ValueError("No timestamped keyframe")
                            continue
                        start = now
                        (dest / "recording-clock.json").write_text(
                            json.dumps({"first_packet_monotonic_seconds": start,
                                        "first_packet_utc": datetime.now(timezone.utc).isoformat()}),
                            encoding="utf-8",
                        )
                        state.put(("start", now))
                    try:
                        frames = packet.decode()
                    except av.error.InvalidDataError:
                        read_errors += 1
                        frames = []
                    for frame in frames:
                        corrupt_frames += int(frame.is_corrupt)
                        pts = float(frame.pts * frame.time_base) if frame.pts is not None and frame.time_base else None
                        if pts is not None and first_pts is None:
                            first_pts = pts
                        interval = None if pts is None or last_pts is None else (pts-last_pts)*1000
                        pixels = frame.reformat(width=96, height=54, format="rgb24").planes[0]
                        image = memoryview(pixels)
                        intensity_sum = chroma_sum = 0
                        for y in range(0, 54, 3):
                            for x in range(0, 96, 3):
                                idx = y*pixels.line_size + x*3
                                a, b, c = image[idx:idx+3]
                                intensity_sum += (a*77 + b*150 + c*29)/256
                                chroma_sum += max(a, b, c)-min(a, b, c)
                        count = math.ceil(54/3)*math.ceil(96/3)
                        samples.append((len(samples)+1, now-start, pts, interval, intensity_sum/count,
                                        chroma_sum/count, int(frame.is_corrupt)))
                        last_pts = pts
                        if now >= preview_at and pictures.empty():
                            pictures.put(preview_image(frame))
                            preview_at = now + 0.14
                    packet.stream = saved
                    output.mux(packet)
                    packets += 1
    except Exception as exc:
        error = type(exc).__name__
    elapsed = time.monotonic()-start if start is not None else 0
    with (dest / "frames.csv").open("x", encoding="utf-8-sig", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["frame", "arrival_seconds", "pts_seconds", "pts_gap_ms", "mean_luma", "mean_chroma", "corrupt"])
        writer.writerows(samples)
    good_intervals = [row[3] for row in samples if row[3] is not None and row[3] > 0]
    median = statistics.median(good_intervals) if good_intervals else None
    result = {"rtsp_session_count": 1, "elapsed_seconds": round(elapsed, 3), "packets_written": packets,
              "packets_skipped_before_start": skipped, "decoded_frames": len(samples),
              "decode_errors": read_errors, "corrupt_frames": corrupt_frames,
              "missing_pts": sum(row[2] is None for row in samples),
              "nonincreasing_pts": sum(row[3] is not None and row[3] <= 0 for row in samples),
              "median_pts_gap_ms": median, "max_pts_gap_ms": max(good_intervals, default=None),
              "pts_gaps_over_2_5_periods": sum(ms > 2.5 * median for ms in good_intervals) if median else None,
              "elapsed_at_last_decoded_frame_seconds": round(samples[-1][1], 3) if samples else None,
              "ended_at_time_limit": limits_hit, "error": error}
    if start is not None:
        result.update(codec=codec, width=width, height=height)
    if packets:
        try:
            with av.open(str(dest / "stream.mkv")) as saved_video:
                result["saved_file_decoded_frames"] = sum(1 for _ in saved_video.decode(video=0))
        except av.error.FFmpegError as exc:
            result["saved_file_error"] = type(exc).__name__
    state.put(("done", result))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prompt-local", action="store_true", help="read the local password without echoing before opening the capture window")
    parser.add_argument("--headless", action="store_true", help="record during the Studio test without opening a preview window")
    args = parser.parse_args()
    initial_password = ""
    if args.prompt_local:
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            initial_password = getpass.getpass("Camera local password: ")
    if args.headless:
        if not initial_password:
            parser.error("--headless requires --prompt-local")
        dest = Path(__file__).resolve().parent / "results" / datetime.now().strftime("transition-%Y%m%d-%H%M%S-%f")
        dest.mkdir(parents=True)
        print(f"Capture directory {dest.name}", flush=True)
        stop = threading.Event()
        watcher_done = threading.Event()

        def wait_for_stop():
            while not watcher_done.wait(0.2):
                if (dest / "stop.flag").exists():
                    stop.set()
                    return

        watcher = threading.Thread(target=wait_for_stop, daemon=True)
        watcher.start()
        try:
            source = f"rtsp://admin:{quote(initial_password, safe='')}@{HOST}:554/h264_stream"
            initial_password = ""
            result = record(source, dest, queue.Queue(), stop, queue.Queue(maxsize=1))
            (dest / "report.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
            print(json.dumps(result), flush=True)
        finally:
            watcher_done.set()
        return
    root = tk.Tk()
    root.title("萤石 · 连续录像与日夜切换")
    root.option_add("*Font", "{Microsoft YaHei UI} 10")
    root.protocol("WM_DELETE_WINDOW", lambda: close())
    notices, previews = queue.Queue(), queue.Queue(maxsize=1)
    stop = threading.Event()
    run_dir = start_clock = None
    running = False
    events = []
    tk.Label(root, text="萤石 C6CN  ·  RGB → NIR → RGB", font=("Microsoft YaHei UI", 15, "bold")).pack(padx=18, pady=(14, 6))
    tk.Label(root, text="用本地密码登录。保持照明和机位不变，先记下工作室里的原日夜模式。").pack(padx=18, pady=2)
    tk.Label(root, text="在工作室依次应用白天、夜晚、白天。本窗口只负责录像和标记。").pack(padx=18, pady=2)
    login = ttk.Frame(root)
    login.pack(pady=8)
    user = ttk.Entry(login, width=14)
    user.insert(0, "admin")
    user.pack(side="left", padx=4)
    password = ttk.Entry(login, show="●", width=21, exportselection=False)
    if initial_password:
        password.insert(0, initial_password)
        initial_password = ""
    password.pack(side="left", padx=4)
    status = tk.StringVar(value="等待本地登录")
    ttk.Label(root, textvariable=status, wraplength=600).pack(padx=18, pady=4)
    img = tk.Label(root)
    controls = ttk.Frame(root)
    controls.pack(padx=18, pady=9)

    def start():
        nonlocal run_dir, running
        name, secret = user.get().strip(), password.get()
        if not name or not secret:
            return
        root.after_cancel(login_timer)
        password.delete(0, "end")
        for w in (user, password, begin_btn):
            w.configure(state="disabled")
        run_dir = Path(__file__).resolve().parent / "results" / datetime.now().strftime("transition-%Y%m%d-%H%M%S-%f")
        run_dir.mkdir(parents=True)
        login_info = f"{quote(name, safe='')}:{quote(secret, safe='')}"
        source = f"rtsp://{login_info}@{HOST}:554/h264_stream"
        running = True
        status.set("正在建立视频会话")
        print(f"Capture directory {run_dir.name}", flush=True)
        threading.Thread(target=record, args=(source, run_dir, notices, stop, previews), daemon=True).start()

    def mark(mode):
        if start_clock is not None and running:
            logged = {"user_mark": mode, "seconds_after_first_packet": round(time.monotonic()-start_clock, 3),
                      "utc": datetime.now(timezone.utc).isoformat()}
            events.append(logged)
            with (run_dir / "events.jsonl").open("a", encoding="utf-8") as out:
                print(json.dumps(logged, ensure_ascii=False), file=out)
            print("Test marker", json.dumps(logged, ensure_ascii=False), flush=True)

    def close():
        if running:
            stop.set()
            status.set("正在封装最后一帧")
        else:
            root.destroy()

    begin_btn = ttk.Button(login, text="开始录像", command=start)
    begin_btn.pack(side="left", padx=4)
    ttk.Button(controls, text="已应用夜晚", command=lambda: mark("夜晚")).pack(side="left", padx=4)
    ttk.Button(controls, text="已切回白天", command=lambda: mark("白天")).pack(side="left", padx=4)
    ttk.Button(controls, text="保存并关闭", command=close).pack(side="left", padx=4)

    def update():
        nonlocal running, start_clock
        while not notices.empty():
            kind, obj = notices.get()
            if kind == "start":
                start_clock = obj
                print("Recording started", flush=True)
            else:
                running = False
                summary = dict(obj, manual_marks=events)
                (run_dir / "report.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
                print(json.dumps(summary, ensure_ascii=False), flush=True)
                status.set(f"已保存 {obj['decoded_frames']} 帧。请把工作室的日夜模式恢复到原值。")
                root.after(15000, close)
        if start_clock is not None and running and not stop.is_set():
            status.set(f"正在录像 {time.monotonic()-start_clock:.1f} 秒。建议录满 {MIN_SECONDS} 秒后保存。")
        if not previews.empty():
            img.image = tk.PhotoImage(data=previews.get(), format="PPM")
            img.configure(image=img.image)
            if not img.winfo_manager():
                img.pack(padx=14, pady=(0, 14))
        root.after(75, update)

    root.after(75, update)
    login_timer = root.after(240000, close)
    if args.prompt_local:
        root.after(500, start)
    print("Local capture window ready", flush=True)
    root.mainloop()


if __name__ == "__main__":
    main()
