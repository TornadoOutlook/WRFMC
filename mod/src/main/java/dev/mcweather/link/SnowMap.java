package dev.mcweather.link;

import dev.mcweather.ArwenWeather;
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

/**
 * Snow on the ground over everything the model domain has covered, loaded chunks or not, on a coarse map in block
 * coordinates (cells of about 200 m). Inside the model the depth is the model's own (snowd); without it the map
 * integrates snowfall, melt and settling itself. Each cell also keeps how much of it is fresh (loose, unsettled)
 * snow, and the wind that shaped it (drift): drifts form where fresh snow met a strong wind. Chunks take their snow
 * from here when they load.
 */
public final class SnowMap {
    private SnowMap() {}

    static final class Cell {
        float depth, fresh, dx, dz, t2;                              // cm; cm; m/s; C
        float cold;                                                  // depth on ground COLDER degrees colder than the cell (cm)
        float[] s;                                                   // drift snow per sector (blocks^2), null = none
    }

    public static final int SECTORS = 16;
    static final double TAU_ERODE = 1.5, MIN_TURN = 0.25;   // h; erosion factor of a near sector

    public static int sector(double ux, double uz) {
        return Math.floorMod((int) Math.round(Math.atan2(uz, ux) / (2 * Math.PI / SECTORS)), SECTORS);
    }

    /**
     * Wind towards (ux, uz) (m/s, strength str at t2 C) blows for dtH hours over loose snow (cm): its own lee fills
     * with what it drives along, up to the supply; the drifts of the other directions are eroded and their snow moved
     * into its lee.
     */
    static void blow(Cell cl, double ux, double uz, float str, float loose, float t2, double dtH) {
        if (str <= 0 || dtH <= 0) return;
        if (cl.s == null) cl.s = new float[SECTORS];
        double ang = Math.atan2(uz, ux), moved = 0;
        int cur = sector(ux, uz);
        for (int k = 0; k < SECTORS; k++) {
            if (k == cur || cl.s[k] <= 0) continue;
            double e = Math.max(MIN_TURN, (1 - Math.cos(ang - k * 2 * Math.PI / SECTORS)) / 2);
            double take = cl.s[k] * (1 - Math.exp(-dtH * str * e / TAU_ERODE));
            if (cl.s[k] - take < 0.01) take = cl.s[k];
            cl.s[k] -= (float) take; moved += take;
        }
        double sc = cl.s[cur] + moved, t = Drift.supply(loose, 1);
        if (sc < t) sc += Math.min(t - sc, Drift.flux(Math.hypot(ux, uz), t2) * Math.min(1, loose / 3) * dtH);
        cl.s[cur] = (float) sc;
        cap(cl);
    }

    /** No more drift snow than the snow there is (the whole cover over the fetch). */
    private static void cap(Cell cl) {
        if (cl.s == null) return;
        double sum = 0, max = Drift.supply(cl.depth, 1);
        for (float v : cl.s) sum += v;
        if (sum > max && sum > 0) for (int k = 0; k < SECTORS; k++) cl.s[k] *= (float) (max / sum);
    }

    /**
     * What lies at a spot: depth and fresh in cm, t2 the last air temperature (C), (dx, dz) the drift wind (m/s), s
     * the drift snow per sector (blocks^2, null = none).
     */
    public record At(float depth, float fresh, float t2, float dx, float dz, float[] s, float cold) {
        /**
         * The same place at its own air temperature t (C), with k times the cell's cover: hill tops colder than the
         * cell's mean keep the snow that melts below them.
         */
        public At local(float t, float k) {
            if (!Float.isFinite(t)) t = t2;
            float a = Math.max(0, Math.min(1, (t2 - t) / COLDER)), d = depth + (cold - depth) * a;
            return new At(d * k, Math.min(d, fresh + (cold - depth) * a) * k, t, dx, dz, s, cold * k);
        }
    }

    private static final Map<Long, Cell> CELLS = new HashMap<>();
    private static int size = 32, saveTick;
    private static boolean dirty;
    private static WeatherState.Snapshot seen;
    private static double lastT = Double.NaN;
    private static final int RIM = 2;
    static final float COLDER = 3;
    static final double MAX_DT_H = 3, FRESH_TAU_COLD = 48, FRESH_TAU_WARM = 18, FRESH_TAU_THAW = 5, DRIFT_TAU = 6;

    private static long key(int cx, int cz) { return dev.mcweather.Keys.mix(((long) cx << 32) ^ (cz & 0xffffffffL)); }

    public static int cellSize() { return size; }
    public static boolean isEmpty() { return CELLS.isEmpty(); }

    private static Cell cell(double x, double z) { return CELLS.get(key((int) Math.floor(x / size), (int) Math.floor(z / size))); }

    /** Depth, fresh, temperature and drift wind blended between cells (no straight edges). */
    public static At at(double x, double z) {
        double fx = x / size - 0.5, fz = z / size - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz);
        float ax = (float) (fx - cx), az = (float) (fz - cz);
        Cell[] c = {CELLS.get(key(cx, cz)), CELLS.get(key(cx + 1, cz)), CELLS.get(key(cx, cz + 1)), CELLS.get(key(cx + 1, cz + 1))};
        float[] w = {(1 - ax) * (1 - az), ax * (1 - az), (1 - ax) * az, ax * az};
        float d = 0, f = 0, t = 0, tw = 0, ux = 0, uz = 0, cd = 0;
        float[] s = null;
        boolean any = false;
        for (int i = 0; i < 4; i++) {
            if (c[i] == null) continue;
            any = true;
            d += w[i] * c[i].depth; cd += w[i] * Math.max(c[i].cold, c[i].depth); f += w[i] * c[i].fresh; t += w[i] * c[i].t2; tw += w[i];
            ux += w[i] * c[i].dx; uz += w[i] * c[i].dz;
            if (c[i].s != null && w[i] > 0) {
                if (s == null) s = new float[SECTORS];
                for (int k = 0; k < SECTORS; k++) s[k] += w[i] * c[i].s[k];
            }
        }
        if (!any) return null;
        if (tw <= 0) {
            Cell n = cell(x, z);
            return new At(d, f, n == null ? 0 : n.t2, n == null ? 0 : n.dx, n == null ? 0 : n.dz, n == null || n.s == null ? null : n.s.clone(), cd);
        }
        return new At(d, f, t / tw, ux / tw, uz / tw, s, cd);
    }

    public static void mark(double x, double z, double radius, float cm, float freshCm, float wx, float wz, float t2) {
        for (double a = x - radius; a <= x + radius + size; a += size)
            for (double b = z - radius; b <= z + radius + size; b += size) {
                long k = key((int) Math.floor(a / size), (int) Math.floor(b / size));
                if (cm <= 0) { CELLS.remove(k); continue; }
                Cell c = CELLS.computeIfAbsent(k, q -> new Cell());
                c.depth = cm; c.fresh = Math.min(cm, freshCm); c.dx = wx; c.dz = wz; c.t2 = t2;
                c.s = null;
                float str = Drift.strength(Math.hypot(wx, wz), t2);
                if (str > 0) { c.s = new float[SECTORS]; c.s[sector(wx, wz)] = (float) Drift.supply(Drift.loose(c.depth, c.fresh, t2), str); cap(c); }
            }
        dirty = true;
    }

    /**
     * /arwen blow: wind of v m/s towards (ux, uz) for some hours over the snow within radius (cold, so the snow is
     * loose). The drift wind follows it.
     */
    public static int blowAt(double x, double z, double radius, double v, double ux, double uz, double hours) {
        double l = Math.hypot(ux, uz);
        ux = ux / l * v; uz = uz / l * v;
        int n = 0;
        for (var e : CELLS.entrySet()) {
            long k = dev.mcweather.Keys.plain(e.getKey());
            double cx = ((int) (k >> 32) + 0.5) * size, cz = ((int) k + 0.5) * size;
            if (Math.abs(cx - x) > radius + size || Math.abs(cz - z) > radius + size) continue;
            Cell c = e.getValue();
            float t2 = Math.min(c.t2, -6f);
            for (double h = 0; h < hours; h += 0.5) {
                double dt = Math.min(0.5, hours - h);
                blow(c, ux, uz, Drift.strength(v, t2), Drift.loose(c.depth, c.fresh, t2), t2, dt);
                float a = (float) (1 - Math.exp(-dt / DRIFT_TAU));
                c.dx += (float) ((ux - c.dx) * a); c.dz += (float) ((uz - c.dz) * a);
            }
            n++;
        }
        if (n > 0) dirty = true;
        return n;
    }

    /** Copy of the cell depths for the map screen (render thread), refreshed every second. */
    private static volatile it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap view = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(), viewC = view;
    private static volatile int viewSize = 32;
    private static int viewTick;

    /** Snow on the ground (cm) blended between cells, from the copy; 0 where there is none. Any thread. */
    public static float viewDepth(double x, double z) { return blend(view, x, z); }

    /** Same on ground dT degrees warmer (below 0: colder) than the model's cell. */
    public static float viewDepth(double x, double z, float dT) {
        float d = blend(view, x, z);
        return dT < 0 ? d + (blend(viewC, x, z) - d) * Math.min(1, -dT / COLDER) : d;
    }

    private static float blend(it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap v, double x, double z) {
        if (v.isEmpty()) return 0;
        int sz = viewSize;
        double fx = x / sz - 0.5, fz = z / sz - 0.5;
        int cx = (int) Math.floor(fx), cz = (int) Math.floor(fz);
        float ax = (float) (fx - cx), az = (float) (fz - cz);
        return (1 - ax) * (1 - az) * v.get(key(cx, cz)) + ax * (1 - az) * v.get(key(cx + 1, cz))
                + (1 - ax) * az * v.get(key(cx, cz + 1)) + ax * az * v.get(key(cx + 1, cz + 1));
    }

    /** Hours without a model run (slept through), waiting to be gone through. */
    public record Hour(WeatherState.Grid g, double hours) {}
    public static final java.util.Queue<Hour> PAST = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static int pastTick;

    public static void tick(MinecraftServer s) {
        if (!PAST.isEmpty() && ++pastTick % 4 == 0) {                  // half an hour at a time, so no tick gets long
            Hour h = PAST.poll(); if (h != null) {
                for (int i = 0; i < 2; i++) update(h.g, null, h.hours / 2);
                if (PAST.isEmpty()) dev.mcweather.ArwenWeather.LOG.info("lying snow after the hours slept through: {} cells, {} cm at most", CELLS.size(), Math.round(CELLS.values().stream().mapToDouble(c -> c.depth).max().orElse(0)));
            }
        }
        if (++saveTick >= 1200) { saveTick = 0; if (dirty) save(s); }
        if (++viewTick >= 20) {
            viewTick = 0;
            var m = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(CELLS.size()); var mc = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(CELLS.size());
            for (var e : CELLS.entrySet()) { long k = e.getKey(); m.put(k, e.getValue().depth); mc.put(k, Math.max(e.getValue().cold, e.getValue().depth)); }
            viewSize = size; viewC = mc; view = m;
        }
        WeatherState.Snapshot n = WeatherState.latest;
        if (n == null || n == seen) return;
        seen = n;
        double t = n.modelSeconds();
        double dtH = Double.isNaN(lastT) || t < lastT ? 0 : Math.min(MAX_DT_H, (t - lastT) / 3600.0);
        lastT = t;
        if (n.inner() != null) update(n.inner(), null, dtH);
        if (n.outer() != null) update(n.outer(), n.inner(), dtH);
    }

    private static void update(WeatherState.Grid g, WeatherState.Grid skip, double dtH) {
        float[] snow = g.fields().get("snow"), rain = g.fields().get("rain"), t2f = g.fields().get("t2"), sd = g.fields().get("snowd");
        float[] u = g.fields().get("wx"), w = g.fields().get("wz");
        if (t2f == null) return;
        double lo = g.x0() + RIM * g.dx(), hi = g.x0() + (g.n() - RIM) * g.dx();
        double lz = g.z0() + RIM * g.dx(), hz = g.z0() + (g.n() - RIM) * g.dx();
        int c0 = (int) Math.ceil(lo / size - 0.5), c1 = (int) Math.floor(hi / size - 0.5);
        int r0 = (int) Math.ceil(lz / size - 0.5), r1 = (int) Math.floor(hz / size - 0.5);
        for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) {
            double x = (c + 0.5) * size, z = (r + 0.5) * size;
            if (skip != null && skip.contains(x, z)) continue;
            float t2 = g.sample("t2", x, z) - 273.15f;
            if (!Float.isFinite(t2)) continue;
            float sn = snow == null ? 0 : Math.max(0, g.sample("snow", x, z));
            float rn = rain == null ? 0 : Math.max(0, g.sample("rain", x, z));
            float d = sd == null ? Float.NaN : g.sample("snowd", x, z);
            // the land model books graupel and hail as snow: above freezing, where hail lies, it is no new snow
            if (Float.isFinite(d) && t2 > 0.5f && HailMap.near(x, z)) d = Math.min(d, CELLS.containsKey(key(c, r)) ? CELLS.get(key(c, r)).depth : 0);
            long k = key(c, r);
            Cell cl = CELLS.get(k);
            float old = cl == null ? 0 : cl.depth;
            // new snow (cm): colder snow is fluffier, about 10 cm per mm of water at -5 C
            float cold = cl == null ? 0 : Math.max(cl.cold, old);
            float ratio = (float) Math.max(0.6, Math.min(1.6, 1 + (-t2 - 5) * 0.05));
            float fall = (float) (sn * ratio * dtH);
            float nd;
            if (Float.isFinite(d)) nd = Math.max(0, d);
            else {
                nd = old + fall;
                if (t2 > 0) nd -= (float) ((0.15 * t2 + 0.1 * rn) * dtH);       // degree-hour melt: ~3.6 cm/K/day, rain speeds it
                nd = Math.max(0, nd);
            }
            // the same cell's snow on ground COLDER degrees colder (its hill tops): rain may be snow there and melt
            // comes later
            float tc = t2 - COLDER;
            float fallC = (float) ((sn + rn * Math.max(0, Math.min(1, 1 - tc))) * Math.max(0.6, Math.min(1.6, 1 + (-tc - 5) * 0.05)) * dtH);
            float nc = cold + fallC - (tc > 0 ? (float) ((0.15 * tc + 0.1 * rn) * dtH) : 0);
            // (settling as in the cold) a snapshot is only ~15 model s apart: keep thin new snow (mm per step) so it
            // can add up
            if (cl == null && (nc < 0.001f || nc < 0.5f && !(fallC > 0))) continue;
            if (nc < 0.05f && !(fallC > 0)) { CELLS.remove(k); dirty = true; continue; }
            if (cl == null) CELLS.put(k, cl = new Cell());
            if (cl.s != null && nd < old && old > 0)
                for (int q = 0; q < SECTORS; q++) cl.s[q] *= nd / old;
            // fresh snow settles and binds: over a few days in the cold (then the wind moves it no more), quickly
            // once it thaws
            double tau = t2 > 0.5 ? FRESH_TAU_THAW : t2 < -3 ? FRESH_TAU_COLD : t2 >= -1 ? FRESH_TAU_WARM : FRESH_TAU_WARM + (FRESH_TAU_COLD - FRESH_TAU_WARM) * (-1 - t2) / 2;
            float fr = (float) (cl.fresh * Math.exp(-dtH / tau)) + fall;
            if (!Float.isFinite(d)) nd = Math.max(0, nd - 0.3f * (cl.fresh - (float) (cl.fresh * Math.exp(-dtH / tau))));
            if (cl.cold > 0) nc -= 0.3f * (float) (cl.fresh * (1 - Math.exp(-dtH / FRESH_TAU_COLD)));
            nc = Math.max(nd, nc);
            fr = Math.min(fr, nd);
            float ux = u == null ? 0 : g.sample("wx", x, z), uz = w == null ? 0 : g.sample("wz", x, z);
            if (!Float.isFinite(ux) || !Float.isFinite(uz)) { ux = 0; uz = 0; }
            double v = Math.hypot(ux, uz);
            boolean loose = fr > 0.5f || (t2 < -5 && v > 9);
            if (nd < 1) { cl.dx = 0; cl.dz = 0; cl.s = null; }
            else if (v > 5 && loose && dtH > 0) {
                float a = (float) (1 - Math.exp(-dtH / DRIFT_TAU));
                cl.dx += (ux - cl.dx) * a; cl.dz += (uz - cl.dz) * a;
                cl.depth = nd;
                blow(cl, ux, uz, Drift.strength(v, t2), Drift.loose(nd, fr, t2), t2, dtH);
                dirty = true;
            } else if (fall > 0 && nd > old && old > 0) {
                float a = old / nd;
                cl.dx *= a; cl.dz *= a;
            }
            if (cl.depth != nd || cl.cold != nc || cl.fresh != fr || cl.t2 != t2) dirty = true;
            cl.depth = nd; cl.cold = nc; cl.fresh = fr; cl.t2 = t2;
        }
    }

    private static final int COLD_TAG = 0x434f4c44;
    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_snow.dat"); }

    /** After WorldScale.detect: the cell size follows the world scale (about 200 m). */
    public static void load(MinecraftServer s) {
        PAST.clear(); CELLS.clear(); dirty = false; saveTick = 0; seen = null; lastT = Double.NaN; view = viewC = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(); viewTick = 20;
        size = 32;
        while (size < 200.0 / WorldScale.h) size *= 2;
        Path f = file(s);
        if (!Files.exists(f)) return;
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
            int ver = in.readInt();
            if (ver != 1 && ver != 2) throw new java.io.IOException("unknown version " + ver);
            int sz = in.readInt(), n = in.readInt();
            Cell[] all = new Cell[n];
            for (int i = 0; i < n; i++) {
                long k = dev.mcweather.Keys.mix(in.readLong());
                Cell c = new Cell();
                c.depth = in.readFloat(); c.fresh = in.readFloat(); c.dx = in.readFloat(); c.dz = in.readFloat(); c.t2 = in.readFloat();
                if (ver >= 2) {
                    int ns = in.readUnsignedByte();
                    if (ns > 0) { c.s = new float[SECTORS]; for (int q = 0; q < ns; q++) { float v = in.readFloat(); if (q < SECTORS && Float.isFinite(v)) c.s[q] = Math.max(0, v); } }
                } else {
                    float str = Drift.strength(Math.hypot(c.dx, c.dz), c.t2);
                    if (str > 0) { c.s = new float[SECTORS]; c.s[sector(c.dx, c.dz)] = (float) Drift.supply(Drift.loose(c.depth, c.fresh, c.t2), str); }
                }
                if (Float.isFinite(c.depth)) { CELLS.put(k, c); all[i] = c; }
            }
            try {
                if (in.readInt() == COLD_TAG) for (Cell c : all) { float v = in.readFloat(); if (c != null && Float.isFinite(v)) c.cold = Math.max(0, v); }
            } catch (java.io.EOFException old) { /* saved before there was a cold depth */ }
            CELLS.values().removeIf(c -> !(c.depth > 0) && !(c.cold > 0));
            size = sz;
            ArwenWeather.LOG.info("snow map: {} cells of {} blocks", CELLS.size(), size);
        } catch (Exception e) { ArwenWeather.LOG.warn("snow map: could not read {}: {}", f, e.toString()); }
    }

    public static void save(MinecraftServer s) {
        if (!dirty) return;
        Path f = file(s), t = f.resolveSibling("arwenweather_snow.dat.tmp");
        try {
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t))))) {
                o.writeInt(2); o.writeInt(size); o.writeInt(CELLS.size());
                for (var e : CELLS.entrySet()) {
                    Cell c = e.getValue();
                    o.writeLong(dev.mcweather.Keys.plain(e.getKey()));
                    o.writeFloat(c.depth); o.writeFloat(c.fresh); o.writeFloat(c.dx); o.writeFloat(c.dz); o.writeFloat(c.t2);
                    o.writeByte(c.s == null ? 0 : SECTORS);
                    if (c.s != null) for (float v : c.s) o.writeFloat(v);
                }
                o.writeInt(COLD_TAG);
                for (var c : CELLS.values()) o.writeFloat(c.cold);
            }
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (Exception e) { ArwenWeather.LOG.warn("snow map: could not write {}: {}", f, e.toString()); }
    }
}
