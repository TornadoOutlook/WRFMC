package dev.mcweather.wind;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Chunks loaded later get their damage from it. Server thread only. */
public final class WindHistory {
    private WindHistory() {}

    static final float MIN = 14f;
    private static final double SPINUP = 900, RIM = 8;                  // model s; grid cells along the domain edge

    /** Per direction sector (8, by where the wind blew towards): peak m/s and the exact angle of that peak. */
    private static final class Cell {
        final float[] peak = new float[S], ang = new float[S];
        float max() { float m = 0; for (float v : peak) m = Math.max(m, v); return m; }
    }
    static final int S = 8;

    private static final Map<Long, Cell> CELLS = new HashMap<>();
    private static int size = 32, saveTick;
    private static boolean dirty;
    private static WeatherState.Snapshot seen;
    private static final Field[] PREV = new Field[2];

    private record Field(double x0, double z0, int n, double dx, double t, float[] e) {
        /** Bilinear at world (x, z); NaN outside. */
        float at(double x, double z) {
            double fx = (x - x0) / dx - 0.5, fz = (z - z0) / dx - 0.5;
            int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
            if (c < 0 || r < 0 || c + 1 >= n || r + 1 >= n) return Float.NaN;
            float a = (float) (fx - c), b = (float) (fz - r);
            int i = r * n + c;
            return (1 - b) * ((1 - a) * e[i] + a * e[i + 1]) + b * ((1 - a) * e[i + n] + a * e[i + n + 1]);
        }
    }

    private static long key(int cx, int cz) { return dev.mcweather.Keys.mix(((long) cx << 32) ^ (cz & 0xffffffffL)); }

    static int sector(double u, double w) {
        return Math.floorMod((int) Math.round(Math.atan2(w, u) / (2 * Math.PI / S)), S);
    }
    /** Unit vector at the centre of a sector. */
    static double[] centre(int s) { double a = s * 2 * Math.PI / S; return new double[]{Math.cos(a), Math.sin(a)}; }

    private static float peakCell(int cx, int cz, int s) {
        Cell c = CELLS.get(key(cx, cz));
        return c == null ? 0 : s < 0 ? c.max() : c.peak[s];
    }

    private static float blend(double x, double z, int s) {
        double fx = x / size - 0.5, fz = z / size - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz);
        float ax = (float) (fx - cx), az = (float) (fz - cz);
        return (1 - az) * ((1 - ax) * peakCell(cx, cz, s) + ax * peakCell(cx + 1, cz, s))
                + az * ((1 - ax) * peakCell(cx, cz + 1, s) + ax * peakCell(cx + 1, cz + 1, s));
    }

    /**
     * Peak effective wind (m/s) from any direction, open ground, blended between map cells so no straight edges show.
     */
    static float peak(double x, double z) { return blend(x, z, -1); }

    /** Peak from one direction sector, open ground. */
    static float peak(double x, double z, int s) { return blend(x, z, s); }

    /** Direction the sector's peak blew towards (unit vector), from the nearest map cell that has one. */
    static float[] dir(double x, double z, int s) {
        Cell c = CELLS.get(key((int) Math.floor(x / size), (int) Math.floor(z / size)));
        if (c == null || c.peak[s] <= 0) { double[] v = centre(s); return new float[]{(float) v[0], (float) v[1]}; }
        return new float[]{(float) Math.cos(c.ang[s]), (float) Math.sin(c.ang[s])};
    }

    /** Direction of the strongest peak (unit vector). */
    static float[] dir(double x, double z) {
        Cell c = CELLS.get(key((int) Math.floor(x / size), (int) Math.floor(z / size)));
        if (c == null) return new float[]{1, 0};
        int b = 0;
        for (int s = 1; s < S; s++) if (c.peak[s] > c.peak[b]) b = s;
        return dir(x, z, b);
    }

    static boolean isEmpty() { return CELLS.isEmpty(); }

    private static void put(double x, double z, float e, float u, float w) {
        if (!(e >= MIN)) return;
        long k = key((int) Math.floor(x / size), (int) Math.floor(z / size));
        int sec = sector(u, w);
        Cell c = CELLS.get(k);
        if (c != null && c.peak[sec] >= e) return;
        if (c == null) CELLS.put(k, c = new Cell());
        c.peak[sec] = e;
        c.ang[sec] = (float) (Math.hypot(u, w) > 0.01 ? Math.atan2(w, u) : sec * 2 * Math.PI / S);
        dirty = true;
    }

    public static void mark(double x, double z, double radius, float ms, float u, float w) {
        for (double a = x - radius; a <= x + radius; a += size)
            for (double b = z - radius; b <= z + radius; b += size) put(a, b, ms, u, w);
    }

    // Copy for the far terrain
    private static volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<float[]> view = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();            // the cells' own peaks per sector: they only ever grow
    private static volatile int viewSize = 32;
    private static int viewTick;
    private static boolean viewOld = true;
    private static final int LAT = 32;                                     // blocks between the places where the shelter is worked out
    private record Node(long key, long at, float open, float eff) {}
    private static final Node[] NODES = new Node[1 << 18];
    private static final float[] NONE = new float[S];

    public static float viewPeak(double x, double z) {
        if (view.isEmpty()) return 0;
        double fx = x / LAT, fz = z / LAT; int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz); float ax = (float) (fx - cx), az = (float) (fz - cz), open = 0, eff = 0;
        for (int k = 0; k < 4; k++) {
            float w = ((k & 1) == 0 ? 1 - ax : ax) * (k < 2 ? 1 - az : az); Node n = node(cx + (k & 1), cz + (k >> 1)); open += w * n.open; eff += w * n.eff;
        }
        return eff > 24 && WindDamage.had((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4, open) ? 0 : eff;
    }

    private static Node node(int i, int j) {
        long k = key(i, j), now = System.nanoTime(); int at = (int) (k >>> 46); Node o = NODES[at];
        if (o != null && o.key == k && now - o.at < 60_000_000_000L) return o;
        var v = view; int sz = viewSize; double x = (double) i * LAT, z = (double) j * LAT, fx = x / sz - 0.5, fz = z / sz - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz); float ax = (float) (fx - cx), az = (float) (fz - cz), open = 0;
        float[] a = v.getOrDefault(key(cx, cz), NONE), b = v.getOrDefault(key(cx + 1, cz), NONE), c = v.getOrDefault(key(cx, cz + 1), NONE), d = v.getOrDefault(key(cx + 1, cz + 1), NONE), pk = new float[S];
        for (int s = 0; s < S; s++) { pk[s] = (1 - az) * ((1 - ax) * a[s] + ax * b[s]) + az * ((1 - ax) * c[s] + ax * d[s]); open = Math.max(open, pk[s]); }
        boolean land = open * 1.35f <= 24 || Lee.LAND.at((int) x, (int) z) != Lee.UNKNOWN; float eff = land ? 0 : open;
        if (land && open * 1.35f > 24) for (int s = 0; s < S; s++) {
            if (pk[s] * 1.35f <= Math.max(eff, 20)) continue;
            double[] u = centre(s); eff = Math.max(eff, pk[s] * Lee.gust(Lee.factor(Lee.LAND, x + 0.5, z + 0.5, u[0], u[1])));
        }
        Node n = new Node(k, land ? now : now - 50_000_000_000L, open, eff); NODES[at] = n; return n;
    }

    private static void publish() {
        var m = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<float[]>(CELLS.size());
        for (var e : CELLS.entrySet()) m.put(e.getKey().longValue(), e.getValue().peak);
        viewSize = size; view = m; viewOld = false;
    }

    static void tick(MinecraftServer s) {
        if (++viewTick >= 200) { viewTick = 0; if (viewOld || dirty) publish(); }
        if (++saveTick >= 1200) { saveTick = 0; if (dirty) save(s); }
        WeatherState.Snapshot n = WeatherState.latest;
        if (n == null || n == seen) return;
        seen = n;
        add(n, n.outer(), 0);
        add(n, n.inner(), 1);
    }

    private static void add(WeatherState.Snapshot s, WeatherState.Grid g, int slot) {
        if (g == null || s.modelSeconds() < SPINUP) { PREV[slot] = null; return; }
        float[] u = g.fields().get("wx"), w = g.fields().get("wz"), gu = g.fields().get("gust");
        int n = g.n();
        if (u == null || w == null) { PREV[slot] = null; return; }
        double dm = g.dx() * WorldScale.h;
        float[] e = new float[n * n];
        for (int r = 1; r < n - 1; r++) for (int c = 1; c < n - 1; c++) {
            int i = r * n + c;
            double v = Math.hypot(u[i], w[i]);
            if (!Double.isFinite(v)) continue;
            if (gu != null && gu[i] > v && Float.isFinite(gu[i])) v = gu[i];
            v = Math.min(v, WindField.GUST_MAX);
            if (!(v * 1.5 >= MIN)) continue;
            double vo = (w[i + 1] - w[i - 1] - u[i + n] + u[i - n]) / (2 * dm);
            e[i] = (float) v * WindField.factor(Math.abs(vo), dm);
        }
        Field p = PREV[slot];
        PREV[slot] = new Field(g.x0(), g.z0(), n, g.dx(), s.modelSeconds(), e);
        if (p == null || p.dx != g.dx() || p.t > s.modelSeconds()) return;
        int rim = (int) RIM, fill = (int) Math.ceil(g.dx() / size);     // map cells between two grid points
        for (int r = rim; r < n - rim; r++) for (int c = rim; c < n - rim; c++) {
            int i = r * n + c;
            if (!(e[i] >= MIN)) continue;
            double x = g.x0() + (c + 0.5) * g.dx(), z = g.z0() + (r + 0.5) * g.dx();
            float v = Math.min(e[i], p.at(x, z));
            if (!(v >= MIN)) continue;
            for (int a = 0; a < fill; a++) for (int b = 0; b < fill; b++)
                put(x + ((a + 0.5) / fill - 0.5) * g.dx(), z + ((b + 0.5) / fill - 0.5) * g.dx(), v, u[i], w[i]);
        }
    }

    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_wind.dat"); }

    /** After WorldScale.detect: the cell size follows the world scale. */
    public static void load(MinecraftServer s) {
        CELLS.clear(); dirty = false; saveTick = 0; seen = null; PREV[0] = PREV[1] = null; view = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(); java.util.Arrays.fill(NODES, null); viewOld = true; viewTick = 180;
        WindDamage.loadSeen(s);
        size = 32;
        while (size < 200.0 / WorldScale.h) size *= 2;
        Path f = file(s);
        if (!Files.exists(f)) return;
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
            int ver = in.readInt();
            if (ver != 1 && ver != 2) throw new java.io.IOException("unknown version " + ver);
            int sz = in.readInt(), n = in.readInt();
            for (int i = 0; i < n; i++) {
                long k = in.readLong();
                Cell c = new Cell();
                if (ver == 1) {                                         // one peak: into its direction's sector
                    float pk = in.readFloat(), dx = in.readFloat(), dz = in.readFloat();
                    if (!Float.isFinite(pk)) continue;
                    int sec = sector(dx, dz);
                    c.peak[sec] = pk; c.ang[sec] = (float) Math.atan2(dz, dx);
                } else {
                    int mask = in.readUnsignedByte();
                    for (int q = 0; q < S; q++) if ((mask >> q & 1) != 0) {
                        float pk = in.readFloat(), a2 = in.readFloat();
                        if (Float.isFinite(pk) && Float.isFinite(a2)) { c.peak[q] = pk; c.ang[q] = a2; }
                    }
                }
                if (c.max() > 0) CELLS.put(dev.mcweather.Keys.mix(k), c);
            }
            size = sz;
            if (ver == 1) dirty = true;
            ArwenWeather.LOG.info("wind history: {} cells of {} blocks (file v{})", CELLS.size(), size, ver);
        } catch (Exception e) { ArwenWeather.LOG.warn("wind history: could not read {}: {}", f, e.toString()); }
    }

    public static void save(MinecraftServer s) {
        WindDamage.saveSeen(s);
        if (!dirty) return;
        Path f = file(s), t = f.resolveSibling("arwenweather_wind.dat.tmp");
        try {
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t))))) {
                o.writeInt(2); o.writeInt(size); o.writeInt(CELLS.size());
                for (var e : CELLS.entrySet()) {
                    Cell c = e.getValue();
                    int mask = 0;
                    for (int q = 0; q < S; q++) if (c.peak[q] > 0) mask |= 1 << q;
                    o.writeLong(dev.mcweather.Keys.plain(e.getKey())); o.writeByte(mask);
                    for (int q = 0; q < S; q++) if ((mask >> q & 1) != 0) { o.writeFloat(c.peak[q]); o.writeFloat(c.ang[q]); }
                }
            }
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (Exception e) { ArwenWeather.LOG.warn("wind history: could not write {}: {}", f, e.toString()); }
    }
}
