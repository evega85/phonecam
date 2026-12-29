# 2026-12-29: first test on a real Pixel 8a (Android 17, Wi-Fi)
**Results (0.1, no code change):** 5-second pulls at 1080p30, 1080p60 and 4K30 had every frame and no decode errors. 4K60 is not offered
by the camera interface. Zoom 0.53x really switches to the wide lens (back camera 0.53-8x, front 1-10x). Locks were accepted and
video kept running; front camera and screen off work. No crashes. 36.6 C before and after a few minutes (long run not tested).
**Delay:** 283 ms median (268-290, 5 tries, 1080p30) from switching the light on over the network to seeing it in the decoded video.
That includes the light's own start and the camera pipeline, so the picture delay alone is lower. OBS adds its own buffer: not measured.
**Open:** picture quality (lens was blocked) · an hour-long heat and battery run · delay inside OBS · webcam script with the virtual
camera · comparison with DroidCam and scrcpy · release key · sound, portrait, finding the phone by itself.
