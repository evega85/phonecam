package io.github.ucslabs.phonecam;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;

/** Answers a computer that asks the network "is there a PhoneCam here?" with this phone's name. Never with the code. */
final class Finder {
    static final String QUESTION = "PHONECAM? 1";

    private final byte[] answer;
    private DatagramSocket socket;
    private volatile boolean closed;

    Finder(byte[] answer) { this.answer = answer; }

    void start(int port) throws IOException {
        socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
        RtspServer.thread("finder", this::run);
    }

    private void run() {
        byte[] b = new byte[64];
        while (!closed) {
            try {
                DatagramPacket p = new DatagramPacket(b, b.length);
                socket.receive(p);
                if (!Net.isLocal(p.getAddress()) || !new String(b, 0, p.getLength(), "UTF-8").trim().equals(QUESTION)) continue;
                socket.send(new DatagramPacket(answer, answer.length, p.getSocketAddress()));
                RtspServer.sleep(20); // at most 50 answers a second
            } catch (IOException e) {
                if (!closed) RtspServer.sleep(200);
            }
        }
    }

    void stop() {
        closed = true;
        if (socket != null) socket.close();
    }
}
