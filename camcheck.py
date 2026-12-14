"""
Shared pre-flight check for the probe scripts: are we really talking to the
dash cam?

The camera sits at 193.168.0.1, which is a *public* internet address, not a
private one. So if a VPN is running, Windows sends camera traffic into the VPN
tunnel instead of the camera's Wi-Fi (and a VPN kill switch blocks it outright,
giving WinError 10013). This check catches that before a script does any work.
"""
import re
import subprocess
import sys
import urllib.request

CAM = "193.168.0.1"


def _adapters():
    out = subprocess.run(["ipconfig"], capture_output=True).stdout.decode("utf-8", "replace")
    blocks = re.split(r"\r?\n(?=\S)", out)
    result = []
    for b in blocks:
        lines = [ln for ln in b.splitlines() if ln.strip()]
        if not lines:
            continue
        name = lines[0].strip().rstrip(":")
        ip = re.search(r"IPv4 Address[ .]*: ([\d.]+)", b)
        if ip:
            result.append((name, ip.group(1)))
    return result


def ensure_camera():
    """Exit with a clear message unless the dash cam answers."""
    adapters = _adapters()
    on_cam = [n for n, ip in adapters if ip.startswith("193.168.0.")]
    vpns = [n for n, _ in adapters if re.search(r"vpn|wireguard|tap|tun|proton|nord|mullvad", n, re.I)]

    problem = None
    if not on_cam:
        problem = "This PC isn't on the dash cam's Wi-Fi (no 193.168.0.x address). Join the camera's network first."
    else:
        try:
            with urllib.request.urlopen(f"http://{CAM}/vcam/cmd.cgi?cmd=API_GetRearCamConnectInfo", timeout=5) as r:
                if b'"errcode":0' in r.read():
                    if vpns:
                        print(f"Note: VPN adapter(s) present ({', '.join(vpns)}) but the camera answered, so carrying on.")
                    return
                problem = "Something answered at 193.168.0.1, but it isn't the dash cam."
        except Exception as e:  # noqa: BLE001
            problem = f"Couldn't reach the dash cam ({e})."

    if vpns:
        problem += (
            f"\n\nA VPN is active ({', '.join(vpns)}). The camera's address 193.168.0.1 is a public "
            "internet address, so the VPN captures the traffic (and its kill switch blocks it). "
            "Disconnect the VPN, or exclude 193.168.0.0/24 / Python with split tunnelling, then run this again."
        )
    print("\n" + problem + "\n")
    sys.exit(1)
