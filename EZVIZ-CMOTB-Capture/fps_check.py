"""Measure the wired camera's encoded timestamps using one RTSP connection."""
import argparse
import getpass
import json
import statistics
import time
import warnings
from pathlib import Path
from urllib.parse import quote

import av

from wired_preview import HOST


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, choices=range(10, 61), default=20)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        password = getpass.getpass("Camera local password: ")
    av.logging.set_level(av.logging.PANIC)
    url = f"rtsp://admin:{quote(password, safe='')}@{HOST}:554/h264_stream"
    timestamps = []
    errors = corrupt = missing = 0
    with av.open(url, timeout=(6, 7), options={"rtsp_transport": "tcp"}) as source:
        password = url = ""
        video = source.streams.video[0]
        start = time.monotonic()
        report = {"codec": video.codec_context.name,
                  "advertised_fps": float(video.average_rate) if video.average_rate else None}
        for packet in source.demux(video):
            try:
                frames = packet.decode()
            except av.error.InvalidDataError:
                errors += 1
                continue
            for frame in frames:
                report["resolution"] = [frame.width, frame.height]
                corrupt += int(frame.is_corrupt)
                if frame.pts is None or not frame.time_base:
                    missing += 1
                else:
                    timestamps.append(float(frame.pts * frame.time_base))
            if time.monotonic() - start >= args.seconds:
                break
        elapsed = time.monotonic() - start
    intervals = [b - a for a, b in zip(timestamps, timestamps[1:])]
    positive = [gap for gap in intervals if gap > 0]
    span = timestamps[-1] - timestamps[0] if len(timestamps) > 1 else 0
    report.update(valid_timestamp_frames=len(timestamps), missing_timestamp_frames=missing,
                  timestamp_span_s=span, elapsed_s=elapsed, decode_errors=errors, corrupt=corrupt,
                  nonincreasing_timestamps=sum(gap <= 0 for gap in intervals),
                  source_average_fps=(len(timestamps) - 1) / span if span > 0 else None,
                  median_gap_ms=statistics.median(positive) * 1000 if positive else None,
                  max_gap_ms=max(positive) * 1000 if positive else None)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x", encoding="utf-8") as out:
        json.dump(report, out, indent=2)
    print(json.dumps(report), flush=True)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        # Library exceptions can include connection credentials.
        print("FPS check stopped", type(exc).__name__)
        raise SystemExit(1)
