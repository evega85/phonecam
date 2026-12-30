#!/usr/bin/python3
"""PhoneCam for Linux: the phone as a webcam. One window, and a tray icon that keeps it running."""
import json
import os
import signal
import sys
import threading
from pathlib import Path

from PyQt6.QtCore import QProcess, QRectF, QSize, Qt, QTimer, QUrl, pyqtSignal
from PyQt6.QtGui import QAction, QColor, QDesktopServices, QIcon, QImage, QPainter, QPainterPath, QPixmap
from PyQt6.QtNetwork import QLocalServer, QLocalSocket, QNetworkAccessManager, QNetworkProxy, QNetworkRequest
from PyQt6.QtWidgets import (QApplication, QComboBox, QFormLayout, QGridLayout, QHBoxLayout, QLabel, QLineEdit, QListWidget,
                             QMenu, QPushButton, QSizePolicy, QSlider, QStackedWidget, QSystemTrayIcon, QVBoxLayout, QWidget)

sys.path.insert(0, str(Path(__file__).resolve().parent))
import core  # noqa: E402

W, H = 960, 540  # preview picture
START_PHONE = "Open PhoneCam on the phone and press the red button."


def icon(on):
    """Camera; with a red light while the webcam is on."""
    p = QPixmap(64, 64)
    p.fill(Qt.GlobalColor.transparent)
    q = QPainter(p)
    q.setRenderHint(QPainter.RenderHint.Antialiasing)
    q.setPen(Qt.PenStyle.NoPen)
    q.setBrush(QColor("#4db6ac"))
    body = QPainterPath()
    body.addRoundedRect(QRectF(4, 16, 40, 34), 6, 6)
    body.moveTo(47, 30)
    body.lineTo(60, 20)
    body.lineTo(60, 46)
    body.lineTo(47, 36)
    q.drawPath(body)
    q.setBrush(QColor("#e53935" if on else "#12343b"))
    r = 13 if on else 8
    q.drawEllipse(QRectF(24 - r, 33 - r, 2 * r, 2 * r))
    q.end()
    return QIcon(p)


class Stream:
    """Keeps one ffmpeg running for as long as it is wanted."""

    def __init__(self, parent, changed, data=None):
        self.changed, self.data = changed, data
        self.command, self.problem = None, ""
        self.p = QProcess(parent)
        self.p.finished.connect(self.ended)
        self.p.errorOccurred.connect(lambda e: e == QProcess.ProcessError.FailedToStart and self.ended())
        if data:
            self.p.readyReadStandardOutput.connect(lambda: data(self.p.readAllStandardOutput().data()))
        self.again = QTimer(parent, singleShot=True, interval=1500)
        self.again.timeout.connect(self.go)

    def want(self, command):
        """A command to run, or None to stop."""
        if command == self.command:
            return
        self.command, self.problem = command, ""
        self.again.stop()
        if self.p.state() == QProcess.ProcessState.NotRunning:
            self.go()
        else:
            self.p.terminate()  # ended() starts the new one
            QTimer.singleShot(2000, lambda old=self.p.processId(): self.p.processId() == old and self.p.kill())

    def go(self):
        if self.command and self.p.state() == QProcess.ProcessState.NotRunning:
            self.p.start(self.command[0], self.command[1:])
        self.changed()

    def ended(self, *_):
        if self.data:
            self.data(None)
        lines = bytes(self.p.readAllStandardError()).decode(errors="replace").strip().splitlines()
        self.problem = lines[-1] if lines and self.command else ""
        if self.command:
            self.again.start()
        self.changed()

    def close(self):
        self.command = None
        self.again.stop()
        self.p.blockSignals(True)
        if self.p.state() != QProcess.ProcessState.NotRunning:
            self.p.terminate()
            if not self.p.waitForFinished(1500):
                self.p.kill()
                self.p.waitForFinished(500)


class Picture(QWidget):
    def __init__(self):
        super().__init__()
        self.image, self.text = None, ""
        self.buffer = bytearray()
        policy = QSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.setSizePolicy(policy)
        self.setMinimumSize(480, 270)

    def feed(self, data):
        if data is None:  # stream ended
            self.buffer.clear()
            self.image = None
            self.update()
            return
        self.buffer += data
        size = W * H * 4
        whole = len(self.buffer) // size
        if whole:  # only the newest matters
            frame = bytes(self.buffer[(whole - 1) * size:whole * size])
            del self.buffer[:whole * size]
            self.image = QImage(frame, W, H, QImage.Format.Format_RGB32).copy()
            self.update()

    def say(self, text):
        if text != self.text:
            self.text = text
            self.update()

    def paintEvent(self, _):
        q = QPainter(self)
        q.fillRect(self.rect(), Qt.GlobalColor.black)
        if self.image:
            size = QSize(W, H).scaled(self.size(), Qt.AspectRatioMode.KeepAspectRatio)
            q.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
            q.drawImage(QRectF((self.width() - size.width()) / 2, (self.height() - size.height()) / 2, size.width(), size.height()), self.image)
        elif self.text:
            q.setPen(QColor("#cfd8dc"))
            q.drawText(self.rect().adjusted(24, 24, -24, -24), Qt.AlignmentFlag.AlignCenter | Qt.TextFlag.TextWordWrap, self.text)


class Window(QWidget):
    found = pyqtSignal(list, bool)

    def __init__(self):
        super().__init__()
        self.setWindowTitle("PhoneCam")
        self.setWindowIcon(icon(False))
        self.phone, self.told = core.load()
        self.connected = self.searching = self.asking = self.webcam_on = False
        self.state, self.message, self.misses, self.touched = {}, "", 0, {}
        self.results = []
        self.commands = core.Commands()
        self.net = QNetworkAccessManager(self)
        self.net.setProxy(QNetworkProxy(QNetworkProxy.ProxyType.NoProxy))
        self.net.setTransferTimeout(2500)
        self.picture = Picture()
        self.preview = Stream(self, self.show_status, self.picture.feed)
        self.webcam = Stream(self, self.show_status)

        self.pages = QStackedWidget()
        self.pages.addWidget(self.build_pairing())
        self.pages.addWidget(self.build_main())
        box = QVBoxLayout(self)
        box.setContentsMargins(0, 0, 0, 0)
        box.addWidget(self.pages)
        self.resize(720, 640)

        self.tray = QSystemTrayIcon(icon(False), self)
        menu = QMenu()
        self.tray_webcam = QAction("Webcam on", self, checkable=True)
        self.tray_webcam.triggered.connect(self.set_webcam)
        menu.addAction(self.tray_webcam)
        menu.addAction("Front / back camera", lambda: self.send("switch", 1))
        menu.addAction("Open window", self.open)
        menu.addSeparator()
        menu.addAction("Quit", QApplication.quit)
        self.menu = menu
        self.tray.setContextMenu(menu)
        self.tray.activated.connect(lambda why: why == QSystemTrayIcon.ActivationReason.Trigger and self.toggle_window())
        self.tray.show()

        self.found.connect(self.on_found)
        self.timer = QTimer(self, interval=1000)
        self.timer.timeout.connect(self.tick)
        self.timer.start()
        self.pages.setCurrentIndex(1 if self.phone else 0)
        QTimer.singleShot(0, self.tick)

    # ---- layout
    def build_pairing(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(32, 28, 32, 28)
        v.setSpacing(12)
        title = QLabel("Connect your phone")
        f = title.font()
        f.setPointSize(f.pointSize() + 5)
        title.setFont(f)
        v.addWidget(title)
        steps = QLabel(f"1. {START_PHONE}\n2. Pick the phone below and type the code it shows: the last 8 characters of its address.")
        steps.setWordWrap(True)
        v.addWidget(steps)
        self.phones = QListWidget()
        self.phones.setAccessibleName("Phones found")
        v.addWidget(self.phones, 1)
        self.pair_note = QLabel("Looking for phones…")
        self.pair_note.setWordWrap(True)
        v.addWidget(self.pair_note)
        row = QHBoxLayout()
        self.code = QLineEdit(placeholderText="Type the 8-character code from the phone here")
        self.code.returnPressed.connect(self.pair)
        row.addWidget(self.code, 1)
        go = QPushButton("Connect")
        go.clicked.connect(self.pair)
        row.addWidget(go)
        v.addLayout(row)
        return page

    def build_main(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(0, 0, 0, 12)
        v.addWidget(self.picture, 1)
        inner = QVBoxLayout()
        inner.setContentsMargins(16, 4, 16, 0)
        inner.setSpacing(10)
        v.addLayout(inner)
        self.status = QLabel()
        self.status.setWordWrap(True)
        inner.addWidget(self.status)
        self.webcam_button = QPushButton("Turn webcam on", checkable=True)
        self.webcam_button.setMinimumHeight(44)
        self.webcam_button.setStyleSheet("QPushButton:checked { background: #c62828; color: white; border: none; border-radius: 4px; }")
        self.webcam_button.clicked.connect(self.set_webcam)
        inner.addWidget(self.webcam_button)

        form = QFormLayout()
        self.sliders = {}
        for key, label in (("zoom", "Zoom"), ("ev", "Brightness")):
            s, value = QSlider(Qt.Orientation.Horizontal), QLabel()
            value.setMinimumWidth(44)
            value.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
            s.setAccessibleName(label)
            s.valueChanged.connect(lambda n, k=key: self.slide(k, n))
            row = QHBoxLayout()
            row.addWidget(s, 1)
            row.addWidget(value)
            form.addRow(label, row)
            self.sliders[key] = (s, value)
        inner.addLayout(form)

        grid = QGridLayout()
        self.flip = QPushButton("Front / back")
        self.flip.clicked.connect(lambda: self.send("switch", 1))
        grid.addWidget(self.flip, 0, 0)
        self.toggles = {}
        for n, (key, label) in enumerate((("torch", "Light"), ("mirror", "Mirror"), ("afLock", "Lock focus"), ("aeLock", "Lock brightness"))):
            b = QPushButton(label, checkable=True)
            b.clicked.connect(lambda on, k=key: self.send(k, int(on)))
            self.toggles[key] = b
            grid.addWidget(b, (n + 1) // 3, (n + 1) % 3)
        self.turn = QComboBox()
        self.turn.setAccessibleName("Turn")
        for label, value in (("Turns with the phone", -1), ("Not turned", 0), ("Turned right", 90), ("Upside down", 180), ("Turned left", 270)):
            self.turn.addItem(label, value)
        self.turn.activated.connect(lambda _: self.send("turn", self.turn.currentData()))
        grid.addWidget(self.turn, 1, 2)
        inner.addLayout(grid)

        links = QHBoxLayout()
        more = QPushButton("More settings", flat=True)
        more.setToolTip("Resolution, quality and shape, in the browser")
        more.clicked.connect(lambda: self.phone and QDesktopServices.openUrl(QUrl(self.phone.page)))
        other = QPushButton("Other phone", flat=True)
        other.clicked.connect(lambda: self.ask_code(""))
        links.addWidget(more)
        links.addStretch(1)
        links.addWidget(other)
        inner.addLayout(links)
        return page

    # ---- finding and pairing
    def ask_code(self, note):
        self.set_webcam(False)
        self.preview.want(None)
        self.connected = False
        self.pair_note.setText(note)
        self.code.clear()
        self.pages.setCurrentIndex(0)
        self.search()

    def search(self):
        if self.searching:
            return
        self.searching = True

        def work():
            try:
                phones, blocked = core.find()
            except OSError:
                phones, blocked = [], False
            try:
                self.found.emit(phones, blocked)
            except RuntimeError:
                pass  # the app closed meanwhile
        threading.Thread(target=work, daemon=True).start()

    def on_found(self, phones, blocked):
        self.searching = False
        if self.pages.currentIndex() == 0:
            chosen = self.phones.currentRow()
            if [(p.id, p.host) for p in phones] != [(p.id, p.host) for p in self.results]:
                self.results = phones
                self.phones.clear()
                self.phones.addItems([f"{p.name}   {p.host}" for p in phones])
                self.phones.setCurrentRow(max(0, min(chosen, len(phones) - 1)) if phones else -1)
            if blocked and not phones:
                self.pair_note.setText("A VPN or firewall on this computer blocks the home network. Turn the VPN off, or allow local devices in it.")
            elif not phones:
                self.pair_note.setText("Looking for phones… The phone and this computer must be on the same network.")
            elif self.pair_note.text().startswith(("Looking", "A VPN")):
                self.pair_note.setText("Found. Now type the code from the phone's screen.")
                self.code.setFocus()
            return
        if self.phone and not self.connected:
            same = [p for p in phones if p.id == self.phone.id]
            if same and (same[0].host, same[0].video, same[0].control) != (self.phone.host, self.phone.video, self.phone.control):
                self.phone.host, self.phone.video, self.phone.control = same[0].host, same[0].video, same[0].control
                core.save(self.phone, self.told)
                self.tick()
            elif not same:
                vpn = core.vpn_in_the_way(self.phone.host)
                self.message = (f"A VPN ({vpn}) on this computer blocks your home network. Turn it off, or allow local devices in it."
                                if vpn or blocked else f"Can't reach {self.phone.name}. {START_PHONE}").replace(" (None)", "")
                self.show_status()

    def pair(self):
        if not self.code.text().strip():
            self.pair_note.setText("Type the code first: the 8 characters at the end of the address on the phone's screen "
                                   "(tap the i there if you don't see it).")
            self.code.setFocus()
            return
        typed = core.parse(self.code.text())
        if isinstance(typed, core.Phone):
            phone = typed
        elif typed and 0 <= self.phones.currentRow() < len(self.results):
            p = self.results[self.phones.currentRow()]
            phone = core.Phone(p.host, typed, p.video, p.control, p.id, p.name)
        else:
            self.pair_note.setText("Pick a phone and type its 8-character code, or type the whole address."
                                   if typed else "That is not a code or an address. The code has 8 letters and numbers.")
            return
        self.pair_note.setText("Connecting…")
        self.ask(phone, "state", lambda status, body: self.paired(phone, status, body))

    def paired(self, phone, status, body):
        if status == 200:
            self.phone, self.misses = phone, 0
            self.on_state(phone, 200, body)
            core.save(self.phone, self.told)
            self.pages.setCurrentIndex(1)
            self.update_streams()
        else:
            self.pair_note.setText("Wrong code. Look again at the phone's screen." if status == 404
                                   else "The phone does not answer. " + START_PHONE)

    # ---- talking to the phone
    def ask(self, phone, path, done):
        request = QNetworkRequest(QUrl(phone.page + path))
        reply = self.net.get(request)

        def finished():
            status = reply.attribute(QNetworkRequest.Attribute.HttpStatusCodeAttribute) or 0
            done(status, bytes(reply.readAll()))
            reply.deleteLater()
        reply.finished.connect(finished)

    def send(self, key, value):
        if not self.connected:
            return
        self.touched[key] = 2  # don't let an older answer move the control back
        self.commands.send(self.phone, key, value)

    def tick(self):
        if self.pages.currentIndex() == 0:
            self.search()
            return
        self.touched = {k: n - 1 for k, n in self.touched.items() if n > 1}
        if not self.connected:
            self.search()
        if self.phone and not self.asking:
            self.asking = True
            phone = self.phone

            def done(status, body):
                self.asking = False
                if phone is self.phone and self.pages.currentIndex() == 1:
                    self.on_state(phone, status, body)
            self.ask(phone, "state", done)

    def on_state(self, phone, status, body):
        if status == 404:
            self.ask_code("The code on the phone has changed. Type the new one.")
            return
        try:
            state = json.loads(body) if status == 200 else None
        except ValueError:
            state = None
        if not isinstance(state, dict):
            self.misses += 1
            if self.misses >= 2 or not self.connected:
                self.connected = False
                self.message = self.message or "Connecting…"
        else:
            self.misses, self.connected, self.message, self.state = 0, True, "", state
            if state.get("id") and (state["id"], state.get("name")) != (phone.id, phone.name):
                phone.id, phone.name = str(state["id"]), str(state.get("name", "Phone"))[:40]
                core.save(self.phone, self.told)
            self.show_state()
        self.update_streams()
        self.show_status()

    # ---- webcam and preview
    def set_webcam(self, on):
        if on and not core.webcam_device():
            self.show_status()
            self.set_up_webcam()
            return
        self.webcam_on = bool(on)
        self.update_streams()
        self.show_status()

    def set_up_webcam(self):
        self.message = "Setting up the webcam once. Type your password in the window that opens."
        self.show_status()
        p = QProcess(self)

        def done(code, _):
            self.message = ""
            if core.webcam_device():
                self.set_webcam(True)
            else:
                self.message = "The webcam was not set up. " + bytes(p.readAllStandardOutput()).decode(errors="replace").strip()
                self.show_status()
        p.finished.connect(done)
        p.start("pkexec", [str(Path(__file__).resolve().parent.parent / "setup-webcam.sh")])

    def update_streams(self):
        """The preview only runs while someone can see it; the webcam also with the window closed."""
        device = core.webcam_device() if self.webcam_on else None
        ready = self.phone and self.connected
        # the webcam keeps trying by itself when the phone is away for a moment
        if not self.webcam_on:
            self.webcam.want(None)
        elif ready and device:
            self.webcam.want(core.webcam_command(self.phone, device))
        self.preview.want(core.preview_command(self.phone, W, H) if ready and self.isVisible() and not self.isMinimized() else None)

    def show_state(self):
        s = self.state
        for key, (slider, _) in self.sliders.items():
            if key in self.touched or slider.isSliderDown():
                continue
            scale = 10 if key == "zoom" else 1
            low, high = round(s.get(key + "Min", 0) * scale), round(s.get(key + "Max", 0) * scale)
            slider.blockSignals(True)
            slider.setRange(low, high)
            slider.setValue(round(s.get(key, 0) * scale))
            slider.blockSignals(False)
            self.label(key, slider.value())
        for key, b in self.toggles.items():
            if key not in self.touched:
                b.setChecked(bool(s.get(key)))
        if "turn" not in self.touched and not self.turn.view().isVisible():
            self.turn.setCurrentIndex(max(0, self.turn.findData(s.get("turnSetting", -1))))

    def label(self, key, n):
        self.sliders[key][1].setText(f"{n / 10:.1f}×" if key == "zoom" else f"{n:+d}" if n else "0")

    def slide(self, key, n):
        self.label(key, n)
        self.send(key, n / 10 if key == "zoom" else n)

    def show_status(self):
        if not hasattr(self, "tray"):
            return
        live = self.webcam_on and self.connected and self.webcam.p.state() == QProcess.ProcessState.Running
        s = self.state
        trouble = self.message or (s.get("error") if self.connected else "") or ""
        if trouble:
            text = trouble
        elif self.webcam_on and self.webcam.problem:
            text = ("The webcam is used by another program. Is the phonecam command still running?" if "busy" in self.webcam.problem.lower()
                    else "The webcam stopped. Trying again.")
        elif self.connected:
            text = f"{self.phone.name}: {s.get('measuredFps', 0)} fps, battery {s.get('battery', '?')}%, {s.get('temperature', '?')} °C"
            if s.get("temperature", 0) >= 43:
                text += ". The phone is hot: use its dark screen button, or stop for a while."
            if live:
                text += f'\nChoose "{core.WEBCAM_NAME}" in Zoom, Teams or the browser.'
        else:
            text = "Connecting…"
        self.picture.say(trouble or "Connecting…")
        if trouble and not self.connected:  # the big text above already says it
            text = "The webcam goes on by itself when the phone is back." if self.webcam_on else ""
        self.status.setText(text)
        missing = not core.webcam_device()
        self.webcam_button.setText("Set up the webcam (once, asks for your password)" if missing
                                   else "Turn webcam off" if self.webcam_on else "Turn webcam on")
        self.webcam_button.setChecked(self.webcam_on)
        self.webcam_button.setEnabled(missing or self.connected or self.webcam_on)
        self.tray_webcam.setChecked(self.webcam_on)
        self.tray_webcam.setEnabled(self.connected or self.webcam_on)
        for w in (self.flip, self.turn, *(x[0] for x in self.sliders.values()), *self.toggles.values()):
            w.setEnabled(self.connected)
        if self.connected:
            self.toggles["torch"].setEnabled(bool(s.get("hasTorch")))
            self.toggles["afLock"].setEnabled(bool(s.get("hasFocus")))
        if getattr(self, "shown_live", None) != live:
            self.shown_live = live
            self.tray.setIcon(icon(live))
        self.tray.setToolTip("PhoneCam: webcam is on" if live else "PhoneCam: webcam on, waiting for the phone" if self.webcam_on else "PhoneCam: webcam is off")

    # ---- window
    def open(self):
        self.setWindowState(self.windowState() & ~Qt.WindowState.WindowMinimized)
        self.show()
        self.raise_()
        self.activateWindow()

    def toggle_window(self):
        self.hide() if self.isVisible() and self.isActiveWindow() else self.open()

    def showEvent(self, e):
        super().showEvent(e)
        QTimer.singleShot(0, self.update_streams)

    def hideEvent(self, e):
        super().hideEvent(e)
        QTimer.singleShot(0, self.update_streams)

    def changeEvent(self, e):
        super().changeEvent(e)
        if e.type() == e.Type.WindowStateChange:
            QTimer.singleShot(0, self.update_streams)

    def closeEvent(self, e):
        e.accept()  # only hides it: the app lives in the tray
        if not QSystemTrayIcon.isSystemTrayAvailable():
            QApplication.quit()
        elif not self.told:
            self.told = True
            core.save(self.phone, True)
            self.tray.showMessage("PhoneCam keeps running", "It is in the tray. Right-click its icon to quit.", icon(False), 6000)

    def shutdown(self):
        self.timer.stop()
        self.preview.close()
        self.webcam.close()


def main():
    app = QApplication(sys.argv)
    app.setApplicationName("PhoneCam")
    app.setDesktopFileName("phonecam")
    app.setQuitOnLastWindowClosed(False)
    # one app only: a second start opens the first one's window
    name = os.path.join(os.environ.get("XDG_RUNTIME_DIR", "/tmp"), "phonecam-app.sock")
    other = QLocalSocket()
    other.connectToServer(name)
    if other.waitForConnected(500):
        return 0
    QLocalServer.removeServer(name)
    server = QLocalServer()
    server.setSocketOptions(QLocalServer.SocketOption.UserAccessOption)
    server.listen(name)
    window = Window()

    def called():
        c = server.nextPendingConnection()
        if c:
            c.deleteLater()
        window.open()
    server.newConnection.connect(called)
    app.aboutToQuit.connect(window.shutdown)
    signal.signal(signal.SIGTERM, lambda *_: app.quit())
    signal.signal(signal.SIGINT, lambda *_: app.quit())
    window.open()
    code = app.exec()
    server.close()
    return code


if __name__ == "__main__":
    sys.exit(main())
