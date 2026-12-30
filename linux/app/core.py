"""PhoneCam for Linux: everything that needs no window (settings, finding phones, commands). No Qt here."""
import http.client
import ipaddress
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
from dataclasses import asdict, dataclass
from pathlib import Path
from urllib.parse import quote

FIND_PORT = int(os.environ.get("PHONECAM_FIND_PORT", 8556))  # changed only by tests
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "phonecam"
WEBCAM_NAME = os.environ.get("PHONECAM_WEBCAM", "Phone Camera")  # the tests use another one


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


class Commands:
    """Sends settings to the phone one at a time, each exactly once. (Qt's network classes repeat a request when the
    connection closes: front/back then switched twice.) Of a setting that changes fast only the newest value is sent."""

    def __init__(self):
        self.waiting, self.lock = {}, threading.Condition()
        threading.Thread(target=self.work, daemon=True).start()

    def send(self, phone, key, value):
        with self.lock:
            self.waiting[key] = (phone.host, phone.control, phone.code, value)
            self.lock.notify()

    def work(self):
        while True:
            with self.lock:
                while not self.waiting:
                    self.lock.wait()
                key = next(iter(self.waiting))
                host, port, code, value = self.waiting.pop(key)
            c = http.client.HTTPConnection(host, port, timeout=3)
            try:
                c.request("POST", f"/{code}/set?key={key}&value={value}")
                c.getresponse().read()
            except (OSError, http.client.HTTPException):
                pass  # the status check, every second, notices a phone that is gone
            finally:
                c.close()


def ask_to_pair(phone, asked, cancelled):
    """Asks the person at the phone. Calls asked(number) once the question is on the phone's screen.
    Returns ("yes", code), or ("no" | "gone" | "busy" | "old" | "silent", ""). Blocks, up to a minute."""
    def call(method, path):
        c = http.client.HTTPConnection(phone.host, phone.control, timeout=4)
        try:
            c.request(method, path)
            r = c.getresponse()
            return r.status, r.read()
        finally:
            c.close()
    try:
        status, body = call("POST", "/pair?name=" + quote(socket.gethostname()))
        if status != 200:
            return {429: "busy", 404: "old"}.get(status, "silent"), ""
        question = json.loads(body)
        asked(int(question["number"]))
        misses = 0
        while not cancelled():
            time.sleep(.5)
            try:
                answer = json.loads(call("GET", "/pair/" + question["token"])[1])
                misses = 0
            except (OSError, http.client.HTTPException):
                misses += 1
                if misses > 4:
                    return "silent", ""
                continue
            if answer["answer"] != "wait":
                return answer["answer"], str(answer.get("code", ""))
        return "gone", ""
    except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError):
        return "silent", ""


_last_sweep = -99.0


def targets():
    """Who to ask. Broadcast alone is not enough: firewalls (ufw) drop the answers, because they come from another address
    than the question went to. So known neighbours are asked one by one each time, and all addresses every 5 seconds."""
    global _last_sweep
    if fixed := os.environ.get("PHONECAM_FIND_HOSTS", "").split():
        return fixed
    home = [n for name, n in interfaces() if n.is_private and 16 <= n.prefixlen < 31 and Path(f"/sys/class/net/{name}/device").exists()]
    out = broadcasts()
    try:
        near = json.loads(subprocess.run(["ip", "-j", "-4", "neigh"], capture_output=True, timeout=3).stdout)
        out += [i["dst"] for i in near if "lladdr" in i and any(ipaddress.ip_address(i["dst"]) in n for n in home)]
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired):
        pass
    if time.monotonic() - _last_sweep > 5:
        _last_sweep = time.monotonic()
        for n in home:
            if n.prefixlen >= 24:
                out += map(str, n.hosts())
    return list(dict.fromkeys(out))


def find(seconds=1.2):
    """Asks the home network. Returns (phones without codes, True if this computer was not allowed to ask)."""
    phones, blocked = {}, False
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1 << 20)
        ask = targets()
        for _ in range(2):  # a single question can get lost on Wi-Fi
            s.setblocking(False)  # never wait for addresses that nobody has
            for t in ask:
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


def ffmpeg(address, output):
    """setpriv ends ffmpeg together with the app, even if the app crashes."""
    return ["setpriv", "--pdeathsig", "TERM", "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
            "-timeout", "5000000", "-fflags", "nobuffer", "-flags", "low_delay", "-probesize", "500000",
            "-analyzeduration", "500000", "-i", address, "-an", *output]


def fitted(w, h, pixels):
    return f"scale={w}:{h}:force_original_aspect_ratio=decrease,pad={w}:{h}:-1:-1,format={pixels}"


def decode_command(address, w, h, fps):
    """Raw pictures for the webcam. -r: without it ffmpeg guesses the rate from a phone's uneven timing, and then can send every
    picture 100 times (Teams froze on that)."""
    return ffmpeg(address, ["-vf", fitted(w, h, "yuv420p"), "-r", str(fps), "-f", "rawvideo", "-"])


def webcam_command(device):
    return ["setpriv", "--pdeathsig", "TERM", sys.executable, str(Path(__file__).resolve().parent / "feeder.py"), device]


def preview_command(phone, w, h):
    return ffmpeg(phone.stream, ["-vf", fitted(w, h, "bgr0"), "-f", "rawvideo", "-"])
