# 2026-12-29: frozen picture in Teams
**Seen (owner):** the live picture was fine, Teams showed "Phone Camera" but the picture stood still.
**Measured:** ffmpeg wrote about 3240 pictures a second into the webcam instead of 30, using 3 CPU cores. A phone's timing is uneven, ffmpeg guesses
the rate from it at every start, and guessed wrong. The likely cause of the freeze; the preview was not affected.
**Second fault, found on the way:** when the stream dropped, ffmpeg let go of the webcam, and a browser then gives the camera up for good.
**Fix:** `linux/app/feeder.py` holds the webcam open for as long as it is on, always at 30 fps. Phone away: last picture for 3 s, then a dark one.
`linux/phonecam` uses it too.
**Checked:** `test/browser.py` (headless browser, real phone): 30 different pictures a second, and again after a cut stream. `test/run.sh`, `test/app.py`.
`PHONECAM_WEBCAM="OBS Virtual Camera"` runs the app tests on another virtual camera while the real one is in use.
**Confirmed (owner, same day):** the picture moves in Teams. **Open:** Zoom.
