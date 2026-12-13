"""
Second-stage, read-only explorer for the Road Angel Halo Pro.

The probe showed the camera is a VYOU/DDPai-style unit at 193.168.0.1 that
answers /vcam/cmd.cgi?cmd=APP_PlaybackListReq. This script, run while connected
to the dash cam Wi-Fi, will:
  1. ask for a session id (harmless handshake the official app also does)
  2. fetch every clip list it can (front/rear loop, front/rear events, parking)
     and save the raw JSON into captures/
  3. work out the download URL for a clip and measure real download speed
     using only the first ~15 MB of one clip (nothing is saved to the phone/card)

It never sends settings, delete, clear or format commands.

    python explore.py
"""
import json
import os
import sys
import time
import traceback
import urllib.error
import urllib.request

HOST = "http://193.168.0.1"
HERE = os.path.dirname(os.path.abspath(__file__))
CAPTURES = os.path.join(HERE, "captures")
os.makedirs(CAPTURES, exist_ok=True)
_report = open(os.path.join(HERE, "explore_report.txt"), "w", encoding="utf-8")

UA = "Dalvik/2.1.0 (Linux; U; Android 13)"
SESSION = {"id": None}


def log(line=""):
    _report.write(line + "\n")
    _report.flush()
    enc = sys.stdout.encoding or "utf-8"
    print(line.encode(enc, "replace").decode(enc, "replace"), flush=True)


def headers():
    h = {"User-Agent": UA, "Connection": "close"}
    if SESSION["id"]:
        h["sessionid"] = SESSION["id"]
        h["Cookie"] = f"SessionID={SESSION['id']}"
    return h


def request(url, method="GET", body=None, extra=None, timeout=10, limit=None):
    h = headers()
    if extra:
        h.update(extra)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    req = urllib.request.Request(url, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), (r.read(limit) if limit else r.read())
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers or {}), e.read(800) if e.fp else b""
    except Exception as e:  # noqa: BLE001
        return None, {}, repr(e).encode()


def parse(body):
    """Camera wraps JSON-as-a-string inside JSON: {"errcode":0,"data":"{...}"}."""
    try:
        o = json.loads(body.decode("utf-8", "replace"))
    except ValueError:
        return None
    d = o.get("data") if isinstance(o, dict) else None
    if isinstance(d, str):
        try:
            o["data"] = json.loads(d)
        except ValueError:
            pass
    return o


def cmd(name, body=None):
    """Try GET first (worked in the probe), then POST like the official app."""
    url = f"{HOST}/vcam/cmd.cgi?cmd={name}"
    results = []
    for method, b in (("GET", None), ("POST", body if body is not None else {})):
        status, h, raw = request(url, method, b)
        o = parse(raw) if status else None
        results.append((method, status, o, raw))
        if o and o.get("errcode") == 0:
            break
    method, status, o, raw = results[-1]
    ok = bool(o and o.get("errcode") == 0)
    log(f"\n## {name}: {'OK' if ok else 'not OK'} via {method} (HTTP {status})")
    with open(os.path.join(CAPTURES, f"{name}.json"), "wb") as f:
        f.write(raw)
    if not ok:
        log("   " + raw[:300].decode("utf-8", "replace"))
    return o if ok else None


def summarise_list(name, o):
    d = o.get("data")
    if not isinstance(d, dict):
        log(f"   data: {str(d)[:400]}")
        return []
    items = d.get("file") or d.get("event") or []
    log(f"   keys: {list(d.keys())}  num={d.get('num')}  items={len(items)}")
    for it in items[:3]:
        log(f"   e.g. {it}")
    if items:
        log(f"   oldest: {items[-1]}")
    return items


def main():
    # 1. Basic info / session (both harmless reads).
    for path in ("/record.log",):
        st, h, raw = request(HOST + path, limit=3000)
        log(f"## GET {path} -> {st}\n   {raw[:600].decode('utf-8', 'replace')}")

    o = cmd("API_RequestSessionID", {})
    if o and isinstance(o.get("data"), dict):
        SESSION["id"] = o["data"].get("acSessionId")
    log(f"   session id: {SESSION['id']}")
    cmd("API_RequestCertificate",
        {"user": "admin", "password": "admin", "level": 0, "uid": "explorer"})
    cmd("API_GetBaseInfo")
    cmd("API_GetRearCamConnectInfo")

    # 2. Every clip list we know of.
    lists = {}
    for name in ("APP_PlaybackListReq", "APP_PlaybackListReq_RearCam",
                 "APP_EventListReq", "APP_EventListReq_RearCam",
                 "APP_ParkingEventListReq"):
        o = cmd(name)
        if o:
            lists[name] = summarise_list(name, o)

    # 3. Find a working download URL and time it.
    front = lists.get("APP_PlaybackListReq") or []
    # Skip the newest (still being written) and pick a completed clip.
    target = front[1] if len(front) > 1 else (front[0] if front else None)
    if not target:
        log("\nNo clip to test downloading.")
        return
    name = target["name"]
    log(f"\n## Download test on {name} (listed size {target.get('size')})")
    working = None
    for path in (f"/{name}", f"/sd/{name}", f"/mnt/sd/{name}",
                 f"/DCIM/{name}", f"/record/{name}", f"/video/{name}"):
        st, h, raw = request(HOST + path, extra={"Range": "bytes=0-1023"},
                             limit=1024)
        log(f"   {path} -> {st} type={h.get('Content-Type')} "
            f"len={h.get('Content-Length')} range={h.get('Content-Range')} "
            f"accept-ranges={h.get('Accept-Ranges')} first={raw[:12]!r}")
        if st in (200, 206) and raw[4:8] == b"ftyp":
            working = path
            break
    if not working:
        log("   No working download path found yet.")
        return
    log(f"   WORKING DOWNLOAD URL: {HOST}{working}")

    # Speed test: stream ~15 MB then stop (nothing written to disk).
    req = urllib.request.Request(HOST + working, headers=headers())
    t0, got = time.time(), 0
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            total = r.headers.get("Content-Length")
            while got < 15 * 1024 * 1024:
                chunk = r.read(256 * 1024)
                if not chunk:
                    break
                got += len(chunk)
    except Exception as e:  # noqa: BLE001
        log(f"   speed test error: {e!r}")
    dt = max(time.time() - t0, 0.001)
    log(f"   full file Content-Length: {total}")
    log(f"   downloaded {got/1e6:.1f} MB in {dt:.1f}s = {got/1e6/dt:.2f} MB/s")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        log("\n[Stopped early with Ctrl+C]")
    except Exception:  # noqa: BLE001
        log("\n[Crashed]\n" + traceback.format_exc())
    finally:
        _report.close()
        print(f"\nReport saved to: {os.path.join(HERE, 'explore_report.txt')}")
        print(f"Raw responses in:  {CAPTURES}")
