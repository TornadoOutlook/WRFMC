package dev.mcweather.river;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.Hail;
import dev.mcweather.link.HailMap;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.*;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.*;

/**
 * Streams, flash floods and snowmelt. Two {@link Net}s on one low-priority thread: * The wide net covers the whole
 * weather domain at the terrain's own sampling (200 m): rain and melting snow run off the ground ({@link Ground}, 3 x
 * 3 cells each) into it, so a cloudburst in the mountains comes down a dry canyon tens of km away some model time
 * later. * Near the player, 896 x 896 blocks, more than is loaded, the water itself runs over the blocks really there
 * ({@link Surge}, 2 x 2 blocks a cell, one block a metre, real seconds).
 */
public final class Rivers {
    private Rivers() {}

    static final int M = 448, B = 2, SPAN = M * B, MOVE = 64, GF = 3;
    static final double HEAD = 1.0, SOAK = 3e-4, BED_LOSS = 25 / 3.6e6;

    static final double SPEED = 1.6;
    static final int WARM = 60;

    private static final Object LOCK = new Object();
    // wide net (worker, under LOCK)
    private static WeatherState.Grid terr;
    private static Net wide;
    private static Ground ground;
    private static float[] wIn, wLoss, share;                             // m3/s per cell; m/s; pond share per ground cell
    private static double lastT = Double.NaN, clock;
    private static WeatherState.Snapshot seen;
    private static long lastWall, lastPub;
    private static Net near;
    private static int nx0 = Integer.MIN_VALUE, nz0;
    private static Surge surge;
    private static float[] nIn, src;                                      // m3/s: run off per cell; poured into each cell
    private static volatile long bornAt;
    private static volatile long tickAt;                                  // last server tick: a paused game holds the water
    private static boolean heard;
    private static int pourCell = -1; private static double pourQ; private static long pourEnd, pourFrom;
    private static final Queue<int[]> DUG = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static int[] nWide;                                           // wide cell of each near cell
    private static short[] blocks;                                        // ground per block, NONE unknown
    private static int[][] gates;                                         // {wide cell upstream of the edge, near cell it enters at}
    private static volatile boolean stale = true;
    private static int heightsNew;
    private static final Queue<Long> LOADED = new java.util.concurrent.ConcurrentLinkedQueue<>(), FRESH = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static float[] gathered;                                      // m3/s coming together at each near cell

    private static volatile double px = Double.NaN, pz;
    private static volatile boolean running;
    private static volatile Thread worker;
    /** Ground (block y of the first free block) of the 256 columns of each loaded chunk, without flood water. */
    private static final Map<Long, short[]> HEIGHT = new ConcurrentHashMap<>();
    private static int scan;

    static final short NONE = Short.MIN_VALUE;
    /**
     * The water per block column: surface in eighths of a block (NONE dry), ground (NONE unknown); per cell velocity
     * (m/s), depth (blocks) and how much of it has only just come (0..1), velocity at the surface; columns with a
     * violent current.
     */
    public record View(int x0, int z0, short[] top, short[] base, float[] vx, float[] vz, float[] deep, float[] front, float[] sx, float[] sz, int[] fierce) {
        int at(double x, double z) {
            int c = (int) Math.floor(x) - x0, r = (int) Math.floor(z) - z0;
            return c < 0 || r < 0 || c >= SPAN || r >= SPAN ? -1 : r * SPAN + c;
        }
        int cell(int i) { return i / SPAN / B * M + i % SPAN / B; }
    }
    private static volatile View view;
    private static volatile Set<Long> wetChunks = Set.of();
    public static final Set<Long> CHANGED = ConcurrentHashMap.newKeySet();

    static long key(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    // Lifecycle
    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_rivers.dat"); }

    public static void load(MinecraftServer s) {
        PAST.clear();
        stop();
        synchronized (LOCK) {
            terr = null; wide = null; ground = null; near = null; nx0 = Integer.MIN_VALUE; surge = null; src = null; view = null; JAM.clear(); wetChunks = Set.of(); CHANGED.clear(); HEIGHT.clear(); DUG.clear(); LOADED.clear(); FRESH.clear(); pourCell = -1; heard = false; bornAt = System.nanoTime();
            lastT = Double.NaN; seen = null; clock = 0; stale = true; px = Double.NaN; old = null; share = null;
            old = read(file(s));
            if (surge != null) publish();
        }
        running = true; lastWall = System.nanoTime();
        Thread t = new Thread(Rivers::work, "ArWen rivers"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); worker = t; t.start();
    }

    private static Old read(Path f) {
            if (Files.exists(f)) try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f)), 1 << 16))) {
                int ver = in.readInt(); if (ver != 1 && ver != 2) throw new IOException("unknown version");
                Old o = new Old(); o.x0 = in.readDouble(); o.z0 = in.readDouble(); o.dx = in.readDouble(); o.n = in.readInt(); o.gn = in.readInt();
                if (o.n < 8 || o.n > 4096 || o.gn != o.n / GF) throw new IOException("bad size");
                o.s = floats(in, o.n * o.n); o.w = floats(in, o.gn * o.gn); o.run = floats(in, o.gn * o.gn); o.base = floats(in, o.gn * o.gn); o.debt = floats(in, o.gn * o.gn);
                if (ver == 2) try { near(in); } catch (Exception e) { surge = null; nx0 = Integer.MIN_VALUE; ArwenWeather.LOG.warn("rivers: the water near the player was not readable: {}", e.toString()); }
                return o;
            } catch (Exception e) { ArwenWeather.LOG.warn("rivers: could not read {}: {}", f, e.toString()); }
            return null;
    }

    /** The water around the player as saved. */
    private static void near(DataInputStream in) throws IOException {
        if (!in.readBoolean()) return;
        int x0 = in.readInt(), z0 = in.readInt(), m = M * M; if (in.readInt() != M || in.readInt() != B) return;
        short[] bl = new short[SPAN * SPAN]; for (int i = 0; i < bl.length; i++) bl[i] = in.readShort();
        float[] z = new float[m]; for (int i = 0; i < m; i++) z[i] = in.readShort();
        int sea = WorldScale.sea(); boolean[] sink = new boolean[m]; for (int i = 0; i < m; i++) { sink[i] = z[i] <= sea; z[i] -= sea; }
        Surge g = new Surge(M, B, z, sink); System.arraycopy(floats(in, m), 0, g.h, 0, m); signed(in, g.qx); signed(in, g.qz); float[] f = floats(in, m);
        for (int i = 0; i < m; i++) if (g.h[i] > 200) g.h[i] = 0;
        g.wake(); surge = g; relief = null; src = f; blocks = bl; nx0 = x0; nz0 = z0; stale = true;
    }
    private static void signed(DataInputStream in, float[] a) throws IOException { for (int i = 0; i < a.length; i++) { float v = in.readFloat(); a[i] = Float.isFinite(v) ? Math.max(-500, Math.min(500, v)) : 0; } }

    public static void stop() {
        running = false; Thread t = worker; worker = null;
        if (t != null) { t.interrupt(); try { t.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    }

    public static void save(MinecraftServer s) { write(file(s)); }

    public static void saveSoon(MinecraftServer s) { saveTo = file(s); }
    private static volatile Path saveTo;

    private static void write(Path f) {
        synchronized (LOCK) {
            Old o = wide == null ? old : keep();
            if (o == null) return;
            Path t = f.resolveSibling("arwenweather_rivers.dat.tmp");
            try {
                try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t)), 1 << 16))) {
                    out.writeInt(2); out.writeDouble(o.x0); out.writeDouble(o.z0); out.writeDouble(o.dx); out.writeInt(o.n); out.writeInt(o.gn);
                    for (float[] a : new float[][]{o.s, o.w, o.run, o.base, o.debt}) for (float v : a) out.writeFloat(Float.intBitsToFloat(Float.floatToRawIntBits(v) & 0xfffff000));
                    out.writeBoolean(surge != null);
                    if (surge != null) {
                        out.writeInt(nx0); out.writeInt(nz0); out.writeInt(M); out.writeInt(B); int sea = WorldScale.sea();
                        for (short v : blocks) out.writeShort(v); for (float v : surge.z) out.writeShort(Math.round(v) + sea);
                        for (float[] a : new float[][]{surge.h, surge.qx, surge.qz, src}) for (float v : a) out.writeFloat(Float.intBitsToFloat(Float.floatToRawIntBits(v) & 0xfffff000));
                    }
                }
                Files.move(t, f, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) { ArwenWeather.LOG.warn("rivers: could not write {}: {}", f, e.toString()); }
        }
    }

    private static float[] floats(DataInputStream in, int n) throws IOException {
        float[] a = new float[n];
        for (int i = 0; i < n; i++) { float v = in.readFloat(); a[i] = Float.isFinite(v) ? Math.max(0, v) : 0; }
        return a;
    }

    /** What is carried from one weather domain (or session) to the next, by place. */
    private static final class Old { double x0, z0, dx; int n, gn; float[] s, w, run, base, debt; }
    private static Old old;
    private static Old keep() {
        Old o = new Old(); o.x0 = terr.x0(); o.z0 = terr.z0(); o.dx = terr.dx(); o.n = wide.n; o.gn = ground.n;
        o.s = wide.s; o.w = ground.w; o.run = ground.run; o.base = ground.base; o.debt = ground.debt;
        return o;
    }

    // The thread
    private static void work() {
        while (running && worker == Thread.currentThread()) {
            try {
                for (int e = 0; e < 5 && FRESH.isEmpty(); e++) Thread.sleep(50);
                if (!dev.mcweather.link.FloodMap.enabled) { lastWall = System.nanoTime(); lastT = Double.NaN; if (view != null || surge != null) synchronized (LOCK) { dry(); } continue; }
                synchronized (LOCK) { step(); }
                Path f = saveTo; if (f != null) { saveTo = null; write(f); }
            } catch (InterruptedException e) { return; }
            catch (Throwable t) { ArwenWeather.LOG.warn("rivers: {}", t.toString(), t); try { Thread.sleep(5000); } catch (InterruptedException e) { return; } }
        }
    }

    private static void dry() { Set<Long> w = wetChunks; view = null; surge = null; nx0 = Integer.MIN_VALUE; wetChunks = Set.of(); CHANGED.addAll(w); }

    public static final java.util.Queue<dev.mcweather.link.SnowMap.Hour> PAST = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private static void step() {
        long now = System.nanoTime();
        double wall = Math.min(5, (now - lastWall) / 1e9); lastWall = now;
        WeatherState.Grid t = WeatherState.terrain;
        if (t != null && t != terr && t.fields().get("h") != null) build(t);
        if (wide == null) { flow(now, wall); return; }
        var past = PAST.poll();
        if (past != null) {
            advance(new WeatherState.Snapshot(0, 0, 1, past.g(), null, now), past.hours() * 3600);
            if (!PAST.isEmpty()) return;
            ArwenWeather.LOG.info("rivers and soil: through the hours slept, the last one took {} ms", (System.nanoTime() - now) / 1_000_000);
        }
        WeatherState.Snapshot sn = WeatherState.latest;
        boolean live = sn != null && now - sn.receivedNanos() < 30_000_000_000L;
        double sp = WeatherState.achieved, pace = Double.isFinite(sp) && sp > 0 ? Math.min(sp, 60) : 12;
        if (live) heard = true;
        if (live && sn != seen) {
            double dt = sn.modelSeconds() - lastT;
            lastT = sn.modelSeconds(); seen = sn;
            if (dt > 0) advance(sn, Math.min(dt, 6 * 3600));
        } else if (!live) { lastT = Double.NaN; seen = null; if (heard || now - bornAt > 300_000_000_000L) pend += wall * pace; if (pend >= 30) { advance(null, pend); pend = 0; } }
        // near the player the water moves on between snapshots
        double x = px, z = pz;
        if (x != x) return;
        if (nx0 == Integer.MIN_VALUE || Math.abs(x - nx0 - SPAN / 2.0) > MOVE || Math.abs(z - nz0 - SPAN / 2.0) > MOVE || near == null || stale && now - lastBuilt > 4_000_000_000L) aim(x, z);
        if (near == null) return;
        feed(false);
        flow(now, wall);
    }

    /** The water near the player, wall seconds on. */
    private static void flow(long now, double wall) {
        if (surge == null) return;
        for (int[] d; (d = DUG.poll()) != null; ) {                       // blocks washed away or put down
            int c = d[0] - nx0, r = d[1] - nz0; if (c < 0 || r < 0 || c >= SPAN || r >= SPAN) continue;
            blocks[r * SPAN + c] = (short) d[2]; int i = r / B * M + c / B, o = r / B * B * SPAN + c / B * B, y = Short.MAX_VALUE;
            for (int b = 0; b < B; b++) for (int a = 0; a < B; a++) { short v = blocks[o + b * SPAN + a]; if (v != NONE) y = Math.min(y, v); }
            float z = y - WorldScale.sea(); if (y != Short.MAX_VALUE) { surge.h[i] = Math.max(0, surge.h[i] - Math.max(0, z - Math.round(surge.z[i]))); surge.z[i] = z + bump(i); }
        }
        boolean fresh = false;
        for (Long k; (k = FRESH.poll()) != null; ) fresh |= seat((int) (k >> 32), (int) (long) k);
        if (now - tickAt < 1_000_000_000L) run(wall * SPEED, 0.2);
        if (fresh || now - lastPub > 250_000_000L) { lastPub = now; publish(); }
    }

    /**
     * Real ground for a chunk that has only just loaded: the water already running there over the model's terrain
     * comes to lie on it.
     */
    private static boolean seat(int cx, int cz) {
        short[] hs = HEIGHT.get(dev.mcweather.Keys.mix(key(cx, cz))); int c0 = cx * 16 - nx0, r0 = cz * 16 - nz0;
        if (hs == null || blocks == null || c0 < 0 || r0 < 0 || c0 + 16 > SPAN || r0 + 16 > SPAN || blocks[r0 * SPAN + c0] != NONE) return false;
        for (int j = 0; j < 256; j++) blocks[(r0 + (j >> 4)) * SPAN + c0 + (j & 15)] = hs[j];
        boolean wet = false;
        for (int r = 0; r < 16; r += B) for (int c = 0; c < 16; c += B) {
            int i = (r0 + r) / B * M + (c0 + c) / B; short y = Short.MAX_VALUE;
            for (int b = 0; b < B; b++) for (int a = 0; a < B; a++) y = (short) Math.min(y, hs[(r + b) * 16 + c + a]);
            surge.z[i] = y - WorldScale.sea() + bump(i); wet |= surge.h[i] > 0.03f;
        }
        return wet;
    }

    private static float[] relief;
    private static float bump(int i) { return relief == null ? 0 : relief[i]; }

    private static void run(double sec, double budget) {
        long t0 = System.nanoTime(); boolean fed = false; for (float f : src) if (f > 0) { fed = true; break; }
        for (int e = 0; sec > 1e-3; e++) { sec -= surge.step(sec, src, fed ? SOAK : 4 * SOAK); shore(); if ((e & 7) == 7 && System.nanoTime() - t0 > budget * 1e9) break; }
    }
    private static double laps(double d, int w) { return dev.mcweather.link.FloodMap.coarse() ? Math.min(d, wide.lake(w)) : d; }
    /** Where a lake reaches over the edge of the near net it stands there as high as it is, instead of running out. */
    private static void shore() {
        if (wide == null || wide.lakes == null || nWide == null || nWide.length != surge.h.length) return;
        for (int e = 0; e < 4 * (M - 1); e++) {
            int k = e / (M - 1), a = e % (M - 1), i = k == 0 ? a : k == 1 ? a * M + M - 1 : k == 2 ? (M - 1) * M + a + 1 : (a + 1) * M;
            if (nWide[i] < 0 || surge.sink[i]) continue;
            double d = laps(wide.lakes.levelAt(nWide[i]) / WorldScale.k - surge.z[i], nWide[i]); if (d > 0) surge.h[i] = (float) Math.min(d, 60);
        }
    }
    private static double pend;
    private static long lastBuilt;

    // Wide net
    private static void build(WeatherState.Grid t) {
        long t0 = System.nanoTime();
        Old o = wide != null ? keep() : old; old = null;
        int n = t.n(); float[] f = t.fields().get("h"), h = new float[n * n]; boolean[] sink = new boolean[n * n];
        for (int i = 0; i < n * n; i++) { h[i] = Float.isFinite(f[i]) ? f[i] : 0; sink[i] = h[i] < 0; }
        double cell = t.dx() * WorldScale.h;
        Net w = new Net(n, cell, h, sink, null, null, new int[]{(int) Math.round(t.x0() / t.dx()), (int) Math.round(t.z0() / t.dx())});
        int gn = n / GF; float[] steep = new float[gn * gn]; share = new float[gn * gn];
        for (int r = 0; r < gn; r++) for (int c = 0; c < gn; c++) {
            double g = 0; int k = 0;
            for (int b = 0; b < GF; b++) for (int a = 0; a < GF; a++) {
                int i = (r * GF + b) * n + c * GF + a, cc = i % n, rr = i / n;
                if (sink[i] || cc == 0 || rr == 0 || cc == n - 1 || rr == n - 1) continue;
                g += Math.hypot(h[i + 1] - h[i - 1], h[i + n] - h[i - n]) / (2 * cell); k++;
            }
            g = k == 0 ? 0 : g / k;
            steep[r * gn + c] = (float) Math.min(1, g / 0.35);
            double a = Math.max(0, Math.min(1, (g - 0.01) / 0.03)); share[r * gn + c] = (float) (1 - a * a * (3 - 2 * a));
        }
        float[] rate = null; WeatherState.Biomes bio = WeatherState.terrainBiomes;
        if (bio != null && bio.at().length == n * n) {
            rate = new float[gn * gn]; float[] of = new float[bio.names().length];
            for (int i = 0; i < of.length; i++) of[i] = (float) Math.max(1.5, dev.mcweather.link.FloodMap.ks(dev.mcweather.link.FloodMap.soil(bio.names()[i])) * 3.6e6);
            for (int r = 0; r < gn; r++) for (int c = 0; c < gn; c++) rate[r * gn + c] = of[Math.min(of.length - 1, bio.at()[(r * GF + 1) * n + c * GF + 1] & 255)];
        }
        Ground gr = new Ground(gn, steep, rate);
        if (o != null && Math.abs(o.dx - t.dx()) < 1e-6) {
            int dc = (int) Math.round((t.x0() - o.x0) / o.dx), dr = (int) Math.round((t.z0() - o.z0) / o.dx);
            for (int r = 0; r < n; r++) for (int c = 0; c < n; c++) { int a = c + dc, b = r + dr; if (a >= 0 && b >= 0 && a < o.n && b < o.n && !sink[r * n + c]) w.s[r * n + c] = o.s[b * o.n + a]; }
            for (int r = 0; r < gn; r++) for (int c = 0; c < gn; c++) {
                int a = Math.floorDiv(c * GF + 1 + dc, GF), b = Math.floorDiv(r * GF + 1 + dr, GF), i = r * gn + c, j = b * o.gn + a;
                if (a < 0 || b < 0 || a >= o.gn || b >= o.gn) continue;
                gr.w[i] = Math.min(1, o.w[j]); gr.run[i] = o.run[j]; gr.base[i] = o.base[j]; gr.debt[i] = o.debt[j];
            }
        }
        w.runs();
        terr = t; wide = w; ground = gr; wIn = new float[n * n]; wLoss = new float[n * n]; stale = true; near = null;
        if (o != null) advance(null, 1);
        ArwenWeather.LOG.info("rivers: drainage of {} x {} cells of {} m, {} hollows that can hold a lake, in {} ms", n, n, Math.round(cell), w.lakes.count(), (System.nanoTime() - t0) / 1_000_000);
    }

    /** Rain, melt, runoff and the wide streams, dt model seconds on. */
    private static void advance(WeatherState.Snapshot sn, double dt) {
        int n = wide.n, gn = ground.n; double dx = terr.dx(), cellA = Math.pow(dx * WorldScale.h, 2) / 3.6e6, str = dev.mcweather.link.FloodMap.strength;
        Arrays.fill(wLoss, (float) BED_LOSS);
        for (int r = 0; r < gn; r++) for (int c = 0; c < gn; c++) {
            int i = r * gn + c, mid = (r * GF + 1) * n + c * GF + 1;
            double x = terr.x0() + (c * GF + 1.5) * dx, z = terr.z0() + (r * GF + 1.5) * dx;
            WeatherState.Grid g = sn == null ? null : sn.at(x, z);
            double rain = 0, t = Double.NaN, snow = Double.NaN; boolean frozen = false;
            if (g != null) {
                float rn = g.sample("rain", x, z), t2 = g.sample("t2", x, z), el = g.sample("elev", x, z), sm = g.sample("snowm", x, z), ts = g.sample("tsk", x, z);
                t = t2 - 273.15 - 0.0065 * (el == el ? Math.max(-600, Math.min(600, wide.h[mid] - el)) : 0);
                rain = rn == rn ? Math.max(0, rn - Hail.at(sn, x, z).rate()) : 0;
                if (t < 0) rain = 0;
                snow = sm == sm ? sm * 2.5 : Double.NaN; frozen = ts == ts && ts < -1;
            }
            double q = ground.step(i, dt, (rain * str + HailMap.meltMmH(x, z)) * (1 - share[i]), t == t ? t : 0, snow, frozen) * cellA;
            for (int b = 0; b < GF; b++) for (int a = 0; a < GF; a++) wIn[(r * GF + b) * n + c * GF + a] = wide.sink[(r * GF + b) * n + c * GF + a] ? 0 : (float) q;
        }
        for (double left = dt; left > 0; ) { double d = Math.min(60, left); wide.step(d, wIn, wLoss); left -= d; }
    }

    /** 1: rain here ponds (FloodMap's); 0: it runs off (the rivers'). Any thread. */
    public static double pondShare(double x, double z) {
        WeatherState.Grid t = terr; float[] s = share; Ground g = ground;
        if (t == null || s == null || g == null || s.length != g.n * g.n) return 1;
        int c = (int) Math.floor((x - t.x0()) / t.dx() / GF), r = (int) Math.floor((z - t.z0()) / t.dx() / GF);
        return c < 0 || r < 0 || c >= g.n || r >= g.n ? 1 : s[r * g.n + c];
    }

    /** What runs through each cell of the near water (m3/s), added up across the stream; worked out when a map asks. */
    private static volatile Passing passing;
    private record Passing(View of, Net wide, float[] q, Set<Integer> shown) {}
    private static Passing passing(View v, WeatherState.Grid t, Net w) {
        Passing p = passing; if (p != null && p.of == v && p.wide == w) return p;
        synchronized (Passing.class) {
            p = passing; if (p != null && p.of == v && p.wide == w) return p;
            float[] q = new float[M * M];
            for (int i = 0; i < q.length; i++) {
                double sp = Math.hypot(v.vx[i], v.vz[i]); if (v.deep[i] <= 0 || sp < 0.02) continue;
                double nx = v.vx[i] / sp, nz = v.vz[i] / sp, sum = v.deep[i] * sp;
                for (int side = -1; side <= 1; side += 2) for (int e = 1; e < 60; e++) {
                    int c = (int) Math.round(i % M - side * nz * e), r = (int) Math.round(i / M + side * nx * e); if (c < 0 || r < 0 || c >= M || r >= M) break;
                    int j = r * M + c; double a = v.vx[j] * nx + v.vz[j] * nz; if (v.deep[j] <= 0 || a <= 0) break;
                    sum += v.deep[j] * a;
                }
                q[i] = (float) (sum * B);
            }
            // towards the edge the water has not come in yet (LEAD): there the wide streams go on being drawn until
            // the near water takes over
            Set<Integer> on = new HashSet<>(); double d = t.dx(); int reach = (int) Math.ceil(3 * d / B);
            for (int r = (int) Math.floor((v.z0 - t.z0()) / d); r <= (v.z0 + SPAN - t.z0()) / d; r++) for (int c = (int) Math.floor((v.x0 - t.x0()) / d); c <= (v.x0 + SPAN - t.x0()) / d; c++) {
                if (c < 0 || r < 0 || c >= w.n || r >= w.n || w.q[r * w.n + c] < 0.3f) continue;
                int mc = (int) ((t.x0() + (c + 0.5) * d - v.x0) / B), mr = (int) ((t.z0() + (r + 0.5) * d - v.z0) / B); if (rim(mc, mr) > LEAD * 1.5) continue;
                boolean near = false;
                for (int b = Math.max(0, mr - reach); b <= Math.min(M - 1, mr + reach) && !near; b++) for (int a = Math.max(0, mc - reach); a <= Math.min(M - 1, mc + reach); a++) if (q[b * M + a] > 0.3f * w.q[r * w.n + c]) { near = true; break; }
                if (!near) on.add(r * w.n + c);
            }
            return passing = new Passing(v, w, q, on);
        }
    }

    /**
     * Streamflow (m3/s) in a square of `side` blocks around a place, for the map: the water as it runs in the world
     * near the player, the wide net beyond; NaN outside.
     */
    public static float flow(double x, double z, double side) {
        WeatherState.Grid t = terr; Net w = wide; View v = view;
        if (t != null && w != null && t.n() == w.n && v != null && v.at(x, z) >= 0) {
            Passing p = passing(v, t, w); float best = 0;
            int c0 = Math.max(0, (int) Math.floor((x - side / 2 - v.x0) / B)), c1 = Math.min(M - 1, Math.max(c0, (int) Math.ceil((x + side / 2 - v.x0) / B) - 1));
            int r0 = Math.max(0, (int) Math.floor((z - side / 2 - v.z0) / B)), r1 = Math.min(M - 1, Math.max(r0, (int) Math.ceil((z + side / 2 - v.z0) / B) - 1));
            for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) best = Math.max(best, p.q[r * M + c]);
            if (best >= 0.3f) return best;
            int c = (int) Math.floor((x - t.x0()) / t.dx()), r = (int) Math.floor((z - t.z0()) / t.dx());
            if (c < 0 || r < 0 || c >= w.n || r >= w.n || !p.shown.contains(r * w.n + c)) return best;
        }
        if (t == null || w == null || t.n() != w.n) return Float.NaN;
        int c = (int) Math.floor((x - t.x0()) / t.dx()), r = (int) Math.floor((z - t.z0()) / t.dx());
        return c < 0 || r < 0 || c >= w.n || r >= w.n ? Float.NaN : w.area[r * w.n + c] < 0.3f ? 0 : w.q[r * w.n + c];
    }

    /**
     * Deepest flood water (m) in a square of `side` blocks around a place, for the map: the water as it lies in the
     * world near the player, the running streams beyond, and the ponds. Any thread.
     */
    public static float floodDepth(double x, double z, double side) {
        double lv = dev.mcweather.link.FloodMap.viewLevel(x, z), st = dev.mcweather.link.FloodMap.standing(x, z); float best = 0;
        if (dev.mcweather.link.FloodMap.coarse()) { lv = Double.NaN; best = (float) st; }                              // its real metres, not those between blocks
            // a pond's level: under water is only what lies below it, not its whole wide cell
        View v = view; boolean near = v != null && v.at(x, z) >= 0;
        if (near) {
            int c0 = Math.max(0, (int) Math.floor((x - side / 2 - v.x0) / B)), c1 = Math.min(M - 1, Math.max(c0, (int) Math.ceil((x + side / 2 - v.x0) / B) - 1));
            int r0 = Math.max(0, (int) Math.floor((z - side / 2 - v.z0) / B)), r1 = Math.min(M - 1, Math.max(r0, (int) Math.ceil((z + side / 2 - v.z0) / B) - 1));
            for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) {
                best = Math.max(best, v.deep[r * M + c]);
                if (lv == lv) { short b = v.base[r * B * SPAN + c * B]; if (b != NONE) best = Math.max(best, (float) (lv - b)); }
            }
            return best;
        }
        WeatherState.Grid t = terr; Net w = wide;
        if (t == null || w == null || t.n() != w.n) return best;
        if (lv == lv) { double g = lie(x, z); if (g == g) best = Math.max(0, (float) (lv - WorldScale.sea() - g / WorldScale.k)); }
        int c = (int) Math.floor((x - t.x0()) / t.dx()), r = (int) Math.floor((z - t.z0()) / t.dx());
        if (c < 0 || r < 0 || c >= w.n || r >= w.n) return best;
        best = Math.max(best, (float) w.lake(r * w.n + c));
        if (w.q[r * w.n + c] <= HEAD) return best;
        return Math.max(best, (float) w.depth(r * w.n + c));
    }

    /**
     * Fastest flood water (m/s) in a square of `side` blocks around a place, for the map: as it runs in the world
     * near the player, the streams of the wide net beyond.
     */
    public static float floodSpeed(double x, double z, double side) {
        View v = view;
        if (v != null && v.at(x, z) >= 0) {
            int c0 = Math.max(0, (int) Math.floor((x - side / 2 - v.x0) / B)), c1 = Math.min(M - 1, Math.max(c0, (int) Math.ceil((x + side / 2 - v.x0) / B) - 1));
            int r0 = Math.max(0, (int) Math.floor((z - side / 2 - v.z0) / B)), r1 = Math.min(M - 1, Math.max(r0, (int) Math.ceil((z + side / 2 - v.z0) / B) - 1));
            float best = 0;
            for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) { int i = r * M + c; if (v.deep[i] > 0.05f) best = Math.max(best, v.sx[i] * v.sx[i] + v.sz[i] * v.sz[i]); }
            return (float) Math.sqrt(best);
        }
        WeatherState.Grid t = terr; Net w = wide;
        if (t == null || w == null || t.n() != w.n) return 0;
        int c = (int) Math.floor((x - t.x0()) / t.dx()), r = (int) Math.floor((z - t.z0()) / t.dx());
        if (c < 0 || r < 0 || c >= w.n || r >= w.n || w.q[r * w.n + c] <= HEAD) return 0;
        return (float) w.speed(r * w.n + c);
    }

    // Near net
    private static int wideAt(double x, double z) {
        int c = (int) Math.floor((x - terr.x0()) / terr.dx()), r = (int) Math.floor((z - terr.z0()) / terr.dx());
        return c < 0 || r < 0 || c >= wide.n || r >= wide.n ? -1 : r * wide.n + c;
    }
    private static boolean inside(int w, int x0, int z0) {
        double x = terr.x0() + (w % wide.n + 0.5) * terr.dx(), z = terr.z0() + (w / wide.n + 0.5) * terr.dx();
        return x >= x0 && z >= z0 && x < x0 + SPAN && z < z0 + SPAN;
    }

    private static final int LEAD = 32;                                   // cells between the edge and where a wide stream is let in
    /** Cells to the nearest edge of the near net. */
    private static double rim(double c, double r) { return Math.min(Math.min(c, r), Math.min(M - 1 - c, M - 1 - r)); }

    private static void aim(double x, double z) {
        int x0 = nx0, z0 = nz0;
        if (nx0 == Integer.MIN_VALUE || Math.abs(x - nx0 - SPAN / 2.0) > MOVE || Math.abs(z - nz0 - SPAN / 2.0) > MOVE) {
            x0 = Math.floorDiv((int) Math.floor(x) - SPAN / 2 + 8, 16) * 16; z0 = Math.floorDiv((int) Math.floor(z) - SPAN / 2 + 8, 16) * 16;
        }
        stale = false; lastBuilt = System.nanoTime();
        int m = M * M; float[] h = new float[m]; boolean[] sink = new boolean[m]; int[] wd = new int[m];
        double k = WorldScale.k; int sea = WorldScale.sea();
        // where no chunk is loaded the model's terrain stands in, shifted to meet the real ground: a step there would
        // dam the streams
        int C = SPAN / 16; float[] off = new float[C * C]; boolean[] real = new boolean[C * C];
        for (int r = 0; r < C; r++) for (int c = 0; c < C; c++) {
            short[] hs = HEIGHT.get(dev.mcweather.Keys.mix(key((x0 >> 4) + c, (z0 >> 4) + r))); if (hs == null) continue;
            double d = 0; for (int j = 34; j < 256; j += 5) d += hs[j] - sea - lie(x0 + c * 16 + (j & 15) + 0.5, z0 + r * 16 + (j >> 4) + 0.5) / k;
            real[r * C + c] = d == d; if (d == d) off[r * C + c] = (float) (d / 45);
        }
        for (int e = 0; e < 40; e++) for (int r = 0; r < C; r++) for (int c = 0; c < C; c++) {
            if (real[r * C + c]) continue;
            float a = 0; for (int b = 0; b < 4; b++) a += off[Math.max(0, Math.min(C - 1, r + (b == 0 ? 1 : b == 1 ? -1 : 0))) * C + Math.max(0, Math.min(C - 1, c + (b == 2 ? 1 : b == 3 ? -1 : 0)))];
            off[r * C + c] = a * 0.25f * 0.98f;
        }
        short[] bl = new short[SPAN * SPAN]; Arrays.fill(bl, NONE); float[] zz = new float[m], swell = new float[m];
        for (int r = 0; r < M; r++) for (int c = 0; c < M; c++) {
            int i = r * M + c, bx = x0 + c * B, bz = z0 + r * B;
            short[] hs = HEIGHT.get(dev.mcweather.Keys.mix(key(bx >> 4, bz >> 4)));
            wd[i] = wideAt(bx + 1, bz + 1);
            double y;
            int ob = r * B * SPAN + c * B, oa = bx - nx0, oc = bz - nz0; boolean kept = false;
            if (hs == null && surge != null && nx0 != Integer.MIN_VALUE && oa >= 0 && oc >= 0 && oa < SPAN && oc < SPAN && blocks[oc * SPAN + oa] != NONE) {
                int q = oc * SPAN + oa; bl[ob] = blocks[q]; bl[ob + 1] = blocks[q + 1]; bl[ob + SPAN] = blocks[q + SPAN]; bl[ob + SPAN + 1] = blocks[q + SPAN + 1]; kept = true;
            }
            if (kept) {
                y = Short.MAX_VALUE; for (int q : new int[]{ob, ob + 1, ob + SPAN, ob + SPAN + 1}) if (bl[q] != NONE) y = Math.min(y, bl[q]);
            } else if (hs != null) {
                int j = (bz & 15) * 16 + (bx & 15), o = r * B * SPAN + c * B;
                bl[o] = hs[j]; bl[o + 1] = hs[j + 1]; bl[o + SPAN] = hs[j + 16]; bl[o + SPAN + 1] = hs[j + 17];
                y = Math.min(Math.min(hs[j], hs[j + 1]), Math.min(hs[j + 16], hs[j + 17]));
            } else {
                double fx = (bx + 1 - x0) / 16.0 - 0.5, fz = (bz + 1 - z0) / 16.0 - 0.5; int a = Math.max(0, Math.min(C - 2, (int) Math.floor(fx))), b = Math.max(0, Math.min(C - 2, (int) Math.floor(fz)));
                fx = Math.max(0, Math.min(1, fx - a)); fz = Math.max(0, Math.min(1, fz - b));
                y = sea + lie(bx + 1, bz + 1) / k + (1 - fz) * ((1 - fx) * off[b * C + a] + fx * off[b * C + a + 1]) + fz * ((1 - fx) * off[b * C + C + a] + fx * off[b * C + C + a + 1]);
            }
            if (!(y == y)) y = sea;
            zz[i] = Math.round(y) - sea;
            // a gentle swell lets the streams wind
            swell[i] = (float) (0.16 * (wave(bx / 11.0, bz / 11.0) - 0.5) + 0.24 * (wave(bx / 29.0 + 5, bz / 29.0 + 3) - 0.5)); sink[i] = y <= sea;
        }
        float[] rel = Surge.relief(zz, M, swell, 3);
        for (int i = 0; i < m; i++) { if (sink[i]) rel[i] = 0; zz[i] += rel[i]; h[i] = (float) (zz[i] * k); }
        // the wide streams that come in over the edge, each at the lowest ground of the cell it enters
        float[] areaIn = new float[m]; List<int[]> gs = new ArrayList<>(); Map<Integer, Integer> least = new HashMap<>();
        for (int i = 0; i < m; i++) if (wd[i] >= 0 && rim(i % M, i / M) >= LEAD / 4) { Integer j = least.get(wd[i]); if (j == null || h[i] < h[j]) least.put(wd[i], i); }
        for (int w : least.keySet()) {
            if (!inside(w, x0, z0)) continue;
            for (int b = -1; b <= 1; b++) for (int a = -1; a <= 1; a++) {
                int c = w % wide.n + a, r = w / wide.n + b;
                if (c < 0 || r < 0 || c >= wide.n || r >= wide.n) continue;
                int u = r * wide.n + c;
                if (wide.to[u] != w || inside(u, x0, z0)) continue;
                int at = -1; double deep = -1;
                for (int e = 0, v = w; e < 12 && v >= 0 && inside(v, x0, z0) && deep < LEAD; e++, v = wide.to[v]) {
                    double dv = rim((terr.x0() + (v % wide.n + 0.5) * terr.dx() - x0) / B, (terr.z0() + (v / wide.n + 0.5) * terr.dx() - z0) / B);
                    if (dv > deep && least.containsKey(v)) { deep = dv; at = v; }
                }
                if (at < 0) continue;
                int j = least.get(at); gs.add(new int[]{u, j}); areaIn[j] += wide.area[u];
            }
        }
        Surge o = surge, g = new Surge(M, B, zz, sink); int ox = nx0, oz = nz0; float[] was = src; int carried = 0, pc = pourCell; pourCell = -1;
        near = new Net(M, B * WorldScale.h, h, sink, areaIn); surge = g; nx0 = x0; nz0 = z0; nWide = wd; relief = rel; gates = gs.toArray(new int[0][]); blocks = bl;
        nIn = new float[m]; src = new float[m];
        if (o != null && ox != Integer.MIN_VALUE) for (int r = 0; r < M; r++) for (int c = 0; c < M; c++) {
            int i = r * M + c, a = c + (x0 - ox) / B, b = r + (z0 - oz) / B, j = b * M + a; if (a < 0 || b < 0 || a >= M || b >= M) continue;
            carried++; if (j == pc) pourCell = i;
            if (o.h[j] <= 0 || sink[i]) continue;
            g.h[i] = Math.max(0, o.h[j] - Math.max(0, Math.round(zz[i]) - Math.round(o.z[j]))); g.qx[i] = o.qx[j]; g.qz[i] = o.qz[j]; g.calm[i] = Math.max(1e-6f, Math.min(o.calm[j], g.h[i]));
        }
        feed(true);
        if (carried >= m) { g.wake(); return; }
        boolean[] mine = new boolean[m];
        if (carried > 0) for (int r = 0; r < M; r++) for (int c = 0; c < M; c++) { int a = c + (x0 - ox) / B, b = r + (z0 - oz) / B; mine[r * M + c] = a >= 0 && b >= 0 && a < M && b < M; }
        for (int i = 0; i < m; i++) if (!mine[i] && !sink[i] && wd[i] >= 0) { double e = laps(wide.lakes.levelAt(wd[i]) / k - zz[i], wd[i]); if (e > g.h[i]) g.h[i] = (float) Math.min(e, 60); }
        for (int i = 0; i < m; i++) {
            double q = gathered[i]; if (mine[i] || q < HEAD || sink[i]) continue;
            double w = Math.min(60, Math.max(B, Net.across(q))), d = Math.min(12, Math.pow(q * Surge.MAN / (w * Math.sqrt(near.slope[i])), 0.6)); int half = (int) (w / 2 / B), c = i % M, r = i / M;
            for (int b = Math.max(0, r - half); b <= Math.min(M - 1, r + half); b++) for (int a = Math.max(0, c - half); a <= Math.min(M - 1, c + half); a++) {
                int j = b * M + a; if (mine[j] || sink[j]) continue;
                float e = (float) (zz[i] + d - zz[j]); if (e > g.h[j] && e < 14) g.h[j] = e;
            }
        }
        g.wake();
        if (carried < m / 2) { run(240, 2.5); return; }
        float[] ph = g.h.clone(), pa = g.qx.clone(), pb = g.qz.clone();
        run(WARM, 0.4);
        for (int i = 0; i < m; i++) if (mine[i]) { g.h[i] = ph[i]; g.qx[i] = pa[i]; g.qz[i] = pb[i]; }
        g.wake();
    }

    /** The lie of the land where no chunk is loaded (m above the sea). */
    private static double lie(double x, double z) { double g = dev.mcweather.link.FloodMap.ground(x, z); return g == g ? g : terr.sample("h", x, z); }

    /** Smooth value noise 0..1. */
    private static double wave(double x, double z) {
        int i = (int) Math.floor(x), j = (int) Math.floor(z); double a = x - i, b = z - j; a = a * a * (3 - 2 * a); b = b * b * (3 - 2 * b);
        return (1 - b) * ((1 - a) * rnd(i, j) + a * rnd(i + 1, j)) + b * ((1 - a) * rnd(i, j + 1) + a * rnd(i + 1, j + 1));
    }
    private static double rnd(int i, int j) { int h = i * 374761393 + j * 668265263; h = (h ^ h >>> 13) * 1274126177; return ((h ^ h >>> 16) & 0xffff) / 65535.0; }

    private static final Jam JAM = new Jam();
    private static long fedAt;
    private static void feed(boolean old) {
        long now = System.nanoTime(); double dt = old || now - tickAt > 1_000_000_000L ? 0 : Math.min(1, (now - fedAt) / 1e9) * SPEED; fedAt = now;
        double a = Math.pow(B / terr.dx(), 2);
        for (int i = 0; i < nIn.length; i++) nIn[i] = nWide[i] < 0 ? 0 : (float) (wIn[nWide[i]] * a);
        for (int[] g : gates) nIn[g[1]] += wide.q[g[0]];
        // gathered down the slopes; where enough has come together a stream begins, and further down it takes in what
        // joins it
        float[] acc = new float[nIn.length], up = new float[nIn.length];
        for (int o = near.order.length - 1; o >= 0; o--) {
            int i = near.order[o]; acc[i] += nIn[i]; boolean on = acc[i] >= HEAD && !near.sink[i];
            src[i] = on ? Math.max(0, acc[i] - up[i]) : 0;
            int j = near.to[i]; if (j >= 0) { acc[j] += acc[i]; if (on) up[j] += acc[i]; }
        }
        gathered = acc;
        for (int i = 0; i < src.length; i++) if (src[i] >= 1) src[i] = JAM.pass(key(nx0 + i % M * B, nz0 + i / M * B), src[i], old, dt);
        JAM.end(dt);
        if (pourCell >= 0) { if (now > pourEnd) pourCell = -1; else src[pourCell] += (float) (pourQ * (1 + 2 * Math.exp((pourFrom - now) / 6e9))); }
        Surge.spread(src, near.sink, surge.z, M);
    }

    private static Skim skim; private static int skimX, skimZ;
    private static void publish() {
        int m = M * M, sea = WorldScale.sea(); View p = view; Surge g = surge; short[] top = new short[SPAN * SPAN], bl = blocks; boolean[] full = new boolean[SPAN * SPAN]; Arrays.fill(top, NONE);
        float[] vx = new float[m], vz = new float[m], deep = new float[m], front = new float[m]; int[] fierce = new int[256]; int nf = 0; Set<Long> wet = new HashSet<>();
        if (skim == null || skimX != nx0 || skimZ != nz0) { skim = new Skim(M); skimX = nx0; skimZ = nz0; skim.run(g, 24); } else skim.run(g, 2);
        float[] ux = new float[m], uz = new float[m];
        int sx = p == null ? 0 : nx0 - p.x0, sz = p == null ? 0 : nz0 - p.z0;
        for (int i = 0; i < m; i++) {
            float d = g.h[i]; if (d < 0.03f || g.sink[i]) continue;
            int c = i % M * B, r = i / M * B, o0 = r * SPAN + c, pc = c + sx, pr = r + sz; boolean in = p != null && pc >= 0 && pr >= 0 && pc < SPAN && pr < SPAN;
            boolean was = in && p.deep[pr / B * M + pc / B] > 0; vx[i] = g.vx(i); vz[i] = g.vz(i); double v = Math.hypot(vx[i], vz[i]);
            if (!was && d < 0.07f && d * v < 0.05) { vx[i] = vz[i] = 0; continue; }
            deep[i] = d; front[i] = g.front(i); ux[i] = skim.vx[i]; uz[i] = skim.vz[i]; int gz = Math.round(g.z[i]); float rl = g.z[i] - gz;
            int e = Math.round((gz + sea + d + rl * Math.min(1, d)) * 8);
            if (d * v > 0.5) { if (nf == fierce.length) fierce = Arrays.copyOf(fierce, nf * 2); fierce[nf++] = o0; }
            for (int b = 0; b < B; b++) for (int a = 0; a < B; a++) {
                int o = o0 + b * SPAN + a; if (bl[o] == NONE) continue;
                int t = Math.max(e, (Math.round(g.z[i]) + sea) * 8 + 1);
                // running water drapes over a step inside the cell; only a sill or a wall stands dry
                if (t <= bl[o] * 8) { if (v < 0.25 || bl[o] * 8 - t > 9) continue; t = bl[o] * 8 + Math.max(1, Math.min(4, Math.round(d * 5))); }
                if (in && t < bl[o] * 8 + 8 || in && d > 1) { short q = p.top[(pr + b) * SPAN + pc + a]; if (q != NONE && Math.abs(q - t) <= 1 && q > bl[o] * 8) t = q; }
                top[o] = (short) t; if ((o & 15) == 0 || a == 0) wet.add(key(nx0 + c + a >> 4, nz0 + r + b >> 4));
            }
        }
        // and it falls down the front of a step in full height
        for (long w : wet) {
            int c0 = (int) (w >> 32) * 16 - nx0, r0 = (int) w * 16 - nz0;
            for (int j = 0; j < 256; j++) {
                int c = c0 + (j & 15), r = r0 + (j >> 4), o = r * SPAN + c, i = r / B * M + c / B; if (c < 1 || r < 1 || c >= SPAN - 1 || r >= SPAN - 1 || top[o] == NONE || top[o] - bl[o] * 8 >= 8 || Math.abs(vx[i]) + Math.abs(vz[i]) < 0.5f) continue;
                int foot = Math.floorDiv(top[o] - 1, 8) * 8 + 8;
                for (int k = 0; k < 4; k++) { short u = top[k == 0 ? o + 1 : k == 1 ? o - 1 : k == 2 ? o + SPAN : o - SPAN]; if (u != NONE && u > foot && u - foot <= 12) { full[o] = true; break; } }
            }
        }
        for (int o = 0; o < top.length; o++) if (full[o]) top[o] = (short) (Math.floorDiv(top[o] - 1, 8) * 8 + 8);
        for (int o = 0; o < top.length; o++) {
            int c = o % SPAN + sx, r = o / SPAN + sz; short q = p == null || c < 0 || r < 0 || c >= SPAN || r >= SPAN ? NONE : p.top[r * SPAN + c];
            if (q != top[o]) CHANGED.add(key(nx0 + o % SPAN >> 4, nz0 + o / SPAN >> 4));
        }
        for (long c : wetChunks) if (!wet.contains(c)) CHANGED.add(c);
        wetChunks = wet; view = new View(nx0, nz0, top, bl.clone(), vx, vz, deep, front, ux, uz, Arrays.copyOf(fierce, nf));
    }

    // Server thread
    public interface Heights { /** first free y above ground and natural water at a loaded column, without our water */ int base(int x, int z); }

    /** Reads the ground of the loaded chunks around the player in turn, a few per tick. */
    public static void tick(MinecraftServer s, ServerPlayer p, java.util.function.BiFunction<Integer, Integer, short[]> bases) {
        tickAt = System.nanoTime();
        if (p == null) return;
        px = p.getX(); pz = p.getZ();
        int cx = p.chunkPosition().x, cz = p.chunkPosition().z, R = SPAN / 32 + 1, w = 2 * R + 1;
        for (int e = 0; e < 24 && !LOADED.isEmpty(); e++) {
            long k = LOADED.poll(); int x = (int) (k >> 32), z = (int) k; short[] b = Math.abs(x - cx) > R || Math.abs(z - cz) > R ? null : bases.apply(x, z);
            if (b == null) continue;
            HEIGHT.put(dev.mcweather.Keys.mix(k), b.clone()); heightsNew++; FRESH.add(k);
        }
        for (int e = 0, looked = 0; e < 6 && looked < 60; looked++) {
            int i = scan++ % (w * w); int x = cx - R + i % w, z = cz - R + i / w; long k = key(x, z);
            if (i == 0) { if (heightsNew > 0) stale = true; heightsNew = 0; if (HEIGHT.size() > 6000) HEIGHT.keySet().removeIf(mq -> { long q = dev.mcweather.Keys.plain(mq); return Math.abs((int) (q >> 32) - cx) > 40 || Math.abs((int) (long) q - cz) > 40; }); }
            short[] b = bases.apply(x, z);
            if (b == null) continue;
            e++;
            short[] h = b.clone();
            short[] was = HEIGHT.put(dev.mcweather.Keys.mix(k), h);
            if (was == null || !Arrays.equals(was, h)) heightsNew++;
        }
        Torrent.tick(s.overworld(), view);
    }

    /** A chunk of the overworld has loaded. Server thread. */
    public static void loaded(int cx, int cz) { if (running && HEIGHT.get(dev.mcweather.Keys.mix(key(cx, cz))) == null) LOADED.add(key(cx, cz)); }

    /** Water surface in block y (eighths), NaN where there is none. Any thread. */
    public static double levelAt(double x, double z) { View v = view; int i = v == null ? -1 : v.at(x, z); return i < 0 || v.top[i] == NONE ? Double.NaN : v.top[i] / 8.0; }
    public static Set<Long> wetChunks() { return wetChunks; }
    public static boolean wet(int cx, int cz) { return wetChunks.contains(key(cx, cz)); }
    /** Whether the state of the water in this chunk is known: until it is, what lies there from last time stays. */
    public static boolean known(int cx, int cz) {
        if (!dev.mcweather.link.FloodMap.enabled) return true;
        View v = view; if (v == null) return surge == null && System.nanoTime() - bornAt > 600_000_000_000L;
        int x = cx * 16 - v.x0, z = cz * 16 - v.z0; return x >= 0 && z >= 0 && x < SPAN && z < SPAN;
    }
    /** Whether the water here is ours, so that the game's own fluid rules leave it alone. */
    public static boolean holds(int x, int y, int z) {
        View v = view; if (v == null) return false;
        for (int d = 0; d < 5; d++) { int i = v.at(x + (d == 1 ? 1 : d == 2 ? -1 : 0), z + (d == 3 ? 1 : d == 4 ? -1 : 0)); if (i >= 0 && v.top[i] != NONE && y <= v.top[i] / 8 + 24 && y >= v.base[i] - 4) return true; }
        return false;
    }

    /**
     * The current at a place, or null: surface (block y), depth (m), velocity (m/s), front 0..1: the first wave, full
     * of trunks and stones, velocity at the surface.
     */
    public record Flow(double surface, double depth, double vx, double vz, double front, double sx, double sz) { /** at the surface */ public double top() { return Math.hypot(sx, sz); } public double speed() { return Math.hypot(vx, vz); } public double hazard() { return depth * speed() * (1 + 0.8 * front); } }
    public static Flow flowAt(double x, double z) {
        View v = view; int i = v == null ? -1 : v.at(x, z); if (i < 0 || v.top[i] == NONE) return null;
        int c = v.cell(i); return new Flow(v.top[i] / 8.0, v.deep[c], v.vx[c], v.vz[c], v.front[c], v.sx[c], v.sz[c]);
    }

    /** Ground (block y) near the player, NaN where it is not known. Any thread. */
    public static float groundAt(double x, double z) { View v = view; int i = v == null ? -1 : v.at(x, z); return i < 0 || v.base[i] == NONE ? Float.NaN : v.base[i]; }

    /** Whether the water near the player is worked out here. Any thread. */
    public static boolean covers(double x, double z) { View v = view; return v != null && v.at(x, z) >= 0; }

    /** The sound of the water around a place. Any thread. */
    public static Hear.Sound hear(double x, double y, double z) {
        View v = view; return v == null ? Hear.NONE : Hear.at(x, y, z, v.x0, v.z0, M, B, v.deep, v.vx, v.vz, v.top, NONE);
    }

    /** The ground of a column has changed (washed away). Server thread. */
    public static void dugAt(int x, int z, int base) { DUG.add(new int[]{x, z, base}); short[] h = HEIGHT.get(dev.mcweather.Keys.mix(key(x >> 4, z >> 4))); if (h != null) h[(z & 15) * 16 + (x & 15)] = (short) base; }

    // Commands
    public static String status() {
        synchronized (LOCK) {
            if (wide == null) return "rivers: no terrain from the weather model yet";
            float best = 0; int bi = 0, run = 0;
            for (int i = 0; i < wide.q.length; i++) { if (wide.q[i] > HEAD) run++; if (wide.q[i] > best) { best = wide.q[i]; bi = i; } }
            double nb = 0, nd = 0, nv = 0; int ni = -1, nw = 0; if (surge != null) for (int i = 0; i < M * M; i++) { double d = surge.h[i]; if (d < 0.07) continue; nw++; double v = Math.hypot(surge.vx(i), surge.vz(i)); if (d * v > nb) { nb = d * v; nd = d; nv = v; ni = i; } }
            return String.format(Locale.ROOT, "rivers: %d stream cells running, largest %.0f m3/s at %d %d; around you %d m2 under water, fiercest %.1f m deep at %.1f m/s%s, %d chunks with water", run, best,
                    Math.round(terr.x0() + (bi % wide.n + 0.5) * terr.dx()), Math.round(terr.z0() + (bi / wide.n + 0.5) * terr.dx()), nw * B * B, nd, nv,
                    ni < 0 ? "" : " at " + (nx0 + ni % M * B) + " " + (nz0 + ni / M * B), wetChunks.size());
        }
    }

    /** mm of rain fallen at once within radius blocks, on the ground that runs off. */
    public static void inject(double x, double z, double radius, double mm) {
        synchronized (LOCK) {
            if (ground == null) return;
            for (int i = 0; i < ground.n * ground.n; i++) {
                double gx = terr.x0() + (i % ground.n * GF + 1.5) * terr.dx(), gz = terr.z0() + (i / ground.n * GF + 1.5) * terr.dx();
                if (Math.hypot(gx - x, gz - z) <= radius + terr.dx() * GF / 2) ground.run[i] += (float) (mm * (1 - share[i]));
            }
            if (seen != null) advance(null, 1);
        }
    }

    /**
     * Pours q m3/s for some seconds into the largest valley near x z, about 150 blocks upstream. Returns where, or
     * null.
     */
    public static int[] pour(double x, double z, double q, double seconds) {
        synchronized (LOCK) {
            if (near == null || surge == null) return null;
            int cc = (int) Math.floor(x - nx0) / B, cr = (int) Math.floor(z - nz0) / B, best = -1;
            for (int r = Math.max(1, cr - 32); r < Math.min(M - 1, cr + 32); r++) for (int c = Math.max(1, cc - 32); c < Math.min(M - 1, cc + 32); c++) { int i = r * M + c; if (!near.sink[i] && (best < 0 || near.area[i] > near.area[best])) best = i; }
            if (best < 0) return null;
            int i = best;
            while (Math.hypot(i % M - best % M, i / M - best / M) < 75) {
                int u = -1;
                for (int d = 0; d < 8; d++) { int c = i % M + Net.DC[d], r = i / M + Net.DR[d]; if (c < 0 || r < 0 || c >= M || r >= M) continue; int j = r * M + c; if (near.to[j] == i && (u < 0 || near.area[j] > near.area[u])) u = j; }
                if (u < 0) break; i = u;
            }
            pourCell = i; pourQ = q; pourFrom = System.nanoTime(); pourEnd = pourFrom + (long) (seconds * 1e9);
            return new int[]{nx0 + i % M * B, nz0 + i / M * B};
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            if (wide != null) { Arrays.fill(wide.lakes.level, Double.NaN); Arrays.fill(wide.s, 0); Arrays.fill(wide.q, 0); Arrays.fill(ground.run, 0); Arrays.fill(ground.base, 0); Arrays.fill(wIn, 0); }
            JAM.clear(); pourCell = -1; if (surge != null) { for (float[] a : new float[][]{surge.h, surge.qx, surge.qz, src}) Arrays.fill(a, 0); surge.wake(); publish(); }
        }
    }
}
