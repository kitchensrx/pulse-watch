package app.pulsewatch;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Background twin of the web app's alert logic: rapid rise/drop, sustained high/low,
 * and the learned early-warning pattern (model is trained in the web screens and handed over).
 */
public final class Detector {
    public interface Sink { void alert(String kind, String text); }

    int rise = 25, win = 30, drop = 20, high = 120, low = 45;
    boolean ewOn = true;
    volatile boolean paused = false;
    private JSONObject model;

    private final List<Sample> buf = new ArrayList<>();
    private final Map<String, Long> last = new HashMap<>();
    private long highSince, lowSince, lastEwCheck, lastEwAlert;
    private int ewHits;

    public synchronized void setSettings(JSONObject j) {
        if (j == null) return;
        rise = j.optInt("rise", rise); win = j.optInt("win", win); drop = j.optInt("drop", drop);
        high = j.optInt("high", high); low = j.optInt("low", low); ewOn = j.optBoolean("ew", ewOn);
    }

    public synchronized void setModel(JSONObject j) { model = j; }

    public synchronized void add(Sample s, Sink sink) {
        if (s.hr < 25 || s.hr > 250) return;
        buf.add(s);
        int cut = 0;
        while (cut < buf.size() && buf.get(cut).t < s.t - 45 * 60_000L) cut++;
        if (cut > 0) buf.subList(0, cut).clear();
        if (paused) return;
        check(s.t, sink);
        if (ewOn && model != null && model.optBoolean("ready") && s.t - lastEwCheck >= 30_000) {
            lastEwCheck = s.t;
            earlyWarning(s.t, sink);
        }
    }

    private double smooth(int i) {
        int a = Math.max(0, i - 2);
        double[] v = new double[i - a + 1];
        for (int k = a; k <= i; k++) v[k - a] = buf.get(k).hr;
        Arrays.sort(v);
        int m = v.length / 2;
        return v.length % 2 == 1 ? v[m] : (v[m - 1] + v[m]) / 2;
    }

    private void check(long t, Sink sink) {
        int n = buf.size();
        if (n < 5) return;
        double cur = smooth(n - 1);
        long winStart = t - win * 1000L;
        double minV = Double.MAX_VALUE, maxV = -Double.MAX_VALUE;
        long minT = 0, maxT = 0;
        for (int i = n - 2; i >= 0 && buf.get(i).t >= winStart; i--) {
            double v = smooth(i);
            if (v < minV) { minV = v; minT = buf.get(i).t; }
            if (v > maxV) { maxV = v; maxT = buf.get(i).t; }
        }
        if (minV == Double.MAX_VALUE) return;
        if (cur - minV >= rise) fire("rise", String.format("Rapid rise: +%d bpm in %d s (%d → %d)",
                Math.round(cur - minV), (t - minT) / 1000, Math.round(minV), Math.round(cur)), t, 90_000, sink);
        if (maxV - cur >= drop) fire("drop", String.format("Rapid drop: −%d bpm in %d s (%d → %d)",
                Math.round(maxV - cur), (t - maxT) / 1000, Math.round(maxV), Math.round(cur)), t, 90_000, sink);
        if (cur >= high) {
            if (highSince == 0) highSince = t;
            if (t - highSince >= 20_000) fire("high", String.format("Heart rate has stayed above %d bpm for %d s (now %d)",
                    high, (t - highSince) / 1000, Math.round(cur)), t, 300_000, sink);
        } else highSince = 0;
        if (cur <= low) {
            if (lowSince == 0) lowSince = t;
            if (t - lowSince >= 20_000) fire("low", String.format("Heart rate has stayed below %d bpm for %d s (now %d)",
                    low, (t - lowSince) / 1000, Math.round(cur)), t, 300_000, sink);
        } else lowSince = 0;
    }

    private void fire(String kind, String text, long t, long cooldown, Sink sink) {
        Long l = last.get(kind);
        if (l != null && t - l < cooldown) return;
        last.put(kind, t);
        sink.alert(kind, text);
    }

    // ---------- early warning (mirrors ewFeatures/ewScore in index.html) ----------
    private static double mean(List<Double> a) { if (a.isEmpty()) return Double.NaN; double s = 0; for (double x : a) s += x; return s / a.size(); }
    private static double sd(List<Double> a) {
        if (a.size() < 2) return Double.NaN; double m = mean(a), s = 0;
        for (double x : a) s += (x - m) * (x - m); return Math.sqrt(s / a.size());
    }
    private static double rmssd(List<Sample> ss) {
        List<Integer> out = new ArrayList<>();
        for (Sample s : ss) for (int x : s.rr) {
            if (x < 300 || x > 2000) continue;
            if (!out.isEmpty()) { int p = out.get(out.size() - 1); if (Math.abs(x - p) / (double) p > 0.25) continue; }
            out.add(x);
        }
        if (out.size() < 10) return Double.NaN;
        double s = 0;
        for (int i = 1; i < out.size(); i++) { double d = out.get(i) - out.get(i - 1); s += d * d; }
        return Math.sqrt(s / (out.size() - 1));
    }
    private List<Sample> range(long from, long to) {
        List<Sample> r = new ArrayList<>();
        for (Sample s : buf) if (s.t >= from && s.t < to) r.add(s);
        return r;
    }
    private static List<Double> hrs(List<Sample> ss) { List<Double> r = new ArrayList<>(); for (Sample s : ss) r.add((double) s.hr); return r; }

    private Map<String, Double> features(long t) {
        List<Sample> base = range(t - 40 * 60_000L, t - 10 * 60_000L), rec = range(t - 10 * 60_000L, t + 1);
        if (base.size() < 300 || rec.size() < 300) return null;
        double bh = mean(hrs(base));
        List<Sample> last2 = range(t - 120_000L, t + 1);
        if (last2.size() < 40) return null;
        List<Sample> l5 = range(t - 300_000L, t + 1);
        double sx = 0, sy = 0, sxx = 0, sxy = 0; int n = l5.size();
        for (Sample s : l5) { double x = (s.t - t) / 60_000.0; sx += x; sy += s.hr; sxx += x * x; sxy += x * s.hr; }
        double den = n * sxx - sx * sx;
        double slope = (n * sxy - sx * sy) / (den == 0 ? 1 : den);
        double hb = rmssd(base), hr5 = rmssd(l5);
        Map<String, Double> f = new HashMap<>();
        f.put("rise", mean(hrs(last2)) - bh);
        f.put("slope", slope);
        f.put("wobble", sd(hrs(l5)));
        f.put("hrv", (!Double.isNaN(hb) && !Double.isNaN(hr5) && hb > 0) ? (hr5 / hb - 1) * 100 : Double.NaN);
        return f;
    }

    private void earlyWarning(long t, Sink sink) {
        Map<String, Double> f = features(t);
        if (f == null) return;
        JSONObject feats = model.optJSONObject("feats");
        if (feats == null) return;
        double s = 0, w = 0;
        for (Iterator<String> it = feats.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject m = feats.optJSONObject(k);
            Double v = f.get(k);
            if (m == null || v == null || Double.isNaN(v)) continue;
            double d = m.optDouble("d", 0), mq = m.optDouble("mq", 0), sq = m.optDouble("sq", 1);
            if (Math.abs(d) < 0.3 || sq == 0) continue;
            s += Math.signum(d) * (v - mq) / sq * Math.abs(d);
            w += Math.abs(d);
        }
        if (w == 0) return;
        double score = s / w;
        ewHits = score >= model.optDouble("threshold", 99) ? ewHits + 1 : 0;
        if (ewHits >= 2 && t - lastEwAlert > 20 * 60_000L) {
            lastEwAlert = t;
            sink.alert("ew", "Heads-up: your heart rate over the last 10 minutes looks like it did before past symptoms. A good moment to sit or lie down and take your usual measures.");
        }
    }
}
