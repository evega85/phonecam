#!/usr/bin/env python3
"""Does a real browser (like the one inside Teams and Zoom) keep getting moving pictures from the webcam?
browser.py CHROME WRITER_COMMAND...   Uses the "OBS Virtual Camera" device, so a running "Phone Camera" is not disturbed.
Half-way it kills the ffmpeg behind the feeder, like a Wi-Fi drop.
Example: browser.py chromium linux/app/feeder.py /dev/video43 rtsp://..."""
import http.server, json, subprocess, sys, tempfile, threading, time
PAGE = b"""<video id=v autoplay muted></video><canvas id=c width=64 height=36></canvas><script>
let n=0,moved=0,last='',log=[];const v=document.getElementById('v'),g=document.getElementById('c').getContext('2d',{willReadFrequently:true});
function f(){n++;g.drawImage(v,0,0,64,36);const h=g.getImageData(0,0,64,36).data.join();if(h!==last)moved++;last=h;v.requestVideoFrameCallback(f)}
(async()=>{try{await navigator.mediaDevices.getUserMedia({video:true});const d=(await navigator.mediaDevices.enumerateDevices()).find(x=>x.label.includes('OBS'));
const s=await navigator.mediaDevices.getUserMedia({video:{deviceId:{exact:d.deviceId},width:1280,height:720}});v.srcObject=s;v.requestVideoFrameCallback(f);
setInterval(()=>{fetch('/r',{method:'POST',body:JSON.stringify([n,moved,s.getVideoTracks()[0].readyState])});n=moved=0},1000)}catch(e){fetch('/r',{method:'POST',body:JSON.stringify(['error',String(e),''])})}})()
</script>"""
log = []
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(s): s.send_response(200); s.send_header('Content-Type', 'text/html'); s.end_headers(); s.wfile.write(PAGE)
    def do_POST(s):
        log.append(json.loads(s.rfile.read(int(s.headers['Content-Length'])))); print(round(time.monotonic() - t0), log[-1], flush=True); s.send_response(200); s.end_headers()
    def log_message(*a): pass
srv = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H); threading.Thread(target=srv.serve_forever, daemon=True).start(); t0 = time.monotonic()
writer = lambda: subprocess.Popen(sys.argv[2:], stdout=subprocess.DEVNULL)
w = writer(); time.sleep(3)
with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
    b = subprocess.Popen([sys.argv[1], '--headless=new', f'--user-data-dir={d}', '--use-fake-ui-for-media-stream', '--no-first-run', f'http://127.0.0.1:{srv.server_port}/'], stderr=subprocess.DEVNULL)
    time.sleep(9); before = log[-3:]; subprocess.run(['pkill', '-P', str(w.pid), 'ffmpeg']); print('-- stream cut'); time.sleep(9); after = log[-3:]
    b.terminate(); b.wait(); w.terminate(); w.wait()
good = lambda r: len(r) == 3 and all(isinstance(x[0], int) and x[1] >= 20 for x in r)
print('ok  ' if good(before) else 'FAIL', 'the picture moves'); print('ok  ' if good(after) else 'FAIL', 'it moves again after a restart')
sys.exit(not (good(before) and good(after)))
