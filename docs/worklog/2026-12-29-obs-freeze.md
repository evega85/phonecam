# 2026-12-29: OBS froze when the picture turned (0.4)
**Cause:** OBS (33.0.3) Media Source freezes when the picture size changes in the middle of a stream, until the old size returns. 0.3
changed from wide to tall with the phone. Front/back alone did not freeze it on the emulator.
**Fix:** the frame keeps one size; the turned picture is fitted in with black bars. Shape (wide or tall) is a setting. A wanted change of
shape or resolution disconnects viewers, and OBS reconnects by itself (under 16 s). The stream's clock can no longer step back at a switch.
**Test gap closed:** `device.sh` only checked that a viewer stayed connected; `test/continuity.py` now checks that pictures keep coming.
**Checked:** 31 device checks on the emulator, and a real OBS on a hidden desktop through turns, a camera switch and a shape change.
**Open:** the same on the Pixel; heat there: 42.7 C after about 20 minutes of use, charging state not checked.
