#!/usr/bin/env bash
# Tests the app on a phone or emulator: test/device.sh SERIAL. Restarts PhoneCam there and clears its settings. About 1 minute.
set -uo pipefail
cd "$(dirname "$0")/.."; S=${1:?serial from adb devices}; D="adb -s $S"; A=io.github.ucslabs.phonecam; T=build/test; mkdir -p $T; fail=0
ok() { if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }
ui() { $D shell uiautomator dump /sdcard/pc.xml >/dev/null 2>&1; $D shell cat /sdcard/pc.xml >$T/ui.xml; $D shell rm -f /sdcard/pc.xml; }
tap() { ui; local xy; xy=$(python3 -c 'import re,sys
m=re.search(r"(?:text|content-desc)=\"%s\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\""%sys.argv[1],open(sys.argv[2]).read())
a=list(map(int,m.groups()));print((a[0]+a[2])//2,(a[1]+a[3])//2)' "$1" $T/ui.xml) && $D shell input tap $xy; }
st() { curl -s -m 4 $H/state | jq -r "$1"; }
set_() { curl -s -m 4 -X POST "$H/set?key=$1&value=$2" >/dev/null; }
frames() { timeout 12 ffmpeg -v error -rtsp_transport tcp -i $U -t "$1" -progress - -f null - 2>$T/err.log | grep ^frame= | tail -1 | cut -d= -f2; }
$D install -r build/phonecam.apk >/dev/null; $D shell pm clear $A >/dev/null
for p in CAMERA POST_NOTIFICATIONS; do $D shell pm grant $A android.permission.$p 2>/dev/null; done
# Android's one-time "Viewing full screen" message would cover the app
[[ $S != emulator-* ]] || $D shell settings put secure immersive_mode_confirmations confirmed
$D logcat -c; $D shell input keyevent WAKEUP; $D shell am start -W -n $A/.MainActivity >/dev/null; sleep 1; tap Start; sleep 2
C=$(grep -oE 'rtsp://[^"&]*/[a-z2-9]{8}' $T/ui.xml | head -1); C=${C##*/}
$D forward tcp:28554 tcp:8554 >/dev/null; $D forward tcp:28555 tcp:8555 >/dev/null
U=rtsp://127.0.0.1:28554/$C; H=http://127.0.0.1:28555/$C
[ "$(st '.camera as $c|.cameras[]|select(.id==$c).name')" = Back ]; ok "starts on the back camera" $?
curl -s $H/ | grep -q 'PhoneCam controls'; ok "control page served" $?
n=$(frames 3); [ "${n:-0}" -ge 60 ]; ok "video ($n frames in 3 s)" $?
if [[ $S == emulator-* ]]; then $D emu redir add udp:28556:8556 >/dev/null
a=$(python3 -c 'import socket
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM);s.settimeout(3);s.sendto(b"PHONECAM? 1",("127.0.0.1",28556));print(s.recvfrom(999)[0].decode())')
name=$(jq -r .name <<<"$a"); [ "$(jq -r .id <<<"$a")" = "$(st .id)" ] && [[ $a != *$C* ]]; ok "answers a search, without the code ($name)" $?; fi
python3 test/continuity.py 127.0.0.1 28554 28555 $C; ok "a viewer's picture keeps moving through switches and turns" $?
Z=$(st 'if .zoomMax>=2.5 then 2.5 else .zoomMax end'); set_ zoom 2.5; set_ ev 3; set_ aeLock 1; set_ awbLock 1; set_ afLock 1; set_ torch 1; set_ mbps 8; sleep 1
[ "$(st '[.zoom,.ev,.aeLock,.awbLock,.afLock,.mbps]|tostring')" = "[$Z,3,true,true,true,8]" ]; ok "live settings (zoom $Z)" $?
set_ zoom 999; sleep .3; [ "$(st '.zoom==.zoomMax')" = true ]; ok "zoom kept in range" $?
set_ turn 0; set_ height 720; sleep 2.5; [ "$(st '[.height,.error,.measuredFps>10]|tostring')" = '[720,null,true]' ]; ok "resolution changed" $?
F=$(st '.cameras[]|select(.name=="Front").id'); [ -z "$F" ] || { set_ camera "$F"; sleep 2.5; [ "$(st '[.camera,.error,.measuredFps>10]|tostring')" = "[\"$F\",null,true]" ]; ok "camera changed while watching" $?; }
set_ camera "$(st '.cameras[]|select(.name=="Back").id')"; sleep 2.5
pic() { timeout 10 ffmpeg -y -v error -rtsp_transport tcp -i $U -ss 0.4 -frames:v 1 $T/$1.png; }
alike() { ffmpeg -hide_banner -i $T/plain.png -i $T/$1.png -lavfi "[0]$2,scale=320:320[a];[1]scale=320:320[b];[a][b]ssim" -f null - 2>&1 | grep -oE 'All:[0-9.]+' | cut -d: -f2; }
pic plain; sleep 1; pic later; base=$(alike later null)   # the scene may move by itself (the emulator shows a TV)
for t in "90 0 transpose=1 1" "270 0 transpose=2 1" "180 0 hflip,vflip 0" "0 1 hflip 0"; do set -- $t; set_ tall $4; set_ turn $1; set_ mirror $2; sleep 2.5; pic turned
  a=$(alike turned "$3"); size=$(ffprobe -v error -show_entries stream=width,height -of csv=p=0 $T/turned.png)
  want=1280,720; [ $(($1 % 180)) = 0 ] || want=720,1280
  [ "$size" = $want ] && python3 -c "import sys;sys.exit(not $a>$base-.04)"; ok "turn $1 mirror $2 ($size, likeness $a, unturned $base)" $?; done
set_ mirror 0; set_ turn 90; sleep 2.5; pic turned
a=$(ffmpeg -hide_banner -i $T/plain.png -i $T/turned.png -lavfi "[0]transpose=1,scale=320:320[a];[1]crop=404:720,scale=320:320[b];[a][b]ssim" -f null - 2>&1 | grep -oE 'All:[0-9.]+' | cut -d: -f2)
[ "$(ffprobe -v error -show_entries stream=width,height -of csv=p=0 $T/turned.png)" = 1280,720 ] && python3 -c "import sys;sys.exit(not $a>$base-.06)"; ok "upright picture inside a wide frame (likeness $a)" $?
set_ switch 1; sleep 2.5; [ "$(st '.camera as $c|[(.cameras[]|select(.id==$c).name),.turn,.error,.measuredFps>10]|tostring')" = '["Front",270,null,true]' ]; ok "switch to front keeps an upright phone upright" $?
if [[ $S == emulator-* ]]; then set_ switch 1; set_ turn -1
for t in "0:9.8:0 90" "9.8:0:0 0" "-9.8:0:0 180"; do set -- $t; $D emu sensor set acceleration $1 >/dev/null; sleep 3
[ "$(st '[.turn,.error,.measuredFps>10]|tostring')" = "[$2,null,true]" ]; ok "phone turned: video follows (turn $2)" $?; done; $D emu sensor set acceleration 0:9.8:0 >/dev/null; fi
set_ turn 0; sleep 1.5
# one viewer stays connected through everything below
timeout 60 ffmpeg -y -v error -rtsp_transport tcp -i $U -vf scale=320:180 -f null - 2>$T/long.log & v=$!
sleep 1; [ "$(st .viewers)" = 1 ]; ok "viewer counted" $?
$D shell input tap 500 1500; sleep .5; tap "Dark screen"; sleep 1.5; [ "$(st '.measuredFps>10')" = true ]; ok "runs with the dark screen" $?
$D shell input tap 500 1500; sleep 1; $D shell input keyevent HOME; sleep 2; [ "$(st '.measuredFps>10')" = true ]; ok "runs in the background" $?
$D shell input keyevent SLEEP; sleep 4; n=$(frames 3); [ "${n:-0}" -ge 60 ]; ok "video with the screen off ($n frames in 3 s)" $?
$D shell input keyevent WAKEUP; $D shell wm dismiss-keyguard; $D shell am start -W -n $A/.MainActivity >/dev/null; sleep 1.5
kill -0 $v 2>/dev/null; ok "the first viewer never dropped" $?
[ "$(st '[.height,.measuredFps>10]|tostring')" = '[720,true]' ]; ok "back on screen" $?
tap Stop; sleep 1.5; ! curl -s -m 2 $H/state >/dev/null; ok "Stop closes everything" $?
busy=1; for _ in 1 2 3 4 5 6; do $D shell dumpsys media.camera | sed -n '/Active Camera Clients/,/^\]/p' | grep -q "$A" || { busy=0; break; }; sleep .5; done
ok "camera released" $busy
tap Start; sleep 2; n=$(frames 2); [ "${n:-0}" -ge 40 ]; ok "starts again ($n frames in 2 s)" $?
kill $v 2>/dev/null; tap Stop
! $D logcat -d -s AndroidRuntime:E | grep -A12 "$A"; ok "no crashes" $?
$D logcat -d -s PhoneCam:* | grep -v '^---' | tail -8
$D forward --remove tcp:28554; $D forward --remove tcp:28555
exit $fail
