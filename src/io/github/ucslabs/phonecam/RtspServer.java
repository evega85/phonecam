package io.github.ucslabs.phonecam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Small RTSP server for one H.264 video track, sent inside the RTSP connection (TCP interleaved).
 * No Android classes, so it is tested on a computer.
 */
final class RtspServer {
    interface Listener {
        /** A viewer needs a full picture now. */
        void needKeyFrame();

        /** Someone with the code is about to watch: wake the camera if it rests. */
        default void wanted() { }
    }

    private static final int MAX_CLIENTS = 4, MAX_QUEUE = 12, MTU = 1400;

    private final String code;
    private final Listener listener;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final Object paramLock = new Object();
    private byte[] sps, pps;
    private ServerSocket server;
    private volatile boolean closed;

    RtspServer(String code, Listener listener) {
        this.code = code;
        this.listener = listener;
    }

    void start(int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        thread("rtsp-accept", this::accept);
    }

    void stop() {
        closed = true;
        quiet(server);
        disconnectAll();
    }

    /** Also forgets the old picture description, so whoever comes back waits for the new one. */
    void disconnectAll() {
        synchronized (paramLock) { sps = pps = null; }
        for (Client c : clients) c.close();
    }

    /** People really watching, not just connected. */
    int viewers() {
        int n = 0;
        for (Client c : clients) if (c.playing) n++;
        return n;
    }

    void setParameterSets(byte[] sps, byte[] pps) {
        synchronized (paramLock) {
            this.sps = sps;
            this.pps = pps;
            paramLock.notifyAll();
        }
    }

    /** One encoded picture. */
    void push(byte[] annexB, long ptsUs, boolean key) {
        if (viewers() == 0) return;
        List<byte[]> nals = H264.split(annexB);
        nals.removeIf(n -> H264.type(n) == H264.AUD);
        if (key) {
            synchronized (paramLock) {
                boolean has = false;
                for (byte[] n : nals) has |= H264.type(n) == H264.SPS;
                if (!has && sps != null) {
                    nals.add(0, sps);
                    nals.add(1, pps);
                }
            }
        }
        Frame f = new Frame(nals, ptsUs * 9 / 100, key);
        for (Client c : clients) c.offer(f);
    }

    private void accept() {
        while (!closed) {
            try {
                Socket s = server.accept();
                if (!Net.isLocal(s.getInetAddress()) || clients.size() >= MAX_CLIENTS) {
                    s.close();
                    continue;
                }
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                s.setSoTimeout(15000);
                Client c = new Client(s);
                clients.add(c);
                thread("rtsp-client", c::read);
            } catch (IOException e) {
                if (!closed) sleep(200);
            }
        }
    }

    private String sdp(String host) {
        synchronized (paramLock) {
            long end = System.currentTimeMillis() + 4000; // the camera may still be starting
            while (sps == null) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return null;
                try { paramLock.wait(left); } catch (InterruptedException e) { return null; }
            }
            Base64.Encoder b = Base64.getEncoder();
            return "v=0\r\no=- 1 1 IN IP4 " + host + "\r\ns=PhoneCam\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n"
                    + "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;profile-level-id="
                    + String.format("%02X%02X%02X", sps[1], sps[2], sps[3]) + ";sprop-parameter-sets="
                    + b.encodeToString(sps) + "," + b.encodeToString(pps) + "\r\na=control:trackID=0\r\n";
        }
    }

    private static final class Frame {
        final List<byte[]> nals;
        final long rtpTime;
        final boolean key;

        Frame(List<byte[]> nals, long rtpTime, boolean key) {
            this.nals = nals;
            this.rtpTime = rtpTime;
            this.key = key;
        }
    }

    private final class Client {
        final Socket socket;
        final ArrayDeque<Frame> queue = new ArrayDeque<>();
        final Random random = new Random();
        final int ssrc = random.nextInt();
        final String session = String.format("%08x", random.nextInt());
        int seq = random.nextInt(0x10000);
        int channel;
        boolean ready, waitKey = true;
        volatile boolean playing;

        Client(Socket s) { socket = s; }

        /** Slow viewer: throw away its backlog and restart at the next full picture, so delay never builds up. */
        void offer(Frame f) {
            boolean ask = false;
            synchronized (queue) {
                if (!playing) return;
                if (queue.size() >= MAX_QUEUE) {
                    queue.clear();
                    waitKey = true;
                    ask = !f.key;
                }
                if (waitKey && !f.key) f = null;
                if (f != null) {
                    waitKey = false;
                    queue.add(f);
                    queue.notifyAll();
                }
            }
            if (ask) listener.needKeyFrame();
        }

        void read() {
            try {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                while (!closed) {
                    int c = in.read();
                    if (c < 0) break;
                    if (c == '$') { // RTCP reports from the viewer: not needed
                        must(in);
                        int len = must(in) << 8 | must(in);
                        for (int i = 0; i < len; i++) must(in);
                    } else if (c != '\r' && c != '\n') {
                        if (!handle(readHead(in, c), in)) break;
                    }
                }
            } catch (IOException ignored) { /* viewer went away */
            } finally {
                close();
            }
        }

        boolean handle(String head, InputStream in) throws IOException {
            String[] lines = head.split("\r?\n");
            String[] req = lines[0].split(" ");
            Map<String, String> h = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int p = lines[i].indexOf(':');
                if (p > 0) h.put(lines[i].substring(0, p).trim().toLowerCase(Locale.ROOT), lines[i].substring(p + 1).trim());
            }
            String cseq = h.getOrDefault("cseq", "0");
            if (req.length < 3) return reply(400, "Bad Request", cseq, "", "") && false;
            int body;
            try { body = Integer.parseInt(h.getOrDefault("content-length", "0")); } catch (NumberFormatException e) { body = -1; }
            if (body < 0 || body > 8192) return reply(400, "Bad Request", cseq, "", "") && false;
            for (int i = 0; i < body; i++) must(in);

            if (req[0].equals("OPTIONS"))
                return reply(200, "OK", cseq, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n", "");
            if (!allowed(req[1])) {
                sleep(500);
                return reply(404, "Not Found", cseq, "", "") && false;
            }
            String ses = "Session: " + session + "\r\n";
            switch (req[0]) {
                case "DESCRIBE": {
                    listener.wanted();
                    String sdp = sdp(socket.getLocalAddress().getHostAddress());
                    if (sdp == null) return reply(503, "Camera Not Ready", cseq, "", "") && false;
                    String base = req[1].endsWith("/") ? req[1] : req[1] + "/";
                    return reply(200, "OK", cseq, "Content-Base: " + base + "\r\nContent-Type: application/sdp\r\n", sdp);
                }
                case "SETUP": {
                    String t = h.getOrDefault("transport", "");
                    if (!t.contains("RTP/AVP/TCP")) return reply(461, "Unsupported Transport", cseq, "", "");
                    int p = t.indexOf("interleaved=");
                    if (p >= 0) {
                        String n = t.substring(p + 12).split("[-;,]")[0].trim();
                        try { channel = Integer.parseInt(n) & 0xff; } catch (NumberFormatException e) { channel = 0; }
                    }
                    ready = true;
                    return reply(200, "OK", cseq, ses + "Transport: RTP/AVP/TCP;unicast;interleaved=" + channel + "-"
                            + (channel + 1) + "\r\n", "");
                }
                case "PLAY":
                    if (!ready) return reply(455, "Method Not Valid In This State", cseq, "", "");
                    socket.setSoTimeout(0);
                    reply(200, "OK", cseq, ses + "Range: npt=0.000-\r\n", "");
                    if (!playing) {
                        playing = true;
                        thread("rtsp-send", this::write);
                    }
                    listener.wanted();
                    listener.needKeyFrame();
                    return true;
                case "GET_PARAMETER":
                    return reply(200, "OK", cseq, ses, "");
                case "TEARDOWN":
                    return reply(200, "OK", cseq, ses, "") && false;
                default:
                    return reply(405, "Method Not Allowed", cseq, "", "");
            }
        }

        boolean allowed(String url) {
            String[] p = url.split("/"); // rtsp: "" host code [trackID=0]
            return p.length >= 4 && Net.same(p[3].split("\\?")[0], code);
        }

        boolean reply(int status, String text, String cseq, String headers, String body) throws IOException {
            byte[] b = body.getBytes("UTF-8");
            String s = "RTSP/1.0 " + status + " " + text + "\r\nCSeq: " + cseq + "\r\n" + headers
                    + (b.length > 0 ? "Content-Length: " + b.length + "\r\n" : "") + "\r\n";
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(s.getBytes("UTF-8"));
            o.write(b);
            send(o.toByteArray());
            return true;
        }

        void send(byte[] data) throws IOException {
            synchronized (socket) {
                OutputStream o = socket.getOutputStream();
                o.write(data);
                o.flush();
            }
        }

        void write() {
            try {
                while (playing && !closed) {
                    Frame f;
                    synchronized (queue) {
                        while (queue.isEmpty()) {
                            if (!playing) return;
                            queue.wait(1000);
                        }
                        f = queue.poll();
                    }
                    ByteArrayOutputStream o = new ByteArrayOutputStream(65536);
                    for (int i = 0; i < f.nals.size(); i++) packets(o, f.nals.get(i), f.rtpTime, i == f.nals.size() - 1);
                    send(o.toByteArray());
                }
            } catch (IOException | InterruptedException ignored) { /* viewer went away */
            } finally {
                close();
            }
        }

        void packets(ByteArrayOutputStream o, byte[] nal, long time, boolean last) {
            if (nal.length <= MTU) {
                header(o, nal.length, time, last);
                o.write(nal, 0, nal.length);
                return;
            }
            for (int p = 1; p < nal.length; ) { // FU-A pieces
                int n = Math.min(MTU - 2, nal.length - p);
                boolean end = p + n == nal.length;
                header(o, n + 2, time, last && end);
                o.write(nal[0] & 0xe0 | 28);
                o.write((p == 1 ? 0x80 : 0) | (end ? 0x40 : 0) | nal[0] & 0x1f);
                o.write(nal, p, n);
                p += n;
            }
        }

        void header(ByteArrayOutputStream o, int payload, long time, boolean marker) {
            int len = payload + 12;
            o.write('$');
            o.write(channel);
            o.write(len >> 8);
            o.write(len);
            o.write(0x80);
            o.write((marker ? 0x80 : 0) | 96);
            o.write(seq >> 8);
            o.write(seq);
            seq = seq + 1 & 0xffff;
            for (int s = 24; s >= 0; s -= 8) o.write((int) (time >> s));
            for (int s = 24; s >= 0; s -= 8) o.write(ssrc >> s);
        }

        void close() {
            clients.remove(this);
            synchronized (queue) {
                playing = false;
                queue.notifyAll();
            }
            quiet(socket);
        }
    }

    static String readHead(InputStream in, int first) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(first);
        int newlines = 0;
        while (newlines < 2) {
            int c = must(in);
            if (o.size() > 8192) throw new IOException("request too long");
            o.write(c);
            if (c == '\n') newlines++;
            else if (c != '\r') newlines = 0;
        }
        return o.toString("UTF-8");
    }

    static int must(InputStream in) throws IOException {
        int c = in.read();
        if (c < 0) throw new EOFException();
        return c;
    }

    static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    static void quiet(java.io.Closeable c) {
        try { if (c != null) c.close(); } catch (IOException ignored) { /* closing anyway */ }
    }
}
