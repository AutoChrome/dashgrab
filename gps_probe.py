"""
Where does the Halo Pro keep its GPS track? Read-only probe.

Checks three places:
  1. the camera's GPS commands (file lists, track info, GPS state)
  2. the /current.gpx and /current.gsn files other DDPai cameras serve
  3. inside the MP4 recordings themselves (extra tracks, metadata, NMEA text)

Everything it finds is saved under captures/gps/ (which git ignores, as it
contains your locations) and summarised in gps_report.txt.

On the dash cam Wi-Fi, ideally after a short drive:
    python gps_probe.py
"""
import json
import os
import re
import struct
import sys
import traceback
import urllib.error
import urllib.request

HOST = "http://193.168.0.1"
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "captures", "gps")
os.makedirs(OUT, exist_ok=True)
_report = open(os.path.join(HERE, "gps_report.txt"), "w", encoding="utf-8")

# Read-only queries only: names are Get/Req/Query. Nothing that sets or clears.
COMMANDS = [
    "API_GetGpsState",
    "API_GpsFileListReq",
    "API_TrackQueryInfo",
    "API_GsnFileListReq",
    "API_SportFileListReq",
    "API_GsensorFileListReq",
]
FILES = ["/current.gpx", "/current.gsn", "/current.git"]
NMEA = re.compile(rb"\$G[PN](RMC|GGA)[^\r\n]{10,90}")


def log(s=""):
    _report.write(s + "\n")
    _report.flush()
    enc = sys.stdout.encoding or "utf-8"
    print(s.encode(enc, "replace").decode(enc, "replace"), flush=True)


def get(path, rng=None, limit=None, timeout=15):
    h = {"User-Agent": "gps-probe", "Connection": "close"}
    if rng:
        h["Range"] = rng
    req = urllib.request.Request(HOST + path, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), r.read(limit) if limit else r.read()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers or {}), b""
    except Exception as e:  # noqa: BLE001
        return None, {}, repr(e).encode()


def save(name, data):
    safe = re.sub(r"[^\w.\-]", "_", name)
    with open(os.path.join(OUT, safe), "wb") as f:
        f.write(data)


def show(data, n=600):
    return data[:n].decode("utf-8", "replace").replace("\n", "\n      ")


def probe_commands():
    log("== 1. GPS commands")
    found_files = []
    for c in COMMANDS:
        st, h, body = get(f"/vcam/cmd.cgi?cmd={c}")
        save(c + ".json", body)
        log(f"\n-- {c}: HTTP {st}, {len(body)} bytes")
        log("      " + show(body))
        # The reply is JSON with the real JSON inside a string: parse it properly.
        try:
            data = json.loads(json.loads(body)["data"])
            found_files += [f["name"] for f in data.get("file", []) if "name" in f]
        except (ValueError, KeyError, TypeError):
            pass
    return list(dict.fromkeys(found_files))


def probe_listed(files):
    if not files:
        return
    # Newest two of each kind: single-minute .gpx files and 8-minute .git archives.
    picks = [n for n in files if n.endswith(".gpx")][:2] + [n for n in files if n.endswith(".git")][:2]
    log(f"\n== 1b. Sample GPS files ({len(files)} listed)")
    for name in picks:
        for path in (f"/{name}", f"/gps/{name}", f"/GPS/{name}", f"/sd/gps/{name}"):
            st, h, body = get(path, limit=4_000_000)
            log(f"\n-- {path}: HTTP {st}, type={h.get('Content-Type')}, {len(body)} bytes")
            if st == 200 and body and b'"errcode"' not in body[:20]:
                save(name, body)
                describe(body)
                break


def describe(body):
    if not body:
        return
    if body[:2] == b"\x1f\x8b":
        import gzip
        log("      gzip-compressed; contents:")
        try:
            return describe(gzip.decompress(body))
        except OSError as e:
            log(f"      (couldn't decompress: {e})")
    elif len(body) > 262 and body[257:262] == b"ustar":
        log("      tar archive; members: " + ", ".join(tar_names(body)[:10]))
    nm = NMEA.findall(body)
    if nm:
        log(f"      contains {len(nm)} NMEA sentences, e.g. " + NMEA.search(body).group(0).decode("latin-1"))
    log("      " + show(body, 400))


def tar_names(b):
    names, off = [], 0
    while off + 512 <= len(b) and b[off] != 0:
        name = b[off:off + 100].split(b"\0")[0].decode("latin-1")
        size = int(b[off + 124:off + 136].split(b"\0")[0].strip() or b"0", 8)
        names.append(f"{name} ({size} B)")
        off += 512 + ((size + 511) // 512) * 512
    return names


def probe_files():
    log("\n== 2. Known GPS file paths")
    for p in FILES:
        st, h, body = get(p, limit=2_000_000)
        log(f"\n-- {p}: HTTP {st}, type={h.get('Content-Type')}, {len(body)} bytes")
        if st == 200:
            save(p.strip("/"), body)
            describe(body)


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


def probe_mp4():
    log("\n== 3. Inside a recording")
    st, h, body = get("/vcam/cmd.cgi?cmd=APP_PlaybackListReq")
    files = json.loads(json.loads(body)["data"])["file"]
    name = files[1]["name"]  # newest finished clip
    log(f"clip: {name}")
    url = "/" + name

    # Walk top-level boxes using small Range reads.
    off, total, top = 0, None, []
    while total is None or off < total:
        st, h, head = get(url, rng=f"bytes={off}-{off + 15}")
        if st != 206 or len(head) < 8:
            break
        total = int(h["Content-Range"].rsplit("/", 1)[1])
        size, kind = struct.unpack(">I4s", head[:8])
        if size == 1:
            size = struct.unpack(">Q", head[8:16])[0]
        elif size == 0:
            size = total - off
        top.append((kind.decode("latin-1"), off, size))
        if size < 8:
            break
        off += size
    log("top-level boxes: " + ", ".join(f"{k}@{o} ({s} B)" for k, o, s in top))

    for kind, o, s in top:
        if kind in ("moov", "udta", "free", "skip", "gps ", "uuid", "meta") and s < 8_000_000:
            st, h, data = get(url, rng=f"bytes={o}-{o + s - 1}")
            save(f"{name}.{kind.strip()}.bin", data)
            log(f"\n-- {kind} ({len(data)} B fetched)")
            if kind == "moov":
                for k, cs, ce in boxes(data, 8):
                    if k == "trak":
                        hd = data.find(b"hdlr", cs, ce)
                        handler = data[hd + 12:hd + 16].decode("latin-1") if hd > 0 else "?"
                        sd = data.find(b"stsd", cs, ce)
                        fourcc = data[sd + 16:sd + 20].decode("latin-1") if sd > 0 else "?"
                        log(f"      track: handler={handler} format={fourcc}")
                    else:
                        log(f"      moov child: {k} ({ce - cs} B)")
            for marker in (b"gps", b"GPS", b"GPRMC", b"GNRMC", b"lat", b"lon"):
                i = data.find(marker)
                if i >= 0:
                    log(f"      found {marker!r} at {i}: {data[max(0, i - 16):i + 48]!r}")
            describe_nmea(data)

    # Some cameras interleave NMEA text inside the media data: sample the start.
    for kind, o, s in top:
        if kind == "mdat":
            st, h, data = get(url, rng=f"bytes={o}-{o + 4_000_000}")
            describe_nmea(data, where="first 4 MB of mdat")
            for marker in (b"GPRMC", b"GNRMC", b"gps ", b"GPS "):
                i = data.find(marker)
                if i >= 0:
                    log(f"      mdat {marker!r} at +{i}: {data[max(0, i - 16):i + 64]!r}")


def describe_nmea(data, where="box"):
    nm = NMEA.findall(data)
    if nm:
        log(f"      {where}: {len(nm)} NMEA sentences, e.g. " + NMEA.search(data).group(0).decode("latin-1"))


if __name__ == "__main__":
    sys.path.insert(0, HERE)
    from camcheck import ensure_camera
    ensure_camera()
    try:
        listed = probe_commands()
        probe_listed(listed)
        probe_files()
        probe_mp4()
    except KeyboardInterrupt:
        log("\n[Stopped early]")
    except Exception:  # noqa: BLE001
        log("\n[Crashed]\n" + traceback.format_exc())
    finally:
        _report.close()
        print(f"\nReport: {os.path.join(HERE, 'gps_report.txt')}")
        print(f"Raw files: {OUT}")
