"""One local RTSP preview of the wired C6CN. No recording or camera writes."""
import json
import queue
import threading
import time
import tkinter as tk
from datetime import datetime, timezone
from pathlib import Path
from tkinter import ttk
from urllib.parse import quote

import av

HOST = "169.254.31.179"
SECONDS = 60
av.logging.set_level(av.logging.PANIC)


def preview_image(frame):
    h = max(2, round(640 * frame.height / frame.width))
    plane = frame.reformat(width=640, height=h, format="rgb24").planes[0]
    buf = bytes(plane)
    if plane.line_size != 1920:
        buf = b"".join(buf[i:i+1920] for i in range(0, plane.line_size*h, plane.line_size))
    return f"P6\n640 {h}\n255\n".encode() + buf[:h*1920]


def measure(src, events, pictures, stop, seconds=SECONDS):
    track = src.streams.video[0]
    result = dict(codec=track.codec_context.name, frames=0, pts_missing=0,
                  pts_nonincreasing=0, corrupt=0, decode_errors=0, max_gap_ms=0)
    first = last = start = None
    begin = time.monotonic()
    next_image = next_text = 0
    for packet in src.demux(track):
        if stop.is_set() or time.monotonic() - begin > seconds + 18:
            break
        try:
            frames = packet.decode()
        except av.error.InvalidDataError:
            result["decode_errors"] += 1
            continue
        for frame in frames:
            now = time.monotonic()
            if start is None:
                start = now
                result["resolution"] = [frame.width, frame.height]
                print("First video frame decoded", result["resolution"], result["codec"], flush=True)
            result["frames"] += 1
            result["corrupt"] += int(frame.is_corrupt)
            result["elapsed_s"] = round(now - start, 3)
            if frame.pts is None or not frame.time_base:
                result["pts_missing"] += 1
            else:
                t = frame.pts * frame.time_base
                if first is None:
                    first = t
                if last is not None:
                    result["pts_nonincreasing"] += int(t <= last)
                    result["max_gap_ms"] = max(result["max_gap_ms"], round(float(t-last)*1000, 2))
                last = t
                if last > first and not (result["pts_missing"] or result["pts_nonincreasing"]):
                    result["pts_fps"] = round(float((result["frames"] - 1)/(last-first)), 2)
                    result["pts_span_s"] = round(float(last-first), 3)
                else:
                    result.pop("pts_fps", None)
            if now >= next_image and pictures.empty():
                pictures.put(preview_image(frame))
                next_image = now + 0.1
            if now >= next_text:
                events.put(("progress", dict(result)))
                next_text = now + 0.5
            if now - start >= seconds:
                return dict(result, status="sample_complete")
    return dict(result, status="stopped" if stop.is_set() else "incomplete")


def run(user, password, events, pictures, stop):
    result = {}
    try:
        prefix = "rtsp://" + quote(user, safe="") + ":" + quote(password, safe="") + "@" + HOST + ":554"
        for path in ("/h264_stream", "/ch1/main"):
            try:
                src = av.open(prefix+path, timeout=(7, 6), options={"rtsp_transport": "tcp"})
            except av.error.HTTPNotFoundError:
                if path == "/h264_stream":
                    continue
                raise
            with src:
                result = measure(src, events, pictures, stop)
                result["path"] = path
            break
    except Exception as exc:
        # Error messages from RTSP clients may contain the full connection string.
        result = {"status": "failed", "error_type": type(exc).__name__}
    result["finished_utc"] = datetime.now(timezone.utc).isoformat()
    print(json.dumps(result), flush=True)
    try:
        dest = Path(__file__).resolve().parent / "results"
        dest.mkdir(exist_ok=True)
        with (dest / f"preview-{time.time_ns()}.json").open("x", encoding="utf-8") as out:
            json.dump(result, out, indent=2)
    except OSError:
        pass
    events.put(("done", result))


def main():
    root = tk.Tk()
    root.title("萤石 C6CN · 有线直连验收")
    root.resizable(False, False)
    root.configure(bg="#f3f7fa")
    root.option_add("*Font", "{Microsoft YaHei UI} 10")
    events, pictures, stop = queue.Queue(), queue.Queue(maxsize=1), threading.Event()
    def label(text, **kwargs):
        return tk.Label(root, text=text, bg="#f3f7fa", fg="#183346", anchor="w", **kwargs)
    label("萤石  CS-C6CN-3B2WFR", font=("Microsoft YaHei UI", 15, "bold")).pack(fill="x", padx=22, pady=(18, 3))
    label(f"仅连接网线上的 {HOST}   ·   本机预览 60 秒   ·   不保存画面或密码").pack(fill="x", padx=22)
    label("请输入机身标签上的验证码。若改过密码，请用当前本地连接密码。").pack(fill="x", padx=22, pady=(4, 10))
    bar = tk.Frame(root, bg="#f3f7fa")
    bar.pack(fill="x", padx=22, pady=4)
    user = ttk.Entry(bar, width=12)
    user.insert(0, "admin")
    user.pack(side="left", padx=(0, 10))
    pw = ttk.Entry(bar, width=24, show="●", exportselection=False)
    pw.pack(side="left", padx=(0, 12))
    status = label("等待输入。点击“开始验证”后才会连接相机。", wraplength=633)
    status.pack(fill="x", padx=22, pady=(8, 13))
    img = tk.Label(root, bg="#101d26", borderwidth=0)
    def connect(event=None):
        if not pw.get() or not user.get().strip() or btn.instate(["disabled"]):
            return
        args = (user.get().strip(), pw.get(), events, pictures, stop)
        pw.delete(0, "end")
        root.after_cancel(timer)
        for w in (user, pw, btn):
            w.state(["disabled"])
        status.configure(text="正在连接相机，等待第一帧…")
        root.after(95000, close)
        threading.Thread(target=run, args=args, daemon=True).start()
    def close():
        stop.set()
        root.destroy()
    btn = ttk.Button(bar, text="开始验证", command=connect)
    btn.pack(side="left")
    ttk.Button(bar, text="关闭", command=close).pack(side="right")
    pw.bind("<Return>", connect)
    root.protocol("WM_DELETE_WINDOW", close)
    def refresh():
        if not pictures.empty():
            img.image = tk.PhotoImage(data=pictures.get(), format="PPM")
            img.configure(image=img.image)
            if not img.winfo_manager():
                img.pack(padx=22, pady=(0, 18))
        while not events.empty():
            kind, r = events.get()
            if kind == "progress" or r.get("status") == "sample_complete":
                w, h = r["resolution"]
                text = f"{w} × {h}   {r['codec']}   {r.get('pts_fps','…')} fps   {r['frames']} 帧   {r['elapsed_s']:.0f} / 60 秒"
                status.configure(text=("已完成   " if kind == "done" else "")+text)
            elif r.get("error_type") == "HTTPUnauthorizedError":
                status.configure(text="相机未接受本地登录信息。已停止，未自动重试。")
            else:
                status.configure(text="未完成取流验证。请检查连接和设备状态。")
            if kind == "done":
                root.after(6000, close)
                return
        root.after(60, refresh)
    timer = root.after(240000, close)
    root.after(60, refresh)
    root.update_idletasks()
    root.geometry(f"+{max(0,(root.winfo_screenwidth()-690)//2)}+{max(0,(root.winfo_screenheight()-610)//2)}")
    root.attributes("-topmost", True)
    root.after(1800, lambda: root.attributes("-topmost", False))
    pw.focus_set()
    print("Local password prompt ready", flush=True)
    root.mainloop()


if __name__ == "__main__":
    main()
