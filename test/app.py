#!/usr/bin/python3
"""Tests the Linux app with a pretend phone. Run test/run.sh once first, then on a hidden desktop, with a screenshot folder:
hidden-test -u -t 90 -- env PC_SHOTS=/folder /usr/bin/python3 test/app.py      Needs setup-webcam.sh done, and the webcam not in use."""
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
settings = tempfile.TemporaryDirectory()
conf = settings.name
os.environ.update(XDG_CONFIG_HOME=conf, PHONECAM_FIND_PORT="18556", PHONECAM_FIND_HOSTS="127.0.0.1")
sys.path.insert(0, str(ROOT / "linux/app"))
from PyQt6.QtWidgets import QApplication  # noqa: E402
import core  # noqa: E402
import phonecam_app as pc  # noqa: E402

bad = 0
java = os.environ.get("PC_JAVA") or shutil.which("java")
log = open(ROOT / "build/test/fake.log", "w+")


def phone(seconds):
    return subprocess.Popen([java, "-cp", str(ROOT / "build/test/classes"), "io.github.ucslabs.phonecam.ServerTest",
                             str(ROOT / "build/test/in.h264"), str(seconds)], stdout=log, stderr=log)


def ok(what, good):
    global bad
    bad += not good
    print("ok  " if good else "FAIL", what, flush=True)


def until(test, seconds=8.0):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        app.processEvents()
        if test():
            return True
        time.sleep(.01)
    return False


def wait(seconds):
    until(lambda: False, seconds)


def shot(name):
    wait(.3)
    if os.environ.get("PC_SHOTS"):
        w.grab().save(f"{os.environ['PC_SHOTS']}/{name}.png")


def said(text):
    return text in Path(log.name).read_text()


def webcam_frames():
    """Reads the webcam like Zoom would."""
    r = subprocess.run(["timeout", "6", "ffmpeg", "-v", "error", "-f", "v4l2", "-i", dev, "-frames:v", "20", "-progress", "-", "-f", "null", "-"],
                       capture_output=True, text=True)
    return "frame=20" in r.stdout


for t, want in (("abcd2345", str), ("rtsp://192.168.1.5:8554/abcd2345", core.Phone), ("http://192.168.1.5:8555/abcd2345/", core.Phone),
                ("nonsense!", type(None)), ("rtsp://x/;ls", type(None)), ("", type(None))):
    ok(f"reads {t!r}", type(core.parse(t)) is want)
ok("both addresses mean the same phone", core.parse("rtsp://1.2.3.4:8554/abcd2345") == core.parse("http://1.2.3.4:8555/abcd2345/"))


def routed(dev):
    """What core sees when the system sends home traffic to this device."""
    real = core.subprocess.run, core.interfaces
    core.subprocess.run = lambda *a, **k: subprocess.CompletedProcess(a, 0, f'[{{"dev":"{dev}"}}]')
    core.interfaces = lambda: [("eth0", core.ipaddress.ip_network("192.168.1.0/24")), ("nordlynx", core.ipaddress.ip_network("10.5.0.0/16"))]
    try:
        return core.vpn_in_the_way("192.168.1.7"), core.vpn_in_the_way("172.16.0.9")
    finally:
        core.subprocess.run, core.interfaces = real


hosts = os.environ.pop("PHONECAM_FIND_HOSTS")
asked = core.targets()
nets = [n for name, n in core.interfaces() if Path(f"/sys/class/net/{name}/device").exists() and n.prefixlen >= 24]
ok("asks every home address, not only the broadcast", all(str(h) in asked for n in nets for h in n.hosts()))
ok("the next search is a small one", len(core.targets()) < 100)
os.environ["PHONECAM_FIND_HOSTS"] = hosts
ok("notices a VPN in the way", routed("nordlynx") == ("nordlynx", None))
ok("no false VPN alarm", routed("eth0") == (None, None))

app = QApplication([])
app.setQuitOnLastWindowClosed(False)
dev = core.webcam_device()
ok(f"webcam device ({dev})", bool(dev))
fake = phone(80)
w = pc.Window()
w.open()
ok("finds the phone", until(lambda: w.phones.count() == 1))
core.socket.gethostname = lambda: "bad laptop"
w.pair_button.click()
ok("shows the number while the phone asks", until(lambda: "tap Allow" in w.pair_note.text()) and w.pair_button.text() == "Cancel")
shot("ask")
ok("refused on the phone: says so", until(lambda: "not allowed" in w.pair_note.text()) and not w.connected)
w.pair_button.click()
ok("asking again at once is held off", until(lambda: "not taking questions" in w.pair_note.text()))
w.code.setText("wrongcod")
w.pair()
ok("wrong typed code is refused", until(lambda: "Wrong code" in w.pair_note.text()) and w.pages.currentIndex() == 0)
w.code.setText("TESTCODE")
w.pair()
ok("right typed code connects", until(lambda: w.connected))
w.ask_code("")
w.code.clear()
core.socket.gethostname = lambda: "good laptop"
ok("back to pairing", until(lambda: w.phones.count() == 1) and not w.connected)
wait(11)  # the quiet time after a refusal is 10 seconds
w.pair_button.click()
ok("a tap on Allow connects, nothing typed", until(lambda: w.connected) and w.pages.currentIndex() == 1)
print("     note:", w.pair_note.text())
ok("live preview", until(lambda: w.picture.image is not None))
ok("settings are private", (Path(conf) / "phonecam/app.json").stat().st_mode & 0o77 == 0)
w.sliders["zoom"][0].setValue(25)
w.turn.setCurrentIndex(2)
w.turn.activated.emit(2)
w.flip.click()
w.toggles["torch"].click()
ok("controls reach the phone", until(lambda: all(said("SET " + s) for s in ("zoom=2.5", "turn=90", "switch=1", "torch=1"))))
wait(1)
ok("front/back is sent only once", Path(log.name).read_text().count("SET switch=1") == 1)
for n in range(5, 80):
    w.sliders["zoom"][0].setValue(n)
ok("a fast slider ends at the right value", until(lambda: said("SET zoom=7.9")) and Path(log.name).read_text().count("SET zoom") < 40)
w.webcam_button.click()
started = until(lambda: w.shown_live, 8)
ok("webcam starts", started and webcam_frames())
shot("live")
w.close()
hidden = until(lambda: w.preview.p.processId() == 0, 4)
ok("closed window: webcam stays, preview stops", hidden and w.shown_live and webcam_frames())
feeder = w.webcam.p.processId()
fake.kill()
fake.wait()
w.open()
ok("phone gone: says so", until(lambda: "Can't reach Test phone" in w.picture.text, 15))
shot("gone")
fake = phone(40)
back = until(lambda: w.connected and w.shown_live and w.picture.image is not None, 15)
ok("phone back: reconnects by itself, webcam too", back and webcam_frames())
ok("the webcam was never let go", w.webcam.p.processId() == feeder)
w.webcam_button.click()
ok("webcam off", until(lambda: w.webcam.p.processId() == 0, 4) and not w.shown_live)
w.webcam_button.click()
until(lambda: w.shown_live, 5)
w.shutdown()
ok("quit stops both", w.webcam.p.processId() == 0 and w.preview.p.processId() == 0)

# the real program: one copy only, and no leftovers after a crash
run = [sys.executable, str(ROOT / "linux/app/phonecam_app.py")]
first = subprocess.Popen(run)


def children():
    return subprocess.run(["pgrep", "-P", str(first.pid)], capture_output=True, text=True).stdout.split()


ok("starts connected to the known phone", until(children, 10))
ok("a second start hands over to the first", subprocess.run(run, timeout=10).returncode == 0 and first.poll() is None)
kids = children()
first.kill()
first.wait()
ok("a crash leaves no ffmpeg behind", bool(kids) and until(lambda: not any(Path(f"/proc/{k}").exists() for k in kids), 4))
fake.kill()
settings.cleanup()
sys.exit(bad > 0)
