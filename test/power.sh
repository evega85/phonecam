#!/usr/bin/env bash
# How much power each way of running takes, from the phone's own battery meter. test/power.sh SERIAL, about 4 minutes.
# Real phone, unlocked, NOT charging, PhoneCam open with the camera on, no other viewer. Power becomes heat, and shows it at once.
set -uo pipefail
cd "$(dirname "$0")/.."; S=${1:?serial from adb devices}; D="adb -s $S"; T=build/test; mkdir -p $T
ui() { $D shell uiautomator dump /sdcard/pc.xml >/dev/null 2>&1; $D shell cat /sdcard/pc.xml >$T/power.xml; $D shell rm -f /sdcard/pc.xml; }
tap() { ui; $D shell input tap $(python3 -c 'import re,sys
m=re.search(r"(?:text|content-desc)=\"%s\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\""%sys.argv[1],open(sys.argv[2]).read())
a=list(map(int,m.groups()));print((a[0]+a[2])//2,(a[1]+a[3])//2)' "$1" $T/power.xml); }
set_() { curl -s -m 4 -X POST "$H/set?key=$1&value=$2" >/dev/null; }
$D shell dumpsys battery | grep -q 'powered: true' && { echo "unplug the phone first"; exit 1; }
$D shell input tap 500 1500; sleep 1; ui
C=$(grep -oE 'rtsp://[^"&]*/[a-z2-9]{8}' $T/power.xml | head -1); C=${C##*/}
$D forward tcp:28555 tcp:8555 >/dev/null; $D forward tcp:28554 tcp:8554 >/dev/null; H=http://127.0.0.1:28555/$C
IP=$($D shell ip -4 -o addr show wlan0 | grep -oE 'inet [0-9.]+' | cut -d' ' -f2); U=rtsp://$IP:8554/$C
curl -sf -m 4 -o /dev/null $H/state || { echo "no answer: open PhoneCam, camera on, addresses shown (the i button)"; exit 1; }
v=; viewer() { [ -z "$v" ] || { kill $v; wait $v 2>/dev/null; v=; }; [ $1 = 0 ] || { ffmpeg -nostdin -v error -rtsp_transport tcp -i $U -c copy -f null - & v=$!; }; }
trap 'viewer 0; $D shell cmd thermalservice reset >/dev/null; set_ restAfter 60; $D forward --remove tcp:28554; $D forward --remove tcp:28555' EXIT
measure() { sleep 8; [ -z "$v" ] || kill -0 $v 2>/dev/null || echo "INVALID: the viewer stopped"; $D shell 'i=0; while [ $i -lt 12 ]; do echo $(cmd battery get -f current_now) $(cat /sys/class/power_supply/battery/voltage_now); sleep 1; i=$((i+1)); done' > $T/power.txt
  python3 - "$1" $T/power.txt "$(curl -s -m 4 $H/state | jq -r '"\(.measuredFps) fps, \(.viewers) viewers, resting \(.resting), \(.temperature) C, \(.error)"')" <<'P'
import statistics,sys
w=[abs(int(a))/1e6*int(b)/1e6 for a,b in (l.split() for l in open(sys.argv[2]) if len(l.split())==2)]
print(f"{statistics.mean(w):5.2f} W  (+-{statistics.pstdev(w)/len(w)**.5:.2f})  {sys.argv[1]:42} {sys.argv[3]}", flush=True)
P
}
$D shell cmd thermalservice override-status 0; set_ restAfter 0; $D shell input tap 500 1500; sleep 1
viewer 1; $D shell input tap 500 1500; measure "screen on, one viewer"
viewer 0; $D shell input tap 500 1500; measure "screen on, nobody watching"
viewer 1; $D shell input tap 500 1500; sleep .5; tap "Dark screen"; measure "dark, one viewer, 30 fps"
$D shell input tap 500 1500; sleep .5; $D shell input tap 500 1500; measure "screen on, one viewer, again"
$D shell input tap 500 1500; sleep .5; tap "Dark screen"
$D shell cmd thermalservice override-status 2; measure "dark, one viewer, heat level 2"
$D shell cmd thermalservice override-status 3; measure "dark, one viewer, heat level 3"
viewer 0; set_ restAfter 5; sleep 6; measure "dark, nobody watching: resting"
