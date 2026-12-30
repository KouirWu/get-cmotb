"""Compare the captured RTSP frame log with the saved H.264 recording."""
import argparse
import csv
import json
import statistics
from pathlib import Path

import av


def audit(folder):
    with (folder / "frames.csv").open(encoding="utf-8-sig") as src:
        rows = list(csv.DictReader(src))
    pts = [float(row["pts_seconds"]) for row in rows]
    gaps = [1000 * (b - a) for a, b in zip(pts, pts[1:])]
    period = statistics.median(gaps)
    saved = []
    repeats = []
    corrupt = []
    previous = None
    size = 0
    with av.open(str(folder / "stream.mkv")) as video:
        stream = video.streams.video[0]
        for packet in video.demux(stream):
            size += packet.size
            for frame in packet.decode():
                saved.append(float(frame.pts * frame.time_base))
                if frame.is_corrupt:
                    corrupt.append(len(saved))
                pixels = tuple(bytes(plane)[0:plane.line_size * plane.height]
                               if plane.line_size == plane.width else
                               b"".join(memoryview(plane)[offset:offset + plane.width]
                                        for offset in range(0, plane.height * plane.line_size, plane.line_size))
                               for plane in frame.reformat(format="yuv420p").planes)
                if previous == pixels:
                    repeats.append(len(saved))
                previous = pixels
        info = dict(codec=stream.codec_context.name, width=stream.width,
                    height=stream.height, file_time_base=str(stream.time_base))
    if len(saved) != len(rows):
        raise ValueError(f"Frame count mismatch: file {len(saved)}, source {len(rows)}")
    drift = [1000 * abs((a - saved[0]) - (b - pts[0])) for a, b in zip(saved, pts)]
    clock = json.loads((folder / "recording-clock.json").read_text())
    with (folder / "switch.csv").open() as marks:
        markers = [(key, float(t) - clock["first_packet_monotonic_seconds"])
                   for key, t in csv.reader(marks)]
    candidates = []
    for index, (key, start) in enumerate(markers):
        if key not in ("testNight2", "testReturn2"):
            continue
        stop = markers[index + 1][1] if index + 1 < len(markers) else float("inf")
        mono = key == "testNight2"
        event = dict(marker=key, marker_seconds=start, command_timestamp=None,
                     response_timestamp=None, actual_transition_start_frame=None,
                     actual_transition_end_frame=None, verification_status="unverified",
                     chroma_candidate_frame=None)
        for i in range(len(rows) - 4):
            arrival = float(rows[i]["arrival_seconds"])
            if start <= arrival < stop and all(
                float(r["arrival_seconds"]) < stop and (float(r["mean_chroma"]) < 3) == mono
                for r in rows[i:i+5]
            ):
                event.update(chroma_candidate_frame=i+1, marker_to_arrival_s=arrival-start)
                break
        candidates.append(event)
    return dict(**info, frames=len(saved), source_pts_span_seconds=pts[-1]-pts[0],
                fps=(len(pts)-1)/(pts[-1]-pts[0]), video_payload_bps=round(size*8/(pts[-1]-pts[0]+period/1000)),
                max_relative_pts_error_ms=max(drift), nonincreasing_file_pts=sum(
                    b <= a for a,b in zip(saved,saved[1:])),
                corrupt_frames=corrupt, exact_adjacent_yuv_repeats=repeats,
                median_interval_ms=period, max_interval_ms=max(gaps),
                source_intervals_over_1_5x_ms={i: gap for i, gap in enumerate(gaps, 2) if gap > 1.5*period},
                source_nonincreasing_frames=[i for i,gap in enumerate(gaps,2) if gap <= 0],
                frame_index_base=1, chroma_rule="mean_chroma < 3 for mono, >= 3 for color, five consecutive frames",
                events=candidates)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    result = json.dumps(audit(args.folder), indent=2)
    dest = Path(__file__).resolve().parents[1] / "evidence" / "transition-audit"
    dest.mkdir(parents=True, exist_ok=True)
    (dest / (args.folder.name + ".json")).write_text(result, encoding="utf-8")
    print(result)
