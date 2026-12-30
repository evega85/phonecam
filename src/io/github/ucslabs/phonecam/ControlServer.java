package io.github.ucslabs.phonecam;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.concurrent.Semaphore;

/** The control page for the laptop's browser: /CODE/ (page), /CODE/state (JSON), POST /CODE/set?key=..&value=..
 * Without the code only: POST /pair?name=.. (asks the person) and GET /pair/TOKEN (the answer). */
final class ControlServer {
    interface Handler {
        byte[] page();
        String state();
        /** Returns null when done, or the reason it was refused. */
        String set(String key, String value);
    }

    private final String code;
    private final Handler handler;
    private final Pairing pairing;
    private final Semaphore slots = new Semaphore(16);
    private ServerSocket server;
    private volatile boolean closed;

    ControlServer(String code, Handler handler, Pairing pairing) {
        this.pairing = pairing;
        this.code = code;
        this.handler = handler;
    }

    void start(int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        RtspServer.thread("control-accept", this::accept);
    }

    void stop() {
        closed = true;
        RtspServer.quiet(server);
    }

    private void accept() {
        while (!closed) {
            try {
                Socket s = server.accept();
                if (!Net.isLocal(s.getInetAddress()) || !slots.tryAcquire()) {
                    s.close();
                    continue;
                }
                RtspServer.thread("control", () -> {
                    try {
                        s.setSoTimeout(5000);
                        serve(s);
                    } catch (IOException ignored) { /* browser went away */
                    } finally {
                        RtspServer.quiet(s);
                        slots.release();
                    }
                });
            } catch (IOException e) {
                if (!closed) RtspServer.sleep(200);
            }
        }
    }

    private void serve(Socket s) throws IOException {
        InputStream in = new BufferedInputStream(s.getInputStream());
        String[] head = RtspServer.readHead(in, RtspServer.must(in)).split("\r?\n");
        String[] req = head[0].split(" ");
        if (req.length < 3) { reply(s, 400, "text/plain", "bad request".getBytes()); return; }
        String[] url = req[1].split("\\?", 2);
        String[] p = url[0].split("/", -1);
        if (p.length > 1 && p[1].equals("pair")) {
            pair(s, head, req[0], p, url.length > 1 ? url[1] : "");
            return;
        }
        if (p.length < 2 || !Net.same(p[1], code)) {
            RtspServer.sleep(500);
            reply(s, 404, "text/plain", "Not found. Use the full address shown on the phone.".getBytes());
            return;
        }
        String what = p.length > 2 ? p[2] : "";
        if (req[0].equals("GET") && what.isEmpty()) reply(s, 200, "text/html; charset=utf-8", handler.page());
        else if (req[0].equals("GET") && what.equals("state")) reply(s, 200, "application/json", handler.state().getBytes("UTF-8"));
        else if (req[0].equals("POST") && what.equals("set")) {
            String key = "", value = "";
            if (url.length > 1) {
                key = query(url[1], "key");
                value = query(url[1], "value");
            }
            String bad = handler.set(key, value);
            reply(s, bad == null ? 200 : 400, "text/plain", (bad == null ? "ok" : bad).getBytes("UTF-8"));
        } else reply(s, 404, "text/plain", "not found".getBytes());
    }

    private void pair(Socket s, String[] head, String method, String[] p, String query) throws IOException {
        // a web page that points its own name at this phone must not get an answer: only plain addresses are served
        boolean plain = false, page = false;
        for (String h : head) {
            String l = h.toLowerCase(java.util.Locale.ROOT);
            if (l.startsWith("host:")) plain = l.substring(5).trim().matches("[0-9.]+(:[0-9]+)?");
            if (l.startsWith("origin:")) page = true;
        }
        String from = s.getInetAddress().getHostAddress(), out;
        if (!plain || page) reply(s, 403, "text/plain", "not from a web page".getBytes());
        else if (method.equals("POST") && p.length == 2) {
            out = pairing.ask(query(query, "name"), from);
            if (out == null) reply(s, 429, "text/plain", "try again in a moment".getBytes());
            else reply(s, 200, "application/json", out.getBytes("UTF-8"));
        } else if (method.equals("GET") && p.length == 3)
            reply(s, 200, "application/json", pairing.result(p[2], from).getBytes("UTF-8"));
        else reply(s, 404, "text/plain", "not found".getBytes());
    }

    private static String query(String q, String key) throws IOException {
        for (String kv : q.split("&")) {
            String[] e = kv.split("=", 2);
            if (e.length < 2 || !e[0].equals(key)) continue;
            try { return URLDecoder.decode(e[1], "UTF-8"); } catch (IllegalArgumentException x) { return ""; }
        }
        return "";
    }

    private static void reply(Socket s, int status, String type, byte[] body) throws IOException {
        OutputStream o = s.getOutputStream();
        o.write(("HTTP/1.1 " + status + (status == 200 ? " OK" : " Error") + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + body.length + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer"
                + "\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        o.write(body);
        o.flush();
    }
}
