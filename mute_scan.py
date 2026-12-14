"""
Does pressing mute leave a mark in the recording we can find without
downloading the video?

Every MP4 has an index ("moov" box) listing the size of every audio frame.
Silent/muted audio frames are tiny, so a mute->unmute press should show up as
a short run of tiny frames. This script fetches ONLY the index of each clip
(using HTTP Range requests, ~100 KB instead of ~40 MB) and prints a timeline
of quiet stretches. Read-only: it never changes anything on the camera.

On the dash cam Wi-Fi:
    python mute_scan.py               # newest 5 front clips
    python mute_scan.py 10            # newest 10 front clips
    python mute_scan.py 5 --rear      # rear camera instead
Or on a clip you already have:
    python mute_scan.py --file 20250101120000_0060.mp4
"""
import json
import os
import struct
import sys
import urllib.request

HOST = "http://193.168.0.1"
HERE = os.path.dirname(os.path.abspath(__file__))
REPORT = open(os.path.join(HERE, "mute_report.txt"), "w", encoding="utf-8")
QUIET_FRAME_BYTES = 40  # AAC frames of digital silence are usually < 20 bytes


def log(s=""):
    REPORT.write(s + "\n")
    REPORT.flush()
    enc = sys.stdout.encoding or "utf-8"
    print(s.encode(enc, "replace").decode(enc, "replace"), flush=True)


class Remote:
    def __init__(self, url):
        self.url = url
        self.fetched = 0

    def read(self, offset, length):
        req = urllib.request.Request(self.url, headers={"Range": f"bytes={offset}-{offset + length - 1}"})
        with urllib.request.urlopen(req, timeout=15) as r:
            if r.status != 206:
                raise IOError(f"camera ignored Range request (HTTP {r.status})")
            total = int(r.headers["Content-Range"].rsplit("/", 1)[1])
            data = r.read()
        self.fetched += len(data)
        return data, total


class Local:
    def __init__(self, path):
        self.f = open(path, "rb")
        self.size = os.path.getsize(path)
        self.fetched = 0

    def read(self, offset, length):
        self.f.seek(offset)
        data = self.f.read(length)
        self.fetched += len(data)
        return data, self.size


def find_moov(src):
    """Walk top-level boxes, skipping the big media data, and return moov bytes."""
    offset, total, seen = 0, None, []
    while total is None or offset < total:
        head, total = src.read(offset, 16)
        if len(head) < 8:
            break
        size, kind = struct.unpack(">I4s", head[:8])
        kind = kind.decode("latin-1")
        hdr = 8
        if size == 1:
            size = struct.unpack(">Q", head[8:16])[0]
            hdr = 16
        elif size == 0:
            size = total - offset
        seen.append(kind)
        if kind == "moov":
            data, _ = src.read(offset, size)
            return data[hdr:], seen
        if size < hdr:
            break
        offset += size
    return None, seen


def boxes(buf, start=0, end=None):
    end = len(buf) if end is None else end
    i = start
    while i + 8 <= end:
        size, kind = struct.unpack(">I4s", buf[i:i + 8])
        hdr = 8
        if size == 1:
            size = struct.unpack(">Q", buf[i + 8:i + 16])[0]
            hdr = 16
        elif size == 0:
            size = end - i
        if size < hdr:
            return
        yield kind.decode("latin-1"), i + hdr, i + size
        i += size


def child(buf, s, e, path):
    for kind, cs, ce in boxes(buf, s, e):
        if kind == path[0]:
            return (cs, ce) if len(path) == 1 else child(buf, cs, ce, path[1:])
    return None


def audio_track(moov):
    """Returns (timescale, [durations], [sizes]) for the sound track, or None."""
    for kind, s, e in boxes(moov):
        if kind != "trak":
            continue
        hdlr = child(moov, s, e, ["mdia", "hdlr"])
        if not hdlr or moov[hdlr[0] + 8:hdlr[0] + 12] != b"soun":
            continue
        mdhd = child(moov, s, e, ["mdia", "mdhd"])
        version = moov[mdhd[0]]
        ts_off = mdhd[0] + (20 if version == 1 else 12)
        timescale = struct.unpack(">I", moov[ts_off:ts_off + 4])[0]
        stbl = ["mdia", "minf", "stbl"]
        stts = child(moov, s, e, stbl + ["stts"])
        stsz = child(moov, s, e, stbl + ["stsz"])
        n = struct.unpack(">I", moov[stts[0] + 4:stts[0] + 8])[0]
        durs = []
        for k in range(n):
            cnt, d = struct.unpack(">II", moov[stts[0] + 8 + 8 * k:stts[0] + 16 + 8 * k])
            durs += [d] * cnt
        fixed, count = struct.unpack(">II", moov[stsz[0] + 4:stsz[0] + 12])
        if fixed:
            sizes = [fixed] * count
        else:
            sizes = list(struct.unpack(f">{count}I", moov[stsz[0] + 12:stsz[0] + 12 + 4 * count]))
        return timescale, durs, sizes, (s, e)
    return None


def _desc(buf, p):
    """Reads an MPEG-4 descriptor header: returns (tag, payload start, length)."""
    tag = buf[p]
    p += 1
    ln = 0
    for _ in range(4):
        b = buf[p]
        p += 1
        ln = (ln << 7) | (b & 0x7F)
        if not b & 0x80:
            break
    return tag, p, ln


def audio_layout(moov, s, e):
    """Where each audio frame lives in the file, plus the AAC config for decoding."""
    stbl = ["mdia", "minf", "stbl"]
    stsc = child(moov, s, e, stbl + ["stsc"])
    stco = child(moov, s, e, stbl + ["stco"])
    co64 = child(moov, s, e, stbl + ["co64"])
    stsd = child(moov, s, e, stbl + ["stsd"])
    if stco:
        n = struct.unpack(">I", moov[stco[0] + 4:stco[0] + 8])[0]
        offsets = list(struct.unpack(f">{n}I", moov[stco[0] + 8:stco[0] + 8 + 4 * n]))
    else:
        n = struct.unpack(">I", moov[co64[0] + 4:co64[0] + 8])[0]
        offsets = list(struct.unpack(f">{n}Q", moov[co64[0] + 8:co64[0] + 8 + 8 * n]))
    m = struct.unpack(">I", moov[stsc[0] + 4:stsc[0] + 8])[0]
    runs = [struct.unpack(">III", moov[stsc[0] + 8 + 12 * k:stsc[0] + 20 + 12 * k]) for k in range(m)]
    per_chunk = []
    for ci in range(1, len(offsets) + 1):
        per_chunk.append(max((r for r in runs if r[0] <= ci), key=lambda r: r[0])[1])
    # AudioSpecificConfig from esds: ES_Descriptor > DecoderConfig > DecoderSpecificInfo
    i = moov.find(b"esds", stsd[0], stsd[1])
    p = i + 8  # skip type + version/flags
    _, p, _ = _desc(moov, p)          # 0x03 ES_Descriptor
    flags = moov[p + 2]
    p += 3
    if flags & 0x80:
        p += 2
    if flags & 0x40:
        p += 1 + moov[p]
    if flags & 0x20:
        p += 2
    _, p, _ = _desc(moov, p)          # 0x04 DecoderConfigDescriptor
    p += 13
    _, p, ln = _desc(moov, p)         # 0x05 DecoderSpecificInfo
    asc = moov[p:p + ln]
    return offsets, per_chunk, asc


def adts_header(asc, length):
    profile = (asc[0] >> 3) - 1
    freq = ((asc[0] & 7) << 1) | (asc[1] >> 7)
    ch = (asc[1] >> 3) & 0xF
    L = length + 7
    return bytes([
        0xFF, 0xF1,
        ((profile & 3) << 6) | ((freq & 0xF) << 2) | ((ch >> 2) & 1),
        ((ch & 3) << 6) | ((L >> 11) & 3),
        (L >> 3) & 0xFF,
        ((L & 7) << 5) | 0x1F,
        0xFC,
    ])


def decoded_loudness(src, moov, trak, sizes):
    """Fetches only the audio frames, decodes them with ffmpeg, returns dBFS per second."""
    import array
    import math
    import shutil
    import subprocess
    if not shutil.which("ffmpeg"):
        return None, "ffmpeg not found, so only frame sizes were checked"
    offsets, per_chunk, asc = audio_layout(moov, *trak)
    out = bytearray()
    k = 0
    for off, n in zip(offsets, per_chunk):
        chunk_sizes = sizes[k:k + n]
        k += n
        data, _ = src.read(off, sum(chunk_sizes))
        p = 0
        for sz in chunk_sizes:
            out += adts_header(asc, sz) + data[p:p + sz]
            p += sz
    rate = 8000
    pcm = subprocess.run(
        ["ffmpeg", "-v", "error", "-f", "aac", "-i", "pipe:0", "-f", "s16le", "-ac", "1", "-ar", str(rate), "pipe:1"],
        input=bytes(out), capture_output=True,
    ).stdout
    samples = array.array("h")
    samples.frombytes(pcm[: len(pcm) // 2 * 2])
    db = []
    for i in range(0, len(samples) - rate // 2, rate):
        sec = samples[i:i + rate]
        rms = math.sqrt(sum(x * x for x in sec) / len(sec)) if sec else 0
        db.append(20 * math.log10(rms / 32768) if rms > 0 else -120.0)
    return db, None


def analyse(name, src):
    moov, seen = find_moov(src)
    if moov is None:
        log(f"{name}: no index found (top-level boxes: {seen}) - possibly a fragmented MP4")
        return
    tr = audio_track(moov)
    if tr is None:
        log(f"{name}: NO AUDIO TRACK (mic was muted for the whole clip?)  [fetched {src.fetched/1e3:.0f} KB]")
        return
    timescale, durs, sizes, trak = tr
    # Per-second average audio frame size.
    per_sec = {}
    t = 0
    for d, sz in zip(durs, sizes):
        sec = int(t / timescale)
        per_sec.setdefault(sec, []).append(sz)
        t += d
    full = max(len(v) for v in per_sec.values())
    # Ignore a part-second at the very end (too few frames to judge).
    avg = {s: sum(v) / len(v) for s, v in per_sec.items() if len(v) >= full // 2}
    quiet = [s for s, a in avg.items() if a < QUIET_FRAME_BYTES]
    typical = sorted(avg.values())[len(avg) // 2] if avg else 0
    log(f"{name}: {len(sizes)} audio frames, typical {typical:.0f} B/frame, "
        f"index {src.fetched/1e3:.0f} KB fetched")
    # Group quiet seconds into runs.
    runs, start = [], None
    for s in sorted(avg):
        if s in quiet and start is None:
            start = s
        if s not in quiet and start is not None:
            runs.append((start, s - 1))
            start = None
    if start is not None:
        runs.append((start, max(avg)))
    for a, b in runs:
        log(f"    QUIET {a // 60}:{a % 60:02d} - {b // 60}:{b % 60:02d}  ({b - a + 1}s)")
    # Compact per-second sparkline so we can eyeball it.
    bars = " .:-=+*#%@"
    line = "".join(bars[min(9, int(avg[s] / max(typical, 1) * 5))] for s in sorted(avg))
    log(f"    frame sizes per second: |{line}|")

    # Frame sizes can't show silence if the encoder pads to a fixed bitrate,
    # so decode the actual audio and measure it.
    db, why = decoded_loudness(src, moov, trak, sizes)
    if db is None:
        log(f"    ({why})")
        return
    shades = " .:-=+*#%@"
    spark = "".join(shades[max(0, min(9, int((d + 90) / 8)))] for d in db)
    log(f"    decoded loudness (dBFS, -90 blank .. -18 @): |{spark}|  "
        f"[{src.fetched/1e6:.1f} MB fetched in total]")
    quiet = [i for i, d in enumerate(db) if d < -60]
    qruns, start = [], None
    for i in range(len(db) + 1):
        if i in quiet and start is None:
            start = i
        if i not in quiet and start is not None:
            qruns.append((start, i - 1))
            start = None
    for a, b in qruns:
        log(f"    SILENT {a // 60}:{a % 60:02d} - {b // 60}:{b % 60:02d}  ({b - a + 1}s, "
            f"min {min(db[a:b + 1]):.0f} dBFS)")
    log(f"    loudest {max(db):.0f} dBFS, quietest {min(db):.0f} dBFS, median {sorted(db)[len(db) // 2]:.0f} dBFS")


def main():
    args = sys.argv[1:]
    if "--file" in args:
        path = args[args.index("--file") + 1]
        analyse(os.path.basename(path), Local(path))
        return
    rear = "--rear" in args
    nums = [a for a in args if a.isdigit()]
    count = int(nums[0]) if nums else 5
    cmd = "APP_PlaybackListReq_RearCam" if rear else "APP_PlaybackListReq"
    with urllib.request.urlopen(f"{HOST}/vcam/cmd.cgi?cmd={cmd}", timeout=15) as r:
        o = json.loads(r.read())
    files = json.loads(o["data"])["file"]
    # Skip the newest clip: it's still being recorded.
    for f in files[1:count + 1]:
        try:
            analyse(f["name"], Remote(f"{HOST}/{f['name']}"))
        except Exception as e:  # noqa: BLE001
            log(f"{f['name']}: error {e!r}")


if __name__ == "__main__":
    if "--file" not in sys.argv:
        sys.path.insert(0, HERE)
        from camcheck import ensure_camera
        ensure_camera()
    try:
        main()
    except Exception:  # noqa: BLE001
        import traceback
        log("\n[Crashed]\n" + traceback.format_exc())
    finally:
        REPORT.close()
        print(f"\nReport saved to: {os.path.join(HERE, 'mute_report.txt')}")
