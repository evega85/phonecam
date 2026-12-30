#!/usr/bin/env bash
# Puts PhoneCam in the start menu and the phonecam command in ~/.local/bin, for this user. No admin needed.
# Undo: linux/install.sh --remove
set -euo pipefail
here="$(dirname "$(readlink -f "$0")")"
data="${XDG_DATA_HOME:-$HOME/.local/share}"; entry="$data/applications/phonecam.desktop"; bin="$HOME/.local/bin/phonecam"
if [ "${1:-}" = --remove ]; then
  rm -f "$entry"; [ -L "$bin" ] && rm -f "$bin"
  echo "Removed. The virtual cameras stay: see setup-webcam.sh."; exit
fi
for c in ffmpeg setpriv ip; do command -v $c >/dev/null || { echo "Missing: $c"; exit 1; }; done
/usr/bin/python3 -c 'import PyQt6.QtWidgets, PyQt6.QtNetwork' 2>/dev/null || { echo "Missing: PyQt6. Debian/Ubuntu: apt install python3-pyqt6"; exit 1; }
mkdir -p "$data/applications" "$HOME/.local/bin"
cat >"$entry" <<D
[Desktop Entry]
Type=Application
Name=PhoneCam
Comment=Use your phone as a webcam
Exec=/usr/bin/python3 "$here/app/phonecam_app.py"
Icon=$here/app/phonecam.svg
Categories=AudioVideo;Video;
Keywords=webcam;camera;phone;
D
ln -sfn "$here/phonecam" "$bin"
command -v update-desktop-database >/dev/null && update-desktop-database "$data/applications" || true
echo "PhoneCam is in the start menu."
