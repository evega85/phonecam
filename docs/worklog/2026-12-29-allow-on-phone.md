# 2026-12-29: Allow on the phone instead of typing a code (0.6)
**Why (owner):** pressed Connect with an empty code box, and nothing showed what was wrong or whether it was connected.
**What:** Connect asks the phone, the phone shows "Allow NAME to use this camera?" with a number that both screens share, one tap connects.
A notification asks when the app is not in front. Typing the address stays as a backup. The window now says "Connected to", and says the
webcam is on only once pictures really arrive (before: once ffmpeg had started).
**Checked:** `test/run.sh` with `test/pairing.py`, `test/device.sh`, `test/app.py`, and the question itself on the emulator.
**Open:** the whole path with the real Pixel, Zoom and Teams.
