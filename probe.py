"""
Read-only probe for the Road Angel Halo Pro Wi-Fi interface.

Run this on a laptop that is connected to the dash cam's Wi-Fi network:
    python probe.py

It only sends harmless GET requests and TCP connects (no settings changes,
no deletes, no formatting) and writes everything it finds to probe_report.txt.
"""
import os
import re
import socket
import subprocess
import sys
import traceback
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

# Always save next to this script, whichever folder it is run from.
REPORT_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                           "probe_report.txt")
_report = open(REPORT_PATH, "w", encoding="utf-8")


def log(line=""):
    # Write to the file first and flush, so nothing is lost if it stops early.
    _report.write(line + "\n")
    _report.flush()
    # Windows consoles can choke on odd characters; never let that crash us.
    enc = sys.stdout.encoding or "utf-8"
    print(line.encode(enc, "replace").decode(enc, "replace"), flush=True)


def default_gateway():
    out = subprocess.run(["ipconfig"], capture_output=True).stdout
    out = out.decode("utf-8", "replace")
    return re.findall(r"Default Gateway[ .]*: ([\d.]+)", out)


CANDIDATE_HOSTS = ["192.168.1.254", "192.168.0.1", "192.168.1.1",
                   "192.168.169.1", "192.168.42.1", "192.168.25.1",
                   "193.168.0.1", "10.0.0.1"]

PORTS = [21, 23, 80, 443, 554, 3333, 5000, 6666, 7777, 8080, 8081,
         8192, 8888, 9000, 10080, 34567, 49152]

# Read-only "list"/"info" style endpoints used by common dash cam chipsets.
PATHS = [
    "/",
    # Novatek
    "/?custom=1&cmd=3012",          # firmware version
    "/?custom=1&cmd=3014",          # current settings (read)
    "/?custom=1&cmd=3015",          # file list
    "/?custom=1&cmd=3016",          # heartbeat
    "/DCIM/", "/NOVATEK/", "/CARDV/",
    # HiSilicon / HiCamera
    "/cgi-bin/hisnet/getdevattr.cgi",
    "/cgi-bin/hisnet/getfilecount.cgi?-dir=normal",
    "/cgi-bin/hisnet/getdirfilelist.cgi?-dir=normal&-start=0&-end=10",
    # Allwinner / misc
    "/app/getproductinfo", "/app/getsdinfo",
    "/app/getfilelist?folder=loop&start=0&end=10",
    "/vcam/cmd.cgi?cmd=APP_PlaybackListReq",
    "/sd/", "/mnt/sd/", "/tmp/sd/",
]


def tcp_open(host, port):
    try:
        with socket.create_connection((host, port), timeout=1.5):
            return True
    except OSError:
        return False


def http_get(url):
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "probe"})
        with urllib.request.urlopen(req, timeout=4) as r:
            body = r.read(4000)
            return r.status, dict(r.headers), body
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers or {}), e.read(500) if e.fp else b""
    except Exception as e:  # noqa: BLE001
        return None, {}, str(e).encode()


def main():
    gws = default_gateway()
    log(f"Default gateway(s): {gws}")
    hosts = list(dict.fromkeys(gws + CANDIDATE_HOSTS))

    live = []
    for h in hosts:
        with ThreadPoolExecutor(32) as ex:
            res = list(ex.map(lambda p: (p, tcp_open(h, p)), PORTS))
        open_ports = [p for p, ok in res if ok]
        if open_ports:
            log(f"\n== {h}: open ports {open_ports}")
            live.append((h, open_ports))

    if not live:
        log("No reachable hosts found. Are you connected to the dash cam Wi-Fi?")

    for h, ports in live:
        for port in [p for p in ports if p not in (21, 23, 554)]:
            base = f"http://{h}:{port}"
            for path in PATHS:
                status, headers, body = http_get(base + path)
                if status is None:
                    log(f"\n--- GET {base}{path} -> no response "
                        f"({body.decode('utf-8', 'replace')[:120]})")
                    continue
                log(f"\n--- GET {base}{path} -> {status}")
                for k in ("Server", "Content-Type", "Content-Length"):
                    if k in headers:
                        log(f"    {k}: {headers[k]}")
                text = body.decode("utf-8", "replace")
                log("    " + text[:1500].replace("\n", "\n    "))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        log("\n[Stopped early with Ctrl+C - partial results above]")
    except Exception:  # noqa: BLE001
        log("\n[Crashed]\n" + traceback.format_exc())
    finally:
        _report.close()
        print(f"\nReport saved to: {REPORT_PATH}")
