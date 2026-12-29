# 2026-12-29: camera-style screen, video follows the phone (0.3)
**Why (owner):** it should work like a normal camera app and turn by itself.
**What:** screen locked to portrait with a round start/stop button, front/back, light, dark screen, addresses, zoom steps and pinch.
Icons and text turn with the phone. The video turns and changes shape 0.5 s after the phone does; the control page can fix it instead.
**Also:** buttons are redrawn only on a change (before: every second).
**Checked:** `test/run.sh` and `test/device.sh` on the emulator, with simulated tilt.
**OBS lost the picture:** a VPN on the computer blocked the home network; the phone was fine. First blamed on the phone by mistake.
Sign of it: `ip route get PHONE` shows the VPN device, and the router does not answer either.
**Open:** try 0.3 on the Pixel. A phone with a new address still needs the new one typed into OBS.
