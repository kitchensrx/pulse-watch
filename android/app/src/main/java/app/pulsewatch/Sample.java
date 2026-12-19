package app.pulsewatch;

/** One heart-rate notification from the strap: time, bpm and any beat-to-beat (R-R) intervals in ms. */
public final class Sample {
    public final long t;
    public final int hr;
    public final int[] rr;

    public Sample(long t, int hr, int[] rr) { this.t = t; this.hr = hr; this.rr = rr; }

    public String rrString() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rr.length; i++) { if (i > 0) sb.append(' '); sb.append(rr[i]); }
        return sb.toString();
    }

    /** Parses the standard Bluetooth Heart Rate Measurement characteristic (0x2A37). */
    public static Sample parse(byte[] v, long t) {
        if (v == null || v.length < 2) return null;
        int flags = v[0] & 0xff, i = 1, hr;
        if ((flags & 1) != 0) { if (v.length < 3) return null; hr = (v[1] & 0xff) | ((v[2] & 0xff) << 8); i = 3; }
        else { hr = v[1] & 0xff; i = 2; }
        if ((flags & 8) != 0) i += 2; // energy expended
        int[] rr = new int[0];
        if ((flags & 16) != 0 && i + 1 < v.length) {
            int n = (v.length - i) / 2;
            rr = new int[n];
            for (int k = 0; k < n; k++, i += 2) {
                int raw = (v[i] & 0xff) | ((v[i + 1] & 0xff) << 8);
                rr[k] = Math.round(raw * 1000f / 1024f);
            }
        }
        return new Sample(t, hr, rr);
    }
}
