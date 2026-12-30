package io.github.ucslabs.phonecam;

import java.net.InetAddress;
import java.nio.file.*;
import java.util.*;

/** Runs the real servers on a computer, fed with a prepared video. Args: file.h264 seconds */
public class ServerTest {
    static volatile int keyRequests;
    static volatile String lastSet = "";

    public static void main(String[] a) throws Exception {
        for (String ok : new String[]{"127.0.0.1", "192.168.1.5", "10.0.0.2", "172.16.4.4", "::1", "fe80::1"})
            check(Net.isLocal(InetAddress.getByName(ok)), ok + " allowed");
        for (String no : new String[]{"8.8.8.8", "100.70.1.1", "2607:f8b0::1", "172.32.0.1"})
            check(!Net.isLocal(InetAddress.getByName(no)), no + " refused");
        check(Net.quarter(-1, 90) == 90 && Net.quarter(50, 0) == 0 && Net.quarter(75, 0) == 90 && Net.quarter(330, 0) == 0
                && Net.quarter(280, 0) == 270 && Net.quarter(350, 270) == 0 && Net.quarter(180, 0) == 180, "tilt to quarter turn");
        check(Net.upright(90, false, 0) == 90 && Net.upright(90, false, 270) == 0 && Net.upright(90, false, 90) == 180
                && Net.upright(270, true, 0) == 270 && Net.upright(270, true, 270) == 0 && Net.upright(270, true, 90) == 180, "upright turn");
        check(Net.newCode().matches("[a-z2-9]{8}"), "code format");

        List<byte[]> frames = new ArrayList<>();
        java.io.ByteArrayOutputStream cur = new java.io.ByteArrayOutputStream();
        byte[] sps = null, pps = null;
        for (byte[] n : H264.split(Files.readAllBytes(Paths.get(a[0])))) {
            int t = H264.type(n);
            if (t == H264.AUD && cur.size() > 0) { frames.add(cur.toByteArray()); cur.reset(); }
            if (t == H264.SPS) sps = n;
            if (t == H264.PPS) pps = n;
            if (t == H264.SPS || t == H264.PPS) continue; // like Android: sent apart from the pictures
            cur.write(new byte[]{0, 0, 0, 1});
            cur.write(n);
        }
        frames.add(cur.toByteArray());
        RtspServer r = new RtspServer("testcode", () -> keyRequests++);
        r.start(18554);
        // the person at the pretend phone: allows "good", refuses "bad", ignores the rest
        Pairing[] pairing = new Pairing[1];
        pairing[0] = new Pairing("testcode", q -> RtspServer.thread("person", () -> {
            System.out.println("ASKED " + q.name + " " + q.number);
            RtspServer.sleep(800);
            if (q.name.startsWith("good") || q.name.startsWith("bad")) pairing[0].answer(q, q.name.startsWith("good"));
        }));
        ControlServer c = new ControlServer("testcode", new ControlServer.Handler() {
            public byte[] page() { return "<p>page".getBytes(); }
            public String state() {
                return "{\"id\":\"testphon\",\"name\":\"Test phone\",\"viewers\":" + r.viewers() + ",\"battery\":80,\"temperature\":31.5,"
                        + "\"cameras\":[{\"id\":\"0\",\"name\":\"Back\"},{\"id\":\"1\",\"name\":\"Front\"}],\"heights\":[720,1080],\"rates\":[30],"
                        + "\"camera\":\"0\",\"height\":1080,\"fps\":30,\"mbps\":12,\"turn\":0,\"turnSetting\":-1,\"mirror\":false,\"tall\":false,"
                        + "\"zoom\":1,\"zoomMin\":0.5,\"zoomMax\":8,\"ev\":0,\"evMin\":-24,\"evMax\":24,\"aeLock\":false,\"awbLock\":false,"
                        + "\"afLock\":false,\"torch\":false,\"hasTorch\":true,\"hasFocus\":true,\"measuredFps\":30,\"error\":null}";
            }
            public String set(String k, String v) {
                lastSet = k + "=" + v;
                System.out.println("SET " + lastSet);
                return k.equals("x") ? "unknown" : null;
            }
        }, pairing[0]);
        c.start(18555);
        Finder f = new Finder("{\"phonecam\":1,\"id\":\"testphon\",\"name\":\"Test phone\",\"video\":18554,\"control\":18555}".getBytes());
        f.start(18556);
        System.out.println("READY frames=" + frames.size());
        RtspServer.sleep(700); // a viewer that connects before the camera is up must wait, not fail
        r.setParameterSets(sps, pps);
        long t0 = System.nanoTime(), end = t0 + Long.parseLong(a[1]) * 1000000000L;
        for (int i = 0; System.nanoTime() < end; i++) {
            byte[] pic = frames.get(i % frames.size());
            boolean key = false;
            for (byte[] n : H264.split(pic)) key |= H264.type(n) == H264.IDR;
            r.push(pic, i * 1000000L / 30, key);
            long wait = t0 + (i + 1) * 1000000000L / 30 - System.nanoTime();
            if (wait > 0) Thread.sleep(wait / 1000000, (int) (wait % 1000000));
        }
        System.out.println("END viewers=" + r.viewers() + " keyRequests=" + keyRequests + " lastSet=" + lastSet);
        r.stop();
        c.stop();
        f.stop();
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) System.exit(1);
    }
}
