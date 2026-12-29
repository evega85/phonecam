# 2026-12-29: camera switch, turn and mirror (0.2)
**What:** front/back switch and 90 degree turn on the phone and the control page, mirror on the page. `Turner` (OpenGL) does it, and is
skipped when nothing is turned. Switching camera while turned a quarter picks the other quarter turn, so an upright phone stays upright.
Video time now follows one clock across restarts.
**Bug found by the test:** corner positions were in Java memory that could be freed while GL used it (picture tore into triangles); now a GL buffer.
**Checked:** `test/run.sh`, `test/device.sh` (22 checks, emulator). `linux/phonecam` into the real v4l2loopback device: 1080p30 read back.
**Open:** turn and mirror on the Pixel 8a, webcam in Zoom/Teams, plus the open items of the Pixel test entry.
