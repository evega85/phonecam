#!/usr/bin/env bash
# Run once as root: creates two virtual webcams, "Phone Camera" (for phonecam) and "OBS Virtual Camera", also after a restart.
# Undo: rm /etc/modprobe.d/phonecam.conf /etc/modules-load.d/phonecam.conf; modprobe -r v4l2loopback
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "Run as root: pkexec $(readlink -f "$0")"; exit 1; }
modinfo v4l2loopback >/dev/null 2>&1 || { echo "v4l2loopback is missing. Debian/Ubuntu: apt install v4l2loopback-dkms"; exit 1; }
if [ -d /sys/module/v4l2loopback ]; then echo "v4l2loopback is already in use with other settings. Unload it first: modprobe -r v4l2loopback"; exit 1; fi
echo 'options v4l2loopback devices=2 video_nr=42,43 exclusive_caps=1,1 card_label="Phone Camera,OBS Virtual Camera"' >/etc/modprobe.d/phonecam.conf
echo v4l2loopback >/etc/modules-load.d/phonecam.conf
modprobe v4l2loopback
echo "Ready."
