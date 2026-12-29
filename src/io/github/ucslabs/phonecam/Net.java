package io.github.ucslabs.phonecam;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Who may connect, and the addresses to show. */
final class Net {
    private Net() {}

    /** Only this phone (USB forwarding) and private networks: never the mobile network or the internet. */
    static boolean isLocal(InetAddress a) {
        return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress();
    }

    /**
     * The nearest quarter turn for a tilt of 0..359 degrees. Keeps the old one while the phone lies flat (-1) or is
     * held near a corner, so it does not flicker between two.
     */
    static int quarter(int degrees, int old) {
        if (degrees < 0) return old;
        int away = Math.abs(degrees - old);
        if (Math.min(away, 360 - away) < 60) return old;
        return (degrees + 45) / 90 % 4 * 90;
    }

    /** How far the picture must turn clockwise to be upright, for a phone turned clockwise by "held". */
    static int upright(int sensor, boolean front, int held) {
        return (front ? sensor - held + 360 : sensor + held) % 360;
    }

    static List<String> addresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName();
                if (!n.isUp() || n.isLoopback() || name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("tun")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
            }
        } catch (Exception ignored) { /* no network: the caller shows "no Wi-Fi" for an empty list */ }
        return out;
    }

    /** 8 characters without look-alikes (40 bits): easy to type, not guessable over a network. */
    static String newCode() {
        String abc = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 8; i++) b.append(abc.charAt(r.nextInt(abc.length())));
        return b.toString();
    }

    static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(), b.getBytes());
    }
}
