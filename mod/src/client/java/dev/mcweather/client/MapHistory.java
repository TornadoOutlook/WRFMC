package dev.mcweather.client;

import dev.mcweather.link.WeatherState;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The maps' past, for the time slider: the model's 2-D fields every two model minutes for two hours, the synoptic
 * charts each time they change for a day.
 */
final class MapHistory {
    private MapHistory() {}

    private static final int EVERY = 110, KEEP = 7200, KEEP_SYN = 86400;
    private static final long MAX = Math.min(128L << 20, Runtime.getRuntime().maxMemory() / 16), MAX_SYN = MAX / 3;
    private static final Set<String> LOCAL = Set.of("t2", "td2", "rh2", "wx", "wz", "gust", "rain", "snow", "cover", "elev", "tsk", "mslp", "cwx", "cwz", "w15",
            "dbz", "dbz1", "acc", "base", "top", "cape", "stp", "pw", "pblh", "hfx", "snowm");

    /**
     * snap for the local maps, syn / world for the synoptic ones (the other is null). t: seconds of the model's
     * calendar.
     */
    static final class Frame {
        final long t, bytes; final String iso; final WeatherState.Snapshot snap; final WeatherState.Grid syn, world;
        Frame(long t, String iso, WeatherState.Snapshot snap, WeatherState.Grid syn, WeatherState.Grid world) {
            this.t = t; this.iso = iso; this.snap = snap; this.syn = syn; this.world = world;
            bytes = snap != null ? size(snap.outer()) + size(snap.inner()) : size(syn) + size(world);
        }
        void drop() {
            for (WeatherState.Grid g : snap != null ? new WeatherState.Grid[]{snap.outer(), snap.inner()} : new WeatherState.Grid[]{syn, world})
                if (g != null && g.fields() instanceof Packed p) p.open.clear();
        }
        private static long size(WeatherState.Grid g) { return g != null && g.fields() instanceof Packed p ? p.bytes : 0; }
    }

    private static final Deque<Frame> LOC = new ArrayDeque<>(), SYN = new ArrayDeque<>(), OPEN = new ArrayDeque<>();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-map-history"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t;
    });
    private static WeatherState.Snapshot seen; private static long last = Long.MIN_VALUE, lastFrame = Long.MIN_VALUE;
    private static WeatherState.Grid synSeen, synKept, worldKept, oldWorld; private static int epoch, weatherNo;

    static synchronized List<Frame> frames(boolean synoptic) { return new ArrayList<>(synoptic ? SYN : LOC); }
    static synchronized long bytes() { long b = 0; for (Frame f : LOC) b += f.bytes; for (Frame f : SYN) b += f.bytes; return b; }
    static synchronized void clear() { epoch++; LOC.clear(); SYN.clear(); OPEN.clear(); last = lastFrame = Long.MIN_VALUE; synSeen = synKept = worldKept = null; }

    static synchronized void look(Frame f) {
        if (f == null) { for (Frame o : OPEN) o.drop(); OPEN.clear(); return; }
        if (OPEN.remove(f)) { OPEN.addLast(f); return; }
        OPEN.addLast(f);
        while (OPEN.size() > 4) OPEN.removeFirst().drop();
    }

    /** Client thread, every tick. */
    static void tick() {
        WeatherState.Snapshot s = WeatherState.latest;
        if (s == null) { if (seen != null) { seen = null; clear(); } return; }
        int no = WeatherState.weatherNo;
        if (no != weatherNo) {                                                          // another weather: its past starts here, the lightning's too
            weatherNo = no; clear(); StrikeLog.clear(); seen = s; oldWorld = WeatherState.world; return;
        }
        if (s == seen) return;
        String iso = WeatherState.modelTime; long t;
        try { t = LocalDateTime.parse(iso).toEpochSecond(ZoneOffset.UTC); } catch (RuntimeException e) { return; }
        seen = s;
        if (last != Long.MIN_VALUE && (t < last - 120 || t > last + 3600)) clear();
        last = t;
        WeatherState.Grid syn = WeatherState.synoptic, w0 = WeatherState.world, world = w0 == oldWorld ? null : w0;
        boolean newSyn = syn != null && syn != synSeen && !same(syn, synKept) || world != null && world != worldKept && syn != null;
        synSeen = syn;
        WeatherState.Grid g = s.outer() != null ? s.outer() : s.inner(); float[] t2 = g == null ? null : g.fields().get("t2");
        boolean loc = t2 != null && !Float.isNaN(t2[t2.length / 2 + g.n() / 2]) && (lastFrame == Long.MIN_VALUE || t - lastFrame >= EVERY);
        if (loc) lastFrame = t;
        if (newSyn) { synKept = syn; worldKept = world; }
        if (!loc && !newSyn) return;
        int ep = epoch;
        EXEC.execute(() -> {
            try {
                Frame a = loc ? new Frame(t, iso, new WeatherState.Snapshot(s.modelSeconds(), s.seaY(), s.k(), pack(s.outer(), LOCAL), pack(s.inner(), LOCAL), s.receivedNanos()), null, null) : null;
                Frame b = newSyn ? new Frame(t, iso, null, pack(syn, null), pack(world, null)) : null;
                synchronized (MapHistory.class) {
                    if (ep != epoch) return;
                    if (a != null) { LOC.addLast(a); trim(LOC, t - KEEP, MAX); }
                    if (b != null) { SYN.addLast(b); trim(SYN, t - KEEP_SYN, MAX_SYN); }
                }
            } catch (Throwable e) { dev.mcweather.ArwenWeather.LOG.warn("map history", e); }
        });
    }

    private static void trim(Deque<Frame> q, long from, long max) {
        long b = 0; for (Frame f : q) b += f.bytes;
        while (q.size() > 1 && (q.peekFirst().t < from || b > max)) b -= q.removeFirst().bytes;
    }

    /** The sidecar sends the chart with every frame, new or not. */
    static boolean same(WeatherState.Grid a, WeatherState.Grid b) {
        return a == b || a != null && b != null && a.n() == b.n() && a.x0() == b.x0() && a.z0() == b.z0() && java.util.Arrays.equals(a.fields().get("mslp"), b.fields().get("mslp"));
    }

    static WeatherState.Grid pack(WeatherState.Grid g, Set<String> only) {
        if (g == null) return null;
        Map<String, Q> m = new HashMap<>();
        g.fields().forEach((k, v) -> { if ((only == null || only.contains(k)) && v.length == g.n() * g.n()) m.put(k, new Q(v, g.n())); });
        return new WeatherState.Grid(g.id(), g.n(), g.dx(), g.x0(), g.z0(), new Packed(m), null);
    }

    /** One field: 0 = nan, 1..4095 from lo to hi, as differences along the row, low bytes first, deflated. */
    static final class Q {
        final byte[] z; final float lo, step; final int len, n;
        Q(float[] v, int n) {
            float a = Float.MAX_VALUE, b = -Float.MAX_VALUE;
            for (float x : v) if (Float.isFinite(x)) { if (x < a) a = x; if (x > b) b = x; }
            if (a > b) a = b = 0;
            lo = a; step = b > a ? (b - a) / 4094f : 1f; len = v.length; this.n = n;
            byte[] r = new byte[2 * len]; int p = 0;
            for (int i = 0; i < len; i++) {
                int q = Float.isFinite(v[i]) ? 1 + Math.round((v[i] - lo) / step) : 0, d = i % n == 0 ? q : q - p;
                p = q; d = d << 1 ^ d >> 31; r[i] = (byte) d; r[len + i] = (byte) (d >> 8);
            }
            Deflater f = new Deflater(2); f.setInput(r); f.finish();
            ByteArrayOutputStream o = new ByteArrayOutputStream(len); byte[] buf = new byte[16384];
            while (!f.finished()) o.write(buf, 0, f.deflate(buf));
            f.end(); z = o.toByteArray();
        }
        float[] open() {
            byte[] r = new byte[2 * len]; Inflater f = new Inflater(); f.setInput(z);
            try { int at = 0; while (at < r.length && !f.finished()) { int k = f.inflate(r, at, r.length - at); if (k == 0) break; at += k; } }
            catch (DataFormatException e) { throw new IllegalStateException(e); } finally { f.end(); }
            float[] v = new float[len]; int p = 0;
            for (int i = 0; i < len; i++) {
                int d = r[i] & 255 | (r[len + i] & 255) << 8; d = d >>> 1 ^ -(d & 1);
                p = i % n == 0 ? d : p + d; v[i] = p == 0 ? Float.NaN : lo + (p - 1) * step;
            }
            return v;
        }
    }

    /** Fields of a past grid, unpacked when first read. Any thread. */
    static final class Packed extends AbstractMap<String, float[]> {
        private final Map<String, Q> q; final ConcurrentHashMap<String, float[]> open = new ConcurrentHashMap<>(); final long bytes;
        Packed(Map<String, Q> q) { this.q = q; long b = 0; for (Q x : q.values()) b += x.z.length; bytes = b; }
        @Override public float[] get(Object k) {
            float[] v = open.get(k); if (v != null) return v;
            Q x = q.get(k); return x == null ? null : open.computeIfAbsent((String) k, s -> x.open());
        }
        @Override public boolean containsKey(Object k) { return q.containsKey(k); }
        @Override public Set<String> keySet() { return q.keySet(); }
        @Override public Set<Entry<String, float[]>> entrySet() {
            Map<String, float[]> m = new HashMap<>(); for (String k : q.keySet()) m.put(k, get(k)); return m.entrySet();
        }
    }
}
