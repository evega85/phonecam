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
        self.command, self.problem, self.line, self.told = None, "", None, None
        self.p = QProcess(parent)
        self.p.started.connect(self.tell)
        self.p.finished.connect(self.ended)
        self.p.errorOccurred.connect(lambda e: e == QProcess.ProcessError.FailedToStart and self.ended())
        if data:
            self.p.readyReadStandardOutput.connect(lambda: data(self.p.readAllStandardOutput().data()))
        self.again = QTimer(parent, singleShot=True, interval=1500)
        self.again.timeout.connect(self.go)

    def tell(self):
        if self.line and self.line != self.told and self.p.state() == QProcess.ProcessState.Running:
            self.told = self.line
            self.p.write(self.line.encode() + b"\n")

    def want(self, command, line=None):
        """A command to run, or None to stop. A line goes to its stdin, again whenever it changes."""
        self.line = line
        if command == self.command:
            self.tell()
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
            self.told = None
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
    answered = pyqtSignal(object, object, str, str)

    def __init__(self):
        super().__init__()
        self.setWindowTitle("PhoneCam")
        self.setWindowIcon(icon(False))
        self.phone, self.told = core.load()
        self.connected = self.searching = self.asking = self.webcam_on = False
        self.state, self.message, self.misses, self.touched = {}, "", 0, {}
        self.results = []
        self.waiting = None  # the question now on the phone
        self.commands = core.Commands()
        self.net = QNetworkAccessManager(self)
        self.net.setProxy(QNetworkProxy(QNetworkProxy.ProxyType.NoProxy))
        self.net.setTransferTimeout(2500)
        self.picture = Picture()
        self.preview = Stream(self, self.show_status, self.picture.feed)
        self.sending = False  # pictures of the phone really go to the webcam
        self.webcam = Stream(self, self.show_status, self.webcam_news)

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
        self.answered.connect(self.on_answer)
        self.timer = QTimer(self, interval=1000)
        self.timer.timeout.connect(self.tick)
        self.timer.start()
        self.pages.setCurrentIndex(1 if self.phone else 0)
        QTimer.singleShot(0, self.tick)

    # ---- layout
    def build_pairing(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(32, 28, 32, 24)
        v.setSpacing(12)

        def big(text, more):
            label = QLabel(text)
            f = label.font()
            f.setPointSize(f.pointSize() + more)
            label.setFont(f)
            label.setWordWrap(True)
            return label
        v.addWidget(big("Connect your phone", 5))
        steps = QLabel(f"1. {START_PHONE}\n2. Choose it here and press Connect.\n3. Tap Allow on the phone.")
        v.addWidget(steps)
        self.phones = QListWidget()
        self.phones.setAccessibleName("Phones found")
        self.phones.setStyleSheet("QListWidget::item { padding: 10px; }")
        self.phones.itemDoubleClicked.connect(lambda _: self.pair())
        v.addWidget(self.phones, 1)
        self.pair_note = big("Looking for phones…", 2)
        self.pair_note.setMinimumHeight(56)
        v.addWidget(self.pair_note)
        self.pair_button = QPushButton("Connect")
        self.pair_button.setMinimumHeight(44)
        self.pair_button.clicked.connect(self.pair)
        v.addWidget(self.pair_button)
        self.by_hand = QPushButton("Phone not in the list? Type its address", flat=True)
        self.by_hand.clicked.connect(self.show_code)
        v.addWidget(self.by_hand, 0, Qt.AlignmentFlag.AlignLeft)
        self.code = QLineEdit(placeholderText="Whole rtsp:// address from the phone, or just its last 8 characters")
        self.code.returnPressed.connect(self.pair)
        self.code.hide()
        v.addWidget(self.code)
        return page

    def show_code(self):
        self.by_hand.hide()
        self.code.show()
        self.code.setFocus()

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
        self.waiting = None
        self.pair_button.setText("Connect")
        self.set_webcam(False)
        self.preview.want(None)
        self.connected = False
        self.pair_note.setText(note or "Looking for phones…")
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
            if self.waiting:
                return
            if blocked and not phones:
                self.pair_note.setText("A VPN or firewall on this computer blocks the home network. Turn the VPN off, or allow local devices in it.")
            elif not phones:
                self.pair_note.setText("Looking for phones… The phone and this computer must be on the same network.")
            elif self.pair_note.text().startswith(("Looking", "A VPN")):
                self.pair_note.setText("Found. Press Connect.")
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
        if self.waiting:  # the button says Cancel now
            self.waiting = None
            self.pair_note.setText("Cancelled.")
            self.pair_button.setText("Connect")
            return
        row = self.phones.currentRow()
        chosen = self.results[row] if 0 <= row < len(self.results) else None
        text = self.code.text().strip()
        typed = core.parse(text)
        if text and not typed:
            self.pair_note.setText("That is not an address or a code. The code has 8 letters and numbers.")
        elif isinstance(typed, core.Phone):
            self.try_phone(typed)
        elif not chosen:
            self.pair_note.setText("No phone found yet. " + START_PHONE)
        elif typed:
            self.try_phone(core.Phone(chosen.host, typed, chosen.video, chosen.control, chosen.id, chosen.name))
        else:
            self.ask_phone(chosen)

    def try_phone(self, phone):
        self.pair_note.setText("Connecting…")
        self.ask(phone, "state", lambda status, body: self.paired(phone, status, body))

    def ask_phone(self, phone):
        """The person taps Allow on the phone, and no code has to be typed."""
        self.waiting = me = object()
        self.pair_note.setText(f"Asking {phone.name}…")
        self.pair_button.setText("Cancel")

        def tell(answer, value):
            try:
                self.answered.emit(me, phone, answer, value)
            except RuntimeError:
                pass  # the app closed meanwhile
        threading.Thread(target=lambda: tell(*core.ask_to_pair(phone, lambda n: tell("asked", str(n)), lambda: self.waiting is not me)),
                         daemon=True).start()

    def on_answer(self, me, phone, answer, value):
        if me is not self.waiting:
            return
        if answer == "asked":
            self.pair_note.setText(f"Now tap Allow on {phone.name}.\nThe number there must be {value}.")
            return
        self.waiting = None
        self.pair_button.setText("Connect")
        if answer == "yes":
            self.try_phone(core.Phone(phone.host, value, phone.video, phone.control, phone.id, phone.name))
            return
        self.pair_note.setText({
            "no": "It was not allowed on the phone.",
            "gone": "Nobody tapped Allow in time. Press Connect to ask again.",
            "busy": "The phone is not taking questions right now. Try again in a few seconds.",
            "old": "PhoneCam on the phone is an older version. Update it, or type the code."}.get(
                answer, "The phone does not answer. " + START_PHONE))
        if answer == "old":
            self.show_code()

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
            self.ask_code("The phone has a new code. Press Connect to allow this computer again.")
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

    def webcam_news(self, data):
        """The feeder says "live" or "waiting"; None when it ended."""
        words = data.split() if data else []
        sending = words[-1] == b"live" if words else self.sending and data is not None
        if sending != self.sending:
            self.sending = sending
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
        # once on, the feeder stays until it is turned off: it holds the webcam while the phone is away
        if not self.webcam_on:
            self.webcam.want(None)
        elif ready and device:
            self.webcam.want(core.webcam_command(device), self.phone.stream)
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
        live = self.webcam_on and self.connected and self.sending
        s = self.state
        trouble = self.message or (s.get("error") if self.connected else "") or ""
        if trouble:
            text = trouble
        elif self.webcam_on and self.webcam.problem:
            text = ("The webcam is used by another program. Is the phonecam command still running?" if "busy" in self.webcam.problem.lower()
                    else "The webcam stopped. Trying again.")
        elif self.connected:
            text = f"Connected to {self.phone.name}: {s.get('measuredFps', 0)} fps, battery {s.get('battery', '?')}%, {s.get('temperature', '?')} °C"
            if s.get("cooling", 0) >= 3:
                text += "\nPhone is hot, running lighter. Take its case off, or stop for a while."
            elif s.get("cooling", 0) > 0:
                text += "\nPhone is warm, running lighter."
            if live:
                text += f'\nWebcam is on: choose "{core.WEBCAM_NAME}" in Zoom, Teams or the browser.'
            elif self.webcam_on:
                text += "\nStarting the webcam…"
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
