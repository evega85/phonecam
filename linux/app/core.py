"""PhoneCam for Linux: everything that needs no window (settings, finding phones, commands). No Qt here."""
import ipaddress
import json
import os
import re
import socket
import subprocess
import time
from dataclasses import asdict, dataclass
from pathlib import Path

FIND_PORT = int(os.environ.get("PHONECAM_FIND_PORT", 8556))  # changed only by tests
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "phonecam"
WEBCAM_NAME = "Phone Camera"


@dataclass
class Phone:
    host: str
    code: str = ""
    video: int = 8554
    control: int = 8555
    id: str = ""
    name: str = "Phone"

    @property
    def stream(self):
        return f"rtsp://{self.host}:{self.video}/{self.code}"

    @property
    def page(self):
        return f"http://{self.host}:{self.control}/{self.code}/"


def parse(text):
    """What was typed: a Phone for a whole address, a str for just the code, None for neither."""
    text = text.strip()
    m = re.fullmatch(r"(rtsp|http)://([\w.\-]+):(\d{1,5})/([a-zA-Z0-9]{4,32})/?", text)
    if m:
        port = int(m[3])
        video = port if m[1] == "rtsp" else port - 1
        return Phone(m[2], m[4].lower(), video, video + 1)
    return text.lower() if re.fullmatch(r"[a-zA-Z0-9]{8}", text) else None


def load():
    try:
        data = json.loads((CONFIG / "app.json").read_text())
        return Phone(**data["phone"]) if data.get("phone") else None, bool(data.get("told"))
    except (OSError, ValueError, TypeError, KeyError):
        pass
    try:  # the address the phonecam command remembered
        phone = parse((CONFIG / "address").read_text())
        return (phone if isinstance(phone, Phone) else None), False
    except OSError:
        return None, False


def save(phone, told):
    CONFIG.mkdir(parents=True, exist_ok=True)
    new = CONFIG / "app.json.new"
    with open(os.open(new, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        json.dump({"phone": asdict(phone) if phone else None, "told": told}, f)
    new.replace(CONFIG / "app.json")


def find(seconds=1.2):
    """Asks the home network. Returns (phones without codes, True if this computer was not allowed to ask)."""
    phones, blocked = {}, False
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        targets = os.environ.get("PHONECAM_FIND_HOSTS", "").split() or broadcasts()
        for n in range(2):  # a single question can get lost on Wi-Fi
            for t in targets:
                try:
                    s.sendto(b"PHONECAM? 1", (t, FIND_PORT))
                except PermissionError:
                    blocked = True
                except OSError:
                    pass
            end = time.monotonic() + seconds / 2
            while (left := end - time.monotonic()) > 0:
                s.settimeout(left)
                try:
                    data, (host, _) = s.recvfrom(2048)
                    d = json.loads(data)
                    if d.get("phonecam") == 1:
                        phones[str(d["id"])] = Phone(host, "", int(d["video"]), int(d["control"]), str(d["id"]), str(d["name"])[:40])
                except TimeoutError:
                    break
                except (OSError, ValueError, KeyError, AttributeError):
                    continue
    return list(phones.values()), blocked


def interfaces():
    """(name, IPv4 network) of each connected network."""
    try:
        out = json.loads(subprocess.run(["ip", "-j", "-4", "addr", "show", "up"], capture_output=True, timeout=3).stdout)
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return []
    return [(i["ifname"], ipaddress.ip_interface(f"{a['local']}/{a['prefixlen']}").network)
            for i in out for a in i.get("addr_info", []) if i["ifname"] != "lo"]


def broadcasts():
    nets = [str(n.broadcast_address) for _, n in interfaces() if n.is_private and 16 <= n.prefixlen < 31]
    return list(dict.fromkeys(nets)) or ["255.255.255.255"]


def vpn_in_the_way(host):
    """Name of the VPN that takes the traffic for an address on our own home network, or None."""
    try:
        address = ipaddress.ip_address(host)
        route = json.loads(subprocess.run(["ip", "-j", "route", "get", host], capture_output=True, timeout=3).stdout)[0]["dev"]
    except (OSError, ValueError, LookupError, subprocess.TimeoutExpired):
        return None
    home = [name for name, net in interfaces() if address in net]
    return route if home and route not in home and route != "lo" else None


def webcam_device():
    for d in sorted(Path("/sys/class/video4linux").glob("video*")):
        try:
            if (d / "name").read_text().strip() == WEBCAM_NAME:
                return f"/dev/{d.name}"
        except OSError:
            continue
    return None


def ffmpeg(phone, output):
    """setpriv ends ffmpeg together with the app, even if the app crashes."""
    return ["setpriv", "--pdeathsig", "TERM", "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
            "-timeout", "5000000", "-fflags", "nobuffer", "-flags", "low_delay", "-probesize", "500000",
            "-analyzeduration", "500000", "-i", phone.stream, "-an", *output]


def fitted(w, h, pixels):
    return f"scale={w}:{h}:force_original_aspect_ratio=decrease,pad={w}:{h}:-1:-1,format={pixels}"


def webcam_command(phone, device):
    return ffmpeg(phone, ["-vf", fitted(1920, 1080, "yuv420p"), "-f", "v4l2", device])


def preview_command(phone, w, h):
    return ffmpeg(phone, ["-vf", fitted(w, h, "bgr0"), "-f", "rawvideo", "-"])
