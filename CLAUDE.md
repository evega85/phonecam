# PhoneCam: notes for working on it
Meant to go public: no names, clients, private paths or addresses in code, docs, pictures or commits. Push or publish only after a yes.
- Plain Java and SDK tools, no Gradle, no libraries. Keep it that way.
- `CameraEngine` (camera to H.264, one thread) -> `RtspServer` (video, 8554) and `ControlServer` (web page, 8555), held by `CamService`.
  `Net`, `H264` and both servers have no Android classes, so `test/run.sh` can run them on the computer.
- A changed resolution or camera restarts the encoder but keeps viewers connected (new SPS/PPS travel in the stream).
- A slow viewer loses pictures up to the next key frame; never let a queue grow, that is delay.
- The screen is locked to portrait like camera apps; buttons turn by themselves. `CameraEngine` follows the tilt (0.5 s wait) and
  restarts the encoder, but the frame size stays the same: OBS freezes when it changes. A wanted size change disconnects viewers.
  `Turner` (OpenGL) turns and
  mirrors, and is only in the path when needed. A 0 degree turn must look the same as the direct path.
- targetSdk 36 on purpose: 37 needs the new local network permission.
- Linux app: `linux/app/core.py` (no Qt: settings, search, commands) and `phonecam_app.py` (window, tray). Two ffmpeg processes: the webcam runs
  with the window closed, the preview only while visible. Search: UDP 8556, answered by `Finder` with name and id, never
  the code. Ask addresses one by one too: ufw drops answers to a broadcast. Try search changes on the real network, not only on 127.0.0.1.
- `Pairing`: a computer asks, a tap on the phone hands over the code, once, to the address that asked. Refused for requests from web pages
  (Origin header, or a Host that is a name).
- `linux/app/feeder.py` is the only writer to the webcam. Keep `-r` in its ffmpeg command and never close the device between streams.
  `test/browser.py` checks both in a real browser.
- Heat: `CameraEngine.heat/wanted/restWhenIdle`, `MainActivity.darkWhenIdle`. Tests: `test/cool.sh`, `test/power.sh`. Never change the picture size for it.
- `test/app.py` needs the hidden desktop and the real `/dev/video42`; close the app first. The tray cannot be tested there.
- Emulator: `sdkmanager "emulator" "system-images;android-36;default;x86_64"`, AVD `phonecam` (pixel_8a), run with
  `-port 5600 -no-window -no-audio -gpu swiftshader_indirect`, then `test/device.sh emulator-5600`. Its back camera has no zoom.
- `test/device.sh` clears the app's settings on that phone (new code).
- Before a public release: a real signing key (not the debug key), kept safe; the package name cannot change afterwards.
- Testing with OBS on a hidden desktop: Flatpak ignores `--env=XDG_CONFIG_HOME`, and OBS then opens the real settings. Set it inside:
  `flatpak run --command=sh com.obsproject.Studio -c 'export XDG_CONFIG_HOME=...; exec obs --multi'` (folder not in /tmp).
