package io.github.ucslabs.phonecam;

import java.security.SecureRandom;

/**
 * "Allow this computer?": a computer asks, the person taps, and only then the computer gets the code.
 * One question at a time. Both screens show the same number, so another device's question can't pass for yours.
 */
final class Pairing {
    static final class Request {
        final String token = Net.newCode() + Net.newCode(), name, address;
        final int number = 10 + new SecureRandom().nextInt(90);
        private final long end = System.nanoTime() + 60_000_000_000L;
        private Boolean allowed;

        private Request(String name, String address) {
            this.name = name;
            this.address = address;
        }
    }

    interface Listener { void asked(Request r); }

    private final String code;
    private final Listener listener;
    private Request now;
    private long quietUntil = System.nanoTime();

    Pairing(String code, Listener listener) {
        this.code = code;
        this.listener = listener;
    }

    /** The question on the screen now, or null. */
    synchronized Request waiting() {
        return now != null && now.allowed == null && now.end - System.nanoTime() > 0 ? now : null;
    }

    /** JSON for the computer, or null when it must try later. */
    String ask(String name, String address) {
        Request r;
        synchronized (this) {
            Request old = waiting();
            if (old != null && !old.address.equals(address)) return null; // the same computer may start over
            if (quietUntil - System.nanoTime() > 0) return null;
            String clean = name.replaceAll("[^\\p{L}\\p{N} ._-]", "").trim();
            if (clean.length() > 30) clean = clean.substring(0, 30);
            r = now = new Request(clean.isEmpty() ? "A computer" : clean, address);
        }
        listener.asked(r);
        return "{\"token\":\"" + r.token + "\",\"number\":" + r.number + "}";
    }

    synchronized void answer(Request r, boolean yes) {
        if (waiting() != r || r == null) return;
        r.allowed = yes;
        if (!yes) quietUntil = System.nanoTime() + 10_000_000_000L;
    }

    /** What became of a question. The code is handed out once, only to the address that asked. */
    synchronized String result(String token, String address) {
        if (now == null || !Net.same(now.token, token) || !now.address.equals(address)) return "{\"answer\":\"gone\"}";
        if (now.allowed == null) return now.end - System.nanoTime() > 0 ? "{\"answer\":\"wait\"}" : "{\"answer\":\"gone\"}";
        boolean yes = now.allowed;
        now = null;
        return yes ? "{\"answer\":\"yes\",\"code\":\"" + code + "\"}" : "{\"answer\":\"no\"}";
    }
}
