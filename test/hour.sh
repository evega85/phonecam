#!/usr/bin/env bash
# A long call: test/hour.sh SERIAL [MINUTES]. Real phone, unplugged, cool, PhoneCam open with the camera on and the addresses shown.
# Watches like the webcam does, writes build/test/hour.csv every 30 s, stops early at 47 C battery or 12% charge.
set -uo pipefail
cd "$(dirname "$0")/.."; S=${1:?serial from adb devices}; MIN=${2:-60}; D="timeout 15 adb -s $S"; T=build/test; mkdir -p $T
$D shell input tap 500 1500; sleep 1; $D shell uiautomator dump /sdcard/pc.xml >/dev/null; $D shell cat /sdcard/pc.xml >$T/hour.xml; $D shell rm -f /sdcard/pc.xml
A=$(grep -oE 'rtsp://[^"&]*/[a-z2-9]{8}' $T/hour.xml | head -1); C=${A##*/}; IP=${A#rtsp://}; IP=${IP%%:*}; H=http://$IP:8555/$C
curl -sf -m 4 -o /dev/null $H/state || { echo "no answer: open PhoneCam, camera on, addresses shown (the i button)"; exit 1; }
: > $T/hour.drops
( while :; do ffmpeg -nostdin -v error -rtsp_transport tcp -timeout 5000000 -i "$A" -f null - 2>/dev/null; date +%T >> $T/hour.drops; sleep 1; done ) & v=$!
trap 'kill $v 2>/dev/null; pkill -P $v 2>/dev/null' EXIT
echo "minute,battery_c,skin_c,android_level,rate,fps,cooling,charge,watts" | tee $T/hour.csv; t=$SECONDS
while [ $((SECONDS-t)) -le $((MIN*60)) ]; do
  s=$(curl -s -m 4 $H/state | jq -r '[.temperature,.rate,.measuredFps,.cooling,.battery]|join(" ")'); read -r b r f c p <<<"${s:-0 0 0 0 99}"
  x=$($D shell 'dumpsys thermalservice | sed -n "/Current temperatures from HAL/,/Current cooling/p" | grep "mName=VIRTUAL-SKIN,"; dumpsys thermalservice | grep "Thermal Status"; echo I $(cmd battery get -f current_now) $(cat /sys/class/power_supply/battery/voltage_now)')
  skin=$(grep -oE 'mValue=[0-9.]+' <<<"$x" | head -1 | cut -d= -f2); lvl=$(grep -oE 'Status: [0-9]' <<<"$x" | head -1 | cut -c9); w=$(awk '/^I/{printf "%.2f",($2<0?-$2:$2)*$3/1e12}' <<<"$x")
  printf '%s,%s,%.1f,%s,%s,%s,%s,%s,%s\n' $(((SECONDS-t)/60)) $b ${skin:-0} "${lvl:-?}" $r $f $c $p "$w" | tee -a $T/hour.csv
  [ "$p" -gt 12 ] && awk "BEGIN{exit !($b<47)}" || { echo "stopped early to protect the phone"; break; }
  sleep 27
done
echo "times the video dropped: $(wc -l < $T/hour.drops)"
