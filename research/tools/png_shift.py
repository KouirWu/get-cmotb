"""Dependency-free PNG reader + 1D profile cross-correlation for camera motion checks."""
import struct
import zlib


def read_png(path):
    data = open(path, "rb").read()
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    pos = 8
    idat = bytearray()
    while pos < len(data):
        ln = struct.unpack_from(">I", data, pos)[0]
        typ = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + ln]
        pos += 12 + ln
        if typ == b"IHDR":
            w, h, bd, ct, _, _, inter = struct.unpack(">IIBBBBB", chunk)
            assert bd == 8 and inter == 0
        elif typ == b"IDAT":
            idat.extend(chunk)
        elif typ == b"IEND":
            break
    raw = zlib.decompress(bytes(idat))
    bpp = {2: 3, 6: 4}[ct]
    stride = w * bpp
    out = bytearray(h * stride)
    prev = bytearray(stride)
    i = 0
    for y in range(h):
        ft = raw[i]
        i += 1
        line = bytearray(raw[i:i + stride])
        i += stride
        if ft == 1:
            for x in range(bpp, stride):
                line[x] = (line[x] + line[x - bpp]) & 255
        elif ft == 2:
            for x in range(stride):
                line[x] = (line[x] + prev[x]) & 255
        elif ft == 3:
            for x in range(stride):
                a = line[x - bpp] if x >= bpp else 0
                line[x] = (line[x] + ((a + prev[x]) >> 1)) & 255
        elif ft == 4:
            for x in range(stride):
                a = line[x - bpp] if x >= bpp else 0
                b = prev[x]
                c = prev[x - bpp] if x >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[x] = (line[x] + pr) & 255
        out[y * stride:(y + 1) * stride] = line
        prev = line
    return w, h, bpp, out


def profiles(path):
    w, h, bpp, b = read_png(path)
    cols_n = len(range(0, w, 4))
    col = [0] * cols_n
    ys = list(range(120, min(680, h - 450), 6))
    for y in ys:
        base = y * w * bpp
        k = 0
        for x in range(0, w, 4):
            idx = base + x * bpp
            col[k] += (b[idx] * 3 + b[idx + 1] * 6 + b[idx + 2]) >> 4
            k += 1
    col = [c / max(1, len(ys)) for c in col]
    row = []
    xs = range(500, min(1900, w - 300), 8)
    for y in range(0, h - 420, 4):
        s = 0
        base = y * w * bpp
        for x in xs:
            idx = base + x * bpp
            s += (b[idx] * 3 + b[idx + 1] * 6 + b[idx + 2]) >> 4
        row.append(s / len(xs))
    return col, row


def best_x(pa, pb, maxshift_px=900, margin_px=120):
    step = 4
    ms = maxshift_px // step
    la, lb = len(pa), len(pb)
    margin = margin_px // step
    best = None
    for s in range(-ms, ms + 1):
        x0 = max(margin, s)
        x1 = min(lb - margin, la + s)
        if x1 - x0 < 120:
            continue
        err = sum(abs(pb[j] - pa[j - s]) for j in range(x0, x1, 2)) / len(range(x0, x1, 2))
        if best is None or err < best[0]:
            best = (round(err, 1), s * step)
    return best


def best_y(pa, pb, maxshift_px=500, margin_px=40):
    step = 4
    ms = maxshift_px // step
    la, lb = len(pa), len(pb)
    margin = margin_px // step
    best = None
    for s in range(-ms, ms + 1):
        y0 = max(margin, s)
        y1 = min(lb - margin, la + s)
        if y1 - y0 < 40:
            continue
        err = sum(abs(pb[j] - pa[j - s]) for j in range(y0, y1, 2)) / len(range(y0, y1, 2))
        if best is None or err < best[0]:
            best = (round(err, 1), s * step)
    return best
