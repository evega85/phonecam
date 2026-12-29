package io.github.ucslabs.phonecam;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Splits encoder output (Annex B, start codes) into NAL units. */
final class H264 {
    static final int IDR = 5, SPS = 7, PPS = 8, AUD = 9;

    private H264() {}

    static int type(byte[] nal) { return nal[0] & 0x1f; }

    static List<byte[]> split(byte[] d) {
        List<byte[]> out = new ArrayList<>();
        int start = -1, i = 0;
        while (i + 2 < d.length) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                if (start >= 0) add(out, d, start, i);
                start = i + 3;
                i += 3;
            } else i++;
        }
        if (start >= 0) add(out, d, start, d.length);
        return out;
    }

    private static void add(List<byte[]> out, byte[] d, int from, int to) {
        while (to > from && d[to - 1] == 0) to--; // trailing zeros belong to the next start code
        if (to > from) out.add(Arrays.copyOfRange(d, from, to));
    }
}
