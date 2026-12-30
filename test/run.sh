#!/usr/bin/env bash
# Tests the streaming and control servers with ffmpeg as the viewer. About 20 seconds, no phone needed.
set -uo pipefail
cd "$(dirname "$0")/.."
command -v javac >/dev/null || export PATH="$HOME/jdk-21/bin:$PATH"
T=build/test; mkdir -p $T; fail=0
ok() { if [ "$2" = 1 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }
ffmpeg -y -v error -f lavfi -i testsrc2=s=1920x1080:r=30 -t 3 -c:v libx264 -preset veryfast -b:v 8M -bf 0 -g 30 \
  -pix_fmt yuv420p -x264-params aud=1:scenecut=0 -f h264 $T/in.h264 || exit 1
S=src/io/github/ucslabs/phonecam
javac -nowarn -d $T/classes $S/Net.java $S/H264.java $S/RtspServer.java $S/Pairing.java $S/ControlServer.java $S/Finder.java test/ServerTest.java || exit 1
java -cp $T/classes io.github.ucslabs.phonecam.ServerTest $T/in.h264 16 > $T/server.log 2>&1 & srv=$!
trap 'kill $srv 2>/dev/null' EXIT
for _ in $(seq 50); do grep -q READY $T/server.log && break; sleep .1; done
U=rtsp://127.0.0.1:18554; H=http://127.0.0.1:18555
pull() { timeout 14 ffmpeg -y -v warning "${@:3}" -i $U/testcode -t "$2" -f null - > $T/$1.log 2>&1; echo $? > $T/$1.rc; }
pull tcp 6 -rtsp_transport tcp & p1=$!
pull default 6 & p2=$!                       # tries UDP first, must fall back
# a stuck viewer: asks for video, then never reads
( exec 3<>/dev/tcp/127.0.0.1/18554
  printf 'SETUP %s/testcode/trackID=0 RTSP/1.0\r\nCSeq: 1\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\nPLAY %s/testcode RTSP/1.0\r\nCSeq: 2\r\n\r\n' $U $U >&3
  sleep 10 ) & p3=$!
timeout 5 ffmpeg -v error -rtsp_transport tcp -i $U/wrongcode -t 1 -f null - > $T/wrong.log 2>&1; ok "wrong code gets no video" $(( $? != 0 ))
[ "$(curl -s -o /dev/null -w '%{http_code}' $H/wrongcode/state)" = 404 ]; ok "wrong code gets no controls" $(( $? == 0 ))
curl -s $H/testcode/ | grep -q page; ok "control page" $(( $? == 0 ))
curl -s $H/testcode/state | grep -q '"viewers":3'; ok "three viewers counted" $(( $? == 0 ))
[ "$(curl -s -X POST "$H/testcode/set?key=zoom&value=2.5")" = ok ]; ok "a setting is accepted" $(( $? == 0 ))
[ "$(curl -s -o /dev/null -w '%{http_code}' "$H/testcode/set?key=zoom&value=9")" = 404 ]; ok "GET cannot change settings" $(( $? == 0 ))
[ "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$H/testcode/set?key=x&value=%zz")" = 400 ]; ok "bad value refused" $(( $? == 0 ))
python3 - <<'P'; ok "answers a search, without the code" $(( $? == 0 ))
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(1)
s.sendto(b'PHONECAM? 1', ('127.0.0.1', 18556)); a = s.recvfrom(999)[0]
assert b'Test phone' in a and b'testcode' not in a
s.sendto(b'something else', ('127.0.0.1', 18556))
try: s.recvfrom(999); raise SystemExit(1)
except TimeoutError: pass
P
python3 test/pairing.py; ok "pairing rules" $(( $? == 0 ))
wait $p1 $p2 $p3
for n in tcp default; do
  ok "$n viewer finished beside a stuck one" $(( $(cat $T/$n.rc) == 0 ))
  ! grep -iE 'error|corrupt|missed|concealing|invalid' $T/$n.log; ok "$n viewer: clean pictures" $(( $? == 0 ))
done
wait $srv; ok "server ran to the end" $(( $? == 0 )); trap - EXIT
grep -q 'lastSet=x=$' $T/server.log; ok "server got the settings" $(( $? == 0 ))
grep -E 'FAIL|END' $T/server.log
exit $fail
