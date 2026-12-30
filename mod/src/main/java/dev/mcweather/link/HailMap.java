package dev.mcweather.link;

import dev.mcweather.ArwenWeather;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Hail lying on the ground, on a coarse map in block coordinates like the snow map (cells of about 200 m). Hail
 * falling (Hail.at) piles up as ice (mm of water); once it stops falling it melts in the warm air, fast when it is
 * hot or rains on it, and the melt water runs into the flood map. A cell's cover in cm is 1.85 x its ice (stones pack
 * loosely). Ticked once a second on the server thread; the flood worker reads the melt (concurrent map).
 */
public final class HailMap {
    private HailMap() {}

    static final class Cell {
        volatile float ice, t2, melt, dMax;                          // mm w.e.; C; mm/h; largest stone (mm) that fell
    }

    /** Chunks catch up with it whenever they are loaded (HailDamage), so hail breaks things wherever it falls. */
    static final class Dose { final float[] e = new float[4]; float ux, uz, dMax; }
    private static final Map<Long, Dose> DOSE = new ConcurrentHashMap<>();

    /** Cover depth (cm) per mm of water: hail lies loose, about half ice. */
    public static final float CM_PER_MM = 0.185f;
    static final double MAX_ICE = 150;                               // mm w.e. (~28 cm), the worst piles of real storms
    private static final Map<Long, Cell> CELLS = new ConcurrentHashMap<>();
    private static int size = 32, saveTick, tick;
    private static boolean dirty;
    private static final int RIM = 2;

    private static long key(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    public static int cellSize() { return size; }
    public static boolean isEmpty() { return CELLS.isEmpty(); }

    /** Hail cover (cm) blended between cells; 0 where there is none. Any thread. */
    public static float depthCm(double x, double z) { return blend(x, z, 0) * CM_PER_MM; }

    /** Melt water (mm/h) running off the hail here. Any thread. */
    public static float meltMmH(double x, double z) { return blend(x, z, 1); }

    /** Largest stone that fell here (mm), for the look of the cover. */
    public static float stoneMm(double x, double z) {
        Cell c = CELLS.get(key((int) Math.floor(x / size), (int) Math.floor(z / size)));
        return c == null ? 0 : c.dMax;
    }

    /** Whether the map holds hail near (x, z) (within a cell). */
    public static boolean near(double x, double z) {
        if (CELLS.isEmpty()) return false;
        int cx = (int) Math.floor(x / size), cz = (int) Math.floor(z / size);
        for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) if (CELLS.containsKey(key(cx + a, cz + b))) return true;
        return false;
    }

    private static float blend(double x, double z, int what) {
        if (CELLS.isEmpty()) return 0;
        double fx = x / size - 0.5, fz = z / size - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz);
        float ax = (float) (fx - cx), az = (float) (fz - cz);
        return (1 - ax) * (1 - az) * v(cx, cz, what) + ax * (1 - az) * v(cx + 1, cz, what)
                + (1 - ax) * az * v(cx, cz + 1, what) + ax * az * v(cx + 1, cz + 1, what);
    }

    private static float v(int cx, int cz, int what) {
        Cell c = CELLS.get(key(cx, cz));
        return c == null ? 0 : what == 0 ? c.ice : c.melt;
    }

    /** /arwen hail clear. */
    public static void clear() { CELLS.clear(); DOSE.clear(); dirty = true; }

    public static boolean noDose() { return DOSE.isEmpty(); }

    /**
     * Damage dose here blended between cells: {glass, plant, crop, leaf, wind x, wind z, largest stone}; null: none.
     */
    public static float[] dose(double x, double z) {
        if (DOSE.isEmpty()) return null;
        double fx = x / size - 0.5, fz = z / size - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz);
        float ax = (float) (fx - cx), az = (float) (fz - cz);
        float[] o = new float[7];
        boolean any = false;
        for (int q = 0; q < 4; q++) {
            Dose d = DOSE.get(key(cx + (q & 1), cz + (q >> 1)));
            if (d == null) continue;
            any = true;
            float w = ((q & 1) == 1 ? ax : 1 - ax) * ((q >> 1) == 1 ? az : 1 - az);
            for (int k = 0; k < 4; k++) o[k] += w * d.e[k];
            o[4] += w * d.ux; o[5] += w * d.uz;
            o[6] = Math.max(o[6], d.dMax);
        }
        return any ? o : null;
    }

    public static String status() {
        double sum = 0, max = 0;
        for (Cell c : CELLS.values()) { sum += c.ice; max = Math.max(max, c.ice); }
        return String.format("hail map: %d cells of %d blocks, deepest %.1f cm (%.1f mm water), %d blocks broken, %s", CELLS.size(), size,
                max * CM_PER_MM, max, dev.mcweather.hail.HailDamage.broken, Hail.overridden() ? "test hail falling" : "no test hail");
    }

    /**
     * Model seconds per wall second: the run's achieved speed (0 while it is paused), else day1h's 24 (no model, or
     * the test hail).
     */
    static double speed(boolean ov) {
        double a = WeatherState.achieved;
        if (WeatherState.latest == null || !Double.isFinite(a) || a < 0) return 24.0;
        return ov ? Math.max(a, 24.0) : a;
    }

    public static void tick(MinecraftServer s) {
        if (++saveTick >= 1200) { saveTick = 0; if (dirty) save(s); }
        if (++tick % 20 != 0) return;
        WeatherState.Snapshot snap = WeatherState.latest;
        boolean ov = Hail.overridden();
        if (CELLS.isEmpty() && !ov && (snap == null || !maybeHail(snap))) return;
        double dtH = speed(ov) / 3600.0;
        java.util.Set<Long> done = new java.util.HashSet<>();
        if (ov) {
            for (ServerPlayer p : s.overworld().players()) {
                int r = Math.max(2, (int) Math.ceil(160.0 / size));
                int pcx = (int) Math.floor(p.getX() / size), pcz = (int) Math.floor(p.getZ() / size);
                for (int a = -r; a <= r; a++) for (int b = -r; b <= r; b++) step(pcx + a, pcz + b, snap, dtH, done);
            }
        } else if (snap != null) {
            if (snap.inner() != null) grid(snap.inner(), null, snap, dtH, done);
            if (snap.outer() != null) grid(snap.outer(), snap.inner(), snap, dtH, done);
        }
        // the rest of the hail on the ground melts
        for (var e : CELLS.entrySet()) {
            long k = e.getKey();
            if (done.contains(k)) continue;
            step((int) (k >> 32), (int) k, snap, dtH, done);
        }
    }

    private static boolean maybeHail(WeatherState.Snapshot s) {
        for (WeatherState.Grid g : new WeatherState.Grid[]{s.inner(), s.outer()}) {
            if (g == null) continue;
            float[] h = g.fields().get("hail");
            float[] f = h != null ? h : g.fields().get("dbz");
            if (f == null) continue;
            float thr = h != null ? 0.5f : 52f;
            for (float v : f) if (v >= thr) return true;
        }
        return false;
    }

    private static void grid(WeatherState.Grid g, WeatherState.Grid skip, WeatherState.Snapshot snap, double dtH, java.util.Set<Long> done) {
        float[] h = g.fields().get("hail");
        float[] f = h != null ? h : g.fields().get("dbz");
        if (f == null) return;
        float thr = h != null ? 0.5f : 52f;
        int n = g.n();
        // only around grid points with hail: cells of the map within one grid spacing of them
        int reach = (int) Math.ceil(g.dx() / size) + 1;
        for (int j = RIM; j < n - RIM; j++) for (int i = RIM; i < n - RIM; i++) {
            if (!(f[j * n + i] >= thr)) continue;
            double x = g.x0() + (i + 0.5) * g.dx(), z = g.z0() + (j + 0.5) * g.dx();
            if (skip != null && skip.contains(x, z)) continue;
            int cx = (int) Math.floor(x / size), cz = (int) Math.floor(z / size);
            for (int a = -reach; a <= reach; a++) for (int b = -reach; b <= reach; b++) step(cx + a, cz + b, snap, dtH, done);
        }
    }

    /** One wall second of one cell: hail falling adds ice, warm air and rain melt it. */
    private static void step(int cx, int cz, WeatherState.Snapshot snap, double dtH, java.util.Set<Long> done) {
        long k = key(cx, cz);
        if (!done.add(k)) return;
        double x = (cx + 0.5) * size, z = (cz + 0.5) * size;
        Hail.At h = Hail.at(snap, x, z);
        Cell c = CELLS.get(k);
        if (c == null && !h.any()) return;
        WeatherState.Grid g = snap == null ? null : snap.at(x, z);
        float t2 = g == null ? Float.NaN : dev.mcweather.micro.Micro.at(g, x, z).t;
        float rain = g == null ? 0 : Math.max(0, g.sample("rain", x, z));
        if (!Float.isFinite(rain)) rain = 0;
        if (c == null) { c = new Cell(); c.t2 = Float.isFinite(t2) ? t2 : 15f; CELLS.put(k, c); }
        if (Float.isFinite(t2)) c.t2 = t2;
        float tt = c.t2;
        double add = h.any() ? h.rate() * dtH : 0;
        if (h.any()) {
            c.dMax = Math.max(c.dMax * (float) Math.exp(-dtH / 2), h.mm());
            float[] rt = dev.mcweather.hail.HailDamage.rates(snap, x, z, h);
            double sec = dtH * 3600, tot = rt[0] + rt[1] + rt[2] + rt[3];
            if (tot > 0 && sec > 0) {
                Dose d = DOSE.computeIfAbsent(k, q -> new Dose());
                float old = d.e[0] + d.e[1] + d.e[2] + d.e[3], dd = (float) (tot * sec);
                d.ux = (d.ux * old + rt[4] * dd) / (old + dd); d.uz = (d.uz * old + rt[5] * dd) / (old + dd);
                for (int i = 0; i < 4; i++) d.e[i] += (float) (rt[i] * sec);
                d.dMax = Math.max(d.dMax, h.mm());
            }
        }
        double melt = tt > 0 ? 0.5 * tt + 0.0125 * rain * tt + 0.3 : 0;
        double lost = Math.min(c.ice + add, melt * dtH);
        float ice = (float) Math.min(MAX_ICE, c.ice + add - lost);
        c.melt = (float) (dtH > 0 ? lost / dtH : 0);
        if (ice < 0.05f && !h.any()) { CELLS.remove(k); dirty = true; return; }
        c.ice = Math.max(0, ice);
        dirty = true;
    }

    /** Layers of hail cover (0-8) on a column: below 1 cm only some columns have a stone layer. */
    public static int layers(double x, double z, int bx, int bz) {
        float d = depthCm(x, z);
        if (d <= 0.02f) return 0;
        if (d < 1f) {
            int hsh = (bx * 73856093) ^ (bz * 19349663);
            hsh ^= hsh >>> 13; hsh *= 0x5bd1e995; hsh ^= hsh >>> 15;
            return ((hsh & 0xffff) / 65536f) < d ? 1 : 0;
        }
        return Math.min(8, 1 + (int) Math.floor(d / 6f));
    }

    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_hail.dat"); }

    public static void load(MinecraftServer s) {
        CELLS.clear(); DOSE.clear(); dirty = false; saveTick = 0;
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
                c.ice = in.readFloat(); c.t2 = in.readFloat(); c.dMax = in.readFloat();
                if (Float.isFinite(c.ice) && c.ice > 0) CELLS.put(k, c);
            }
            if (ver >= 2) {
                int m = in.readInt();
                for (int i = 0; i < m; i++) {
                    long k = in.readLong();
                    Dose d = new Dose();
                    for (int j = 0; j < 4; j++) d.e[j] = in.readFloat();
                    d.ux = in.readFloat(); d.uz = in.readFloat(); d.dMax = in.readFloat();
                    DOSE.put(k, d);
                }
            }
            size = sz;
            ArwenWeather.LOG.info("hail map: {} cells of {} blocks, {} damage cells", CELLS.size(), size, DOSE.size());
        } catch (Exception e) { ArwenWeather.LOG.warn("hail map: could not read {}: {}", f, e.toString()); }
    }

    public static void save(MinecraftServer s) {
        if (!dirty) return;
        Path f = file(s), t = f.resolveSibling("arwenweather_hail.dat.tmp");
        try {
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t))))) {
                var snap = new java.util.HashMap<>(CELLS);
                o.writeInt(2); o.writeInt(size); o.writeInt(snap.size());
                for (var e : snap.entrySet()) {
                    Cell c = e.getValue();
                    o.writeLong(e.getKey());
                    o.writeFloat(c.ice); o.writeFloat(c.t2); o.writeFloat(c.dMax);
                }
                var ds = new java.util.HashMap<>(DOSE);
                o.writeInt(ds.size());
                for (var e : ds.entrySet()) {
                    Dose d = e.getValue();
                    o.writeLong(e.getKey());
                    for (int j = 0; j < 4; j++) o.writeFloat(d.e[j]);
                    o.writeFloat(d.ux); o.writeFloat(d.uz); o.writeFloat(d.dMax);
                }
            }
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (Exception e) { ArwenWeather.LOG.warn("hail map: could not write {}: {}", f, e.toString()); }
    }
}
