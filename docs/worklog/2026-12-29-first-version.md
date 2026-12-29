# 2026-12-29: first version (0.1)
**What:** Android app that sends the phone camera as RTSP/H.264, browser controls, Linux webcam script.
**Decisions (owner):** build our own instead of DroidCam; for the team first, may go public later.
**Decisions (engineering):** own small RTSP server, no libraries; 8-character code in the address; local network only; video only.
**Checked:** `test/run.sh` (servers with ffmpeg, stuck viewer, wrong code) and `test/device.sh` on an Android 16 emulator.
**Open:** try on a real Pixel 8a (delay, heat, 4K/60, lens switch by zoom, Wi-Fi) · webcam script with a real virtual camera
(needs `setup-webcam.sh`, admin) · compare with DroidCam and scrcpy · release key · sound, portrait, finding the phone by itself.
