# PhoneCam
Use an Android phone as a camera for OBS, VLC, Zoom, Teams or a browser. Free, no ads, no account, no internet: the video goes
straight from the phone to your computer. The whole app is about 70 KB and uses no outside libraries.

- 720p, 1080p or 4K, 30 or 60 frames per second (what the phone's camera allows)
- Zoom, brightness, light and focus, brightness and colour locks from the computer's browser
- Front or back camera, the video turns with the phone (or stays fixed), mirror
- Keeps running with the screen dark or off
- Works over Wi-Fi or USB

## Use it
1. Open PhoneCam on the phone (Android 11 or newer), press the red button. The picture turns with the phone. Sideways fills the frame; upright has bars at the sides,
   unless you choose Shape: Tall on the control page.
2. **OBS:** Sources, +, Media Source, untick "Local File", put the phone's `rtsp://` address in Input, set Network Buffering to 0 MB.
   VLC: Media, Open Network Stream.
3. **Controls:** open the phone's `http://` address in a browser.

**Webcam on Linux (Zoom, Teams, browsers):** run `linux/install.sh`, open PhoneCam from the start menu, choose the phone, press Connect
and tap Allow on the phone.
Press "Turn webcam on", then choose "Phone Camera" in Zoom or Teams. Closing the window keeps it running in the tray; right-click the
tray icon to quit. The first time it asks for your password to create the virtual camera. Needs ffmpeg, PyQt6 and v4l2loopback.
Without a window: `linux/phonecam --help` (also for USB).

**No picture?** Check that the camera is on, that the address is still the same, and that no VPN on the computer blocks your home network
(NordVPN: `nordvpn set lan-discovery on`).

## Privacy
- A computer gets the code only after you tap Allow on the phone. Check that both screens show the same number.
- Anyone on your network **who has the code** can see the camera and use the controls. "New code" (while stopped) locks out old ones.
- The code and the video are not encrypted on the network, so use it on networks you trust, or over USB.
- The phone tells computers on the same network its name while the camera is on, never the code.
- Connections from the internet or the mobile network are refused.

## Not there yet
Sound. The Linux window over USB. Windows and Mac.

## Build and test
`./build.sh` (JDK 17+, Android SDK 36) makes `build/phonecam.apk`. `test/run.sh` tests the servers on the computer;
`test/device.sh SERIAL` tests the app on a phone or emulator; `test/app.py` tests the Linux app.

License: GPL-3.0
