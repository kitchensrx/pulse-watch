package app.pulsewatch;

import java.util.UUID;
import java.util.zip.CRC32;

/**
 * WHOOP 5.0 / MG private channel ("fd4b" service, format-1 frames).
 * Layouts follow the public NOOP protocol reference for firmware 50.42.x; unknown fields stay raw.
 */
public final class Whoop5 {
    public static final UUID SVC = UUID.fromString("fd4b0001-cce1-4033-93ce-002d5875f58a");
    public static final UUID CMD = UUID.fromString("fd4b0002-cce1-4033-93ce-002d5875f58a");
    public static final UUID[] NOTIFY = {
            UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a"),
            UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a"),
            UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a"),
            UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a")};

    public static final int T_CMD = 35, T_RESP = 36, T_LIVE_HR = 40, T_LIVE_RAW = 43, T_HIST = 47, T_EVENT = 48, T_META = 49;
    public static final int C_HIST_SEND = 22, C_HIST_RESULT = 23, C_RANGE = 34, C_HELLO = 145;
    public static final int META_START = 1, META_END = 2, META_COMPLETE = 3;

    // ---------- checksums ----------
    static int crc16(byte[] b, int off, int len) {
        int crc = 0xFFFF;
        for (int i = off; i < off + len; i++) {
            crc ^= b[i] & 0xff;
            for (int k = 0; k < 8; k++) crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
        }
        return crc & 0xFFFF;
    }

    static long crc32(byte[] b, int off, int len) { CRC32 c = new CRC32(); c.update(b, off, len); return c.getValue(); }

    static int u8(byte[] b, int o) { return b[o] & 0xff; }
    static int u16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    static int i16(byte[] b, int o) { return (short) u16(b, o); }
    static long u32(byte[] b, int o) { return (u16(b, o) | ((long) u16(b, o + 2) << 16)) & 0xFFFFFFFFL; }
    static float f32(byte[] b, int o) { return Float.intBitsToFloat((int) u32(b, o)); }

    /** Builds a format-1 command frame: header, CRC16, [35, seq, cmd, params…] padded to 4, CRC32. */
    public static byte[] command(int seq, int cmd, byte[] params) {
        int bodyLen = 3 + params.length, padded = (bodyLen + 3) / 4 * 4;
        byte[] f = new byte[8 + padded + 4];
        int declared = padded + 4;
        f[0] = (byte) 0xAA; f[1] = 1; f[2] = (byte) declared; f[3] = (byte) (declared >> 8); f[4] = 0; f[5] = 1;
        int h = crc16(f, 0, 6); f[6] = (byte) h; f[7] = (byte) (h >> 8);
        f[8] = (byte) T_CMD; f[9] = (byte) seq; f[10] = (byte) cmd;
        System.arraycopy(params, 0, f, 11, params.length);
        long c = crc32(f, 8, padded);
        for (int i = 0; i < 4; i++) f[8 + padded + i] = (byte) (c >> (8 * i));
        return f;
    }

    /** Reassembles frames that span several notifications; drops bytes until a valid frame lines up. */
    public static final class Reassembler {
        private byte[] buf = new byte[4096];
        private int n = 0;

        public interface Sink { void frame(byte[] f); }

        public void add(byte[] data, Sink sink) {
            if (data == null) return;
            if (n + data.length > buf.length) {
                if (n + data.length > 64 * 1024) n = 0; // runaway garbage: start over
                byte[] nb = new byte[Math.max(buf.length * 2, n + data.length)];
                System.arraycopy(buf, 0, nb, 0, n); buf = nb;
            }
            System.arraycopy(data, 0, buf, n, data.length); n += data.length;
            while (true) {
                int s = 0;
                while (s < n && (buf[s] & 0xff) != 0xAA) s++;
                if (s > 0) { System.arraycopy(buf, s, buf, 0, n - s); n -= s; }
                if (n < 8) return;
                if (buf[1] != 1 || crc16(buf, 0, 6) != u16(buf, 6)) { drop(1); continue; }
                int total = u16(buf, 2) + 8;
                if (total < 16 || total > 8192) { drop(1); continue; }
                if (n < total) return;
                if (crc32(buf, 8, total - 12) != u32(buf, total - 4)) { drop(1); continue; }
                byte[] f = new byte[total];
                System.arraycopy(buf, 0, f, 0, total);
                drop(total);
                sink.frame(f);
            }
        }

        private void drop(int k) { System.arraycopy(buf, k, buf, 0, n - k); n -= k; }
        public void reset() { n = 0; }
    }

    /** R18 biometric summary record (history packet 47, layout 18, 124 bytes). */
    public static final class Bio {
        public long t; public int hr; public int[] rr; public float dyn = Float.NaN, gx = Float.NaN, gy = Float.NaN, gz = Float.NaN;
        public int steps, activity, state, b82, quality; public float skin = Float.NaN;
    }

    public static Bio parseR18(byte[] f) {
        if (f.length < 124 || u8(f, 8) != T_HIST || u8(f, 9) != 18) return null;
        Bio b = new Bio();
        b.t = u32(f, 15) * 1000L;
        if (b.t < 1_600_000_000_000L || b.t > System.currentTimeMillis() + 86_400_000L) return null;
        b.hr = u8(f, 22);
        int cnt = Math.min(u8(f, 23), 4), k = 0;
        int[] rr = new int[cnt];
        for (int i = 0; i < cnt; i++) { int ticks = u16(f, 24 + 2 * i); if (ticks > 0) rr[k++] = (int) ((ticks * 1000L + 512) / 1024); }
        b.rr = java.util.Arrays.copyOf(rr, k);
        b.quality = u8(f, 36);
        float dyn = f32(f, 41); if (Float.isFinite(dyn) && dyn >= 0 && dyn <= 8) b.dyn = dyn;
        float gx = f32(f, 45), gy = f32(f, 49), gz = f32(f, 53);
        if (Float.isFinite(gx) && Float.isFinite(gy) && Float.isFinite(gz) && Math.abs(gx) < 4 && Math.abs(gy) < 4 && Math.abs(gz) < 4) { b.gx = gx; b.gy = gy; b.gz = gz; }
        b.steps = u16(f, 57);
        int act = u8(f, 63); b.activity = act <= 2 ? act : -1;
        int skin = u16(f, 73); if (skin >= 500 && skin <= 4500) b.skin = skin / 100f;
        b.state = (u8(f, 81) >> 4) & 3;
        b.b82 = u8(f, 82);
        return b;
    }

    /** HISTORY_END acknowledgement token: 8 bytes at frame 21..28 (echoed back verbatim after saving the chunk). */
    public static byte[] endToken(byte[] f) {
        if (f.length < 29) return null;
        byte[] t = new byte[8];
        System.arraycopy(f, 21, t, 0, 8);
        return t;
    }

    public static String hex(byte[] v) {
        StringBuilder sb = new StringBuilder();
        for (byte x : v) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
