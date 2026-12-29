# 2026-12-29: camera-style screen, video follows the phone (0.3)
**Why (owner):** it should work like a normal camera app and turn by itself.
**What:** screen locked to portrait with a round start/stop button, front/back, light, dark screen, addresses, zoom steps and pinch.
Icons and text turn with the phone. The video turns and changes shape 0.5 s after the phone does; the control page can fix it instead.
**Also:** buttons are redrawn only on a change (before: every second).
**Checked:** `test/run.sh` and `test/device.sh` on the emulator, with simulated tilt.
**Open:** the Pixel had left the network, so 0.3 is not on it yet. OBS lost the picture for the same reason: its address is a fixed
IP, so a phone with a new address needs the new one typed in. Finding the phone by itself would solve that.
