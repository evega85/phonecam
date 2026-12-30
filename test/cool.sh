#!/usr/bin/env bash
# Tests what keeps the phone cool: resting, waking, the dark screen, heat steps. test/cool.sh SERIAL, about 1.5 minutes.
# Works on a phone or emulator, unlocked. Uses Android's own pretend heat, and puts it back.
set -uo pipefail
cd "$(dirname "$0")/.."; S=${1:?serial from adb devices}; D="adb -s $S"; A=io.github.ucslabs.phonecam; T=build/test; mkdir -p $T; fail=0
ok() { if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }
ui() { $D shell uiautomator dump /sdcard/pc.xml >/dev/null 2>&1; $D shell cat /sdcard/pc.xml >$T/cool.xml; $D shell rm -f /sdcard/pc.xml; }
tap() { ui; local xy; xy=$(python3 -c 'import re,sys
m=re.search(r"(?:text|content-desc)=\"%s\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\""%sys.argv[1],open(sys.argv[2]).read())
a=list(map(int,m.groups()));print((a[0]+a[2])//2,(a[1]+a[3])//2)' "$1" $T/cool.xml) && $D shell input tap $xy; }
st() { curl -s -m 4 $H/state | jq -r "$1"; }
set_() { curl -s -m 4 -X POST "$H/set?key=$1&value=$2" >/dev/null; }
camera() { $D shell dumpsys media.camera | sed -n '/Active Camera Clients/,/^\]/p' | grep -q $A; }
trap '$D shell cmd thermalservice reset >/dev/null; $D forward --remove tcp:28554; $D forward --remove tcp:28555; kill ${v:-} 2>/dev/null' EXIT
$D shell input keyevent WAKEUP; $D shell am start -W -n $A/.MainActivity >/dev/null; sleep 1; ui
grep -q 'content-desc="Stop"' $T/cool.xml || { tap Start; sleep 2; ui; }
C=$(grep -oE 'rtsp://[^"&]*/[a-z2-9]{8}' $T/cool.xml | head -1); C=${C##*/}
$D forward tcp:28554 tcp:8554 >/dev/null; $D forward tcp:28555 tcp:8555 >/dev/null
U=rtsp://127.0.0.1:28554/$C; H=http://127.0.0.1:28555/$C; $D shell cmd thermalservice override-status 0
F0=$(st .fps)
set_ restAfter 5; sleep 8; [ "$(st .resting)" = true ] && ! camera; ok "nobody watching: the camera rests" $?
[ "$(curl -s -m 3 -o /dev/null -w '%{http_code}' http://127.0.0.1:28555/wrongcod/state)" != 200 ]; timeout 4 ffprobe -v quiet -rtsp_transport tcp rtsp://127.0.0.1:28554/wrongcod
[ "$(st .resting)" = true ]; ok "a wrong code does not wake it" $?
$D shell input keyevent SLEEP; sleep 2; t=$(date +%s%N)
timeout 15 ffmpeg -v error -rtsp_transport tcp -i $U -frames:v 1 -f null - ; r=$?; ms=$(( ($(date +%s%N)-t)/1000000 )); [ $r = 0 ] && [ $ms -lt 6000 ]; ok "a viewer wakes it with the screen off (first picture after $ms ms)" $?
sleep 8; [ "$(st .resting)" = true ]; ok "rests again when the viewer has left" $?
$D shell input keyevent WAKEUP; $D shell wm dismiss-keyguard; $D shell am start -W -n $A/.MainActivity >/dev/null; sleep 2; [ "$(st .resting)" = false ] && camera; ok "opening the app wakes it" $?
timeout 85 ffmpeg -v error -rtsp_transport tcp -i $U -progress $T/cool.progress -stats_period 0.5 -f null - 2>$T/cool.log & v=$!
sleep 3; id=$(st .viewers); w=$SECONDS
# level 2 wants 24, or 15 on a camera without it
M=15; $D shell dumpsys media.camera | grep -A8 'aeAvailableTargetFpsRanges (' | grep -E '\[[0-9 ]+\]' | grep -v : | grep -qw 24 && M=24
for x in "2 $M" "3 15" "4 15"; do set -- $x; $D shell cmd thermalservice override-status $1; sleep 3.5
now=$(st '"\(.rate) \(.cooling) \(.measuredFps) \(.error)"'); read -r r c m e <<<"$now"
[ "$r" = $2 ] && [ "$c" = $1 ] && [ "$m" -ge $(($2-4)) ] && [ "$m" -le $(($2+3)) ] && [ "$e" = null ]; ok "heat level $1: asked for $r, got $m pictures a second" $?; done
$D shell cmd thermalservice override-status 0; sleep 4; [ "$(st .rate)" = 15 ]; ok "stays slow for a while after cooling down" $?
kill -0 $v 2>/dev/null && [ "$(st .viewers)" = "$id" ]; ok "the viewer never dropped" $?
left=$((34-SECONDS+w)); [ $left -le 0 ] || sleep $left; ui; grep -q 'Dark screen is on' $T/cool.xml; ok "the screen goes dark by itself" $?
$D shell input tap 500 1500; sleep 1; ui; ! grep -q 'Dark screen is on' $T/cool.xml; ok "a tap brings it back" $?
[ "$(st '.measuredFps>=11')" = true ]; ok "video kept going" $?
kill $v 2>/dev/null; set_ restAfter 60; tap Stop; exit $fail
