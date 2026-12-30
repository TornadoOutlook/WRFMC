package dev.mcweather.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Floods from heavy rain. A routing grid of coarse cells (about 300 m; 128 x 128 cells around the player) carries
 * surface water with the local-inertial shallow-water equations (Bates et al. 2010). Each cell keeps a hypsometric
 * table of 16 ground heights, so water gathers in its low part first (stage from volume, exact for the samples).
 */
public final class FloodMap {
    private FloodMap() {}

    public static volatile boolean enabled = true;
    /** Fast water breaks what is built. */
    public static volatile boolean wreck = true;
    public static volatile float strength = 1f;

    static final int N = 128, SUB = 4, K = SUB * SUB, BLK = 16;         // window cells; sub-samples; terrain block (cells)
    static final double G = 9.81, MAN = 0.05, C_REC = 2 * Math.sqrt(0.3) / 86400.0, W0 = 0.3;
    static final double MIN_WET = 0.05;                                   // m: a cell counts as flooded
    static final int MAX_LAYERS = 15, BUDGET = 2048, CHUNKS_PER_TICK = 6;

    // Grid geometry
    private static int size = 64, sea = 63;
    private static double DX = 320, A = DX * DX, kV = 5;

    // Simulation state, under LOCK
    private static final Object LOCK = new Object();
    private static final Map<Long, float[]> STORE = new HashMap<>();      // cells outside the window: V, W, clock
    record Terr(float[] zs, float[] cum, float ks, float smax, boolean ocean, float[] at) {
        double mean() { return cum[cum.length - 1] / cum.length; } }
    private static final Map<Long, Terr> TERR = new ConcurrentHashMap<>();
    private static int cx0 = Integer.MIN_VALUE, cz0;
    private static final double[] V = new double[N * N], W = new double[N * N], RAIN = new double[N * N], ETA = new double[N * N];
    private static final double[] QX = new double[N * (N + 1)], QY = new double[(N + 1) * N];
    private static final Terr[] T = new Terr[N * N];
    private static final boolean[] FROZEN = new boolean[N * N];
    private static double floodS, lastModelS = Double.NaN;
    private static long lastWall;
    private static WeatherState.Snapshot seenSnap;
    private static boolean fresh;

    private static volatile double px = Double.NaN, pz = Double.NaN;
    private static volatile Thread worker, fetcher;
    private static volatile boolean running;
    private static volatile ServerLevel level;
    private static final Set<Long> pending = ConcurrentHashMap.newKeySet();

    /** What the server and render threads see: per window cell the stage in blocks (bed when dry), depth in m. */
    public record View(int cx0, int cz0, int size, double floodS, float[] eta, float[] depth, boolean[] wet) {}
    private static volatile View view;

    private static long key(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    public static int cellSize() { return size; }
    /**
     * Mean ground (m above the sea) from the flood map's own terrain, finer than the weather model's, between its
     * cells; NaN where it is not fetched yet. Any thread.
     */
    public static double ground(double x, double z) {
        double u = x / size - 0.5, v = z / size - 0.5; int c = (int) Math.floor(u), r = (int) Math.floor(v); double s = 0;
        for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) { Terr t = TERR.get(dev.mcweather.Keys.mix(key(c + a, r + b))); if (t == null) return Double.NaN; s += t.mean() * (a == 0 ? 1 - u + c : u - c) * (b == 0 ? 1 - v + r : v - r); }
        return s;
    }

    // Hypsometry
    static double stage(Terr t, double v) {
        if (v <= 0) return t.zs[0];
        double vk = v * K / A;
        int n = 1;
        for (int k = 1; k < K; k++) { if ((k + 1) * (double) t.zs[k] - t.cum[k] <= vk) n = k + 1; else break; }
        return (vk + t.cum[n - 1]) / n;
    }

    public static String soil(String name) {
        if (name.contains("ocean") || name.contains("river")) return "W";
        for (String s : new String[]{"desert", "beach", "dune"}) if (name.contains(s)) return "A";
        for (String s : new String[]{"swamp", "mangrove", "jungle", "mushroom"}) if (name.contains(s)) return "C";
        for (String s : new String[]{"peaks", "stony", "badlands", "slopes", "windswept", "frozen", "ice", "gravel"}) if (name.contains(s)) return "D";
        return "B";
    }
    public static double ks(String g) { return switch (g) { case "A" -> 20; case "C" -> 5; case "D" -> 1.5; case "W" -> 0; default -> 11; } / 3.6e6; }
    static double smax(String g) { return switch (g) { case "A" -> 150; case "C" -> 70; case "D" -> 25; case "W" -> 1; default -> 100; } / 1000.0; }

    // Lifecycle
    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_flood.dat"); }

    /** After WorldScale.detect. */
    public static void load(MinecraftServer s) {
        stop();
        synchronized (LOCK) {
            STORE.clear(); TERR.clear(); pending.clear(); CHUNKS.clear(); todo.clear(); todoAt = 0;
            size = 16;
            while (size * 2 * WorldScale.h <= 400) size *= 2;
            DX = size * WorldScale.h; A = DX * DX; kV = WorldScale.k;
            sea = s.overworld().getChunkSource().getGenerator().getSeaLevel();
            cx0 = Integer.MIN_VALUE; floodS = 0; lastModelS = Double.NaN; seenSnap = null; view = null;
            java.util.Arrays.fill(V, 0); java.util.Arrays.fill(W, W0); java.util.Arrays.fill(T, null);
            Path f = file(s);
            if (Files.exists(f)) {
                try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
                    int ver = in.readInt();
                    if (ver != 1) throw new java.io.IOException("unknown version " + ver);
                    int sz = in.readInt();
                    floodS = in.readDouble();
                    int n = in.readInt();
                    for (int i = 0; i < n; i++) {
                        long k = in.readLong(); float v = in.readFloat(), w = in.readFloat(), t = in.readFloat();
                        if (sz == size) STORE.put(k, new float[]{v, w, t});
                    }
                    int nc = in.readInt();
                    for (int i = 0; i < nc; i++) {
                        long k = in.readLong();
                        ChunkRec r = new ChunkRec();
                        for (int j = 0; j < 256; j++) r.base[j] = in.readShort();
                        in.readFully(r.n);
                        r.topY = in.readInt(); r.lastT = in.readDouble();
                        if (in.readBoolean()) {
                            r.ground();
                            for (int j = 0; j < 256; j++) r.orig[j] = in.readInt();
                            in.readFully(r.st);
                            for (int j = 0; j < 256; j++) r.wetH[j] = in.readFloat();
                            for (int j = 0; j < 256; j++) r.dryH[j] = in.readFloat();
                        }
                        CHUNKS.put(k, r);
                    }
                    ArwenWeather.LOG.info("flood map: {} cells, {} chunks, clock {} h", STORE.size(), CHUNKS.size(), Math.round(floodS / 3600));
                } catch (Exception e) { ArwenWeather.LOG.warn("flood map: could not read {}: {}", f, e.toString()); }
            }
        }
        level = s.overworld();
        running = true;
        Thread w = new Thread(FloodMap::runWorker, "ArWen flood");
        w.setDaemon(true); w.setPriority(Thread.MIN_PRIORITY + 1); worker = w; w.start();
        Thread f2 = new Thread(FloodMap::runFetcher, "ArWen flood terrain");
        f2.setDaemon(true); f2.setPriority(Thread.MIN_PRIORITY); fetcher = f2; f2.start();
        ArwenWeather.LOG.info("flood map: cells of {} blocks ({} m), window {} cells", size, Math.round(DX), N);
    }

    public static void stop() {
        running = false;
        Thread w = worker, f = fetcher;
        worker = null; fetcher = null;
        for (Thread t : new Thread[]{w, f}) if (t != null) { t.interrupt(); try { t.join(3000); } catch (InterruptedException ignored) {} }
    }

    public static void save(MinecraftServer s) {
        Path f = file(s), tmp = f.resolveSibling("arwenweather_flood.dat.tmp");
        Map<Long, float[]> cells;
        double clock;
        synchronized (LOCK) {
            writeBack();
            cells = new HashMap<>(STORE);
            clock = floodS;
        }
        try {
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp))))) {
                o.writeInt(1); o.writeInt(size); o.writeDouble(clock);
                o.writeInt(cells.size());
                for (var e : cells.entrySet()) { o.writeLong(e.getKey()); for (float v : e.getValue()) o.writeFloat(v); }
                o.writeInt(CHUNKS.size());
                for (var e : CHUNKS.entrySet()) {
                    ChunkRec r = e.getValue();
                    o.writeLong(e.getKey());
                    for (short b : r.base) o.writeShort(b);
                    o.write(r.n);
                    o.writeInt(r.topY); o.writeDouble(r.lastT);
                    o.writeBoolean(r.orig != null);
                    if (r.orig != null) {
                        for (int v : r.orig) o.writeInt(v);
                        o.write(r.st);
                        for (float v : r.wetH) o.writeFloat(v);
                        for (float v : r.dryH) o.writeFloat(v);
                    }
                }
            }
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { ArwenWeather.LOG.warn("flood map: could not write {}: {}", f, e.toString()); }
    }

    // Window
    /** Window cells back to the store (cells with water or wet soil only). Under LOCK. */
    private static void writeBack() {
        if (cx0 == Integer.MIN_VALUE) return;
        for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
            int i = r * N + c;
            long k = key(cx0 + c, cz0 + r);
            if (V[i] > 1 || Math.abs(W[i] - W0) > 0.01) STORE.put(k, new float[]{(float) V[i], (float) W[i], (float) floodS});
            else STORE.remove(k);
        }
    }

    /** Centre the window on cell (pc, pr). Under LOCK. */
    private static void recentre(int pc, int pr) {
        writeBack();
        cx0 = pc - N / 2; cz0 = pr - N / 2;
        java.util.Arrays.fill(QX, 0); java.util.Arrays.fill(QY, 0);
        for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
            int i = r * N + c;
            long k = key(cx0 + c, cz0 + r);
            T[i] = TERR.get(dev.mcweather.Keys.mix(k));
            float[] s = STORE.get(k);
            V[i] = s == null ? 0 : s[0]; W[i] = s == null ? W0 : s[1];
            if (s != null && T[i] != null) {
                double dt = Math.max(0, floodS - s[2]);
                if (dt > 0) { lossCell(i, dt, 0); }
            }
        }
        // forget terrain far from the window
        TERR.keySet().removeIf(q -> { long k = dev.mcweather.Keys.plain(q); return Math.abs((int) (k >> 32) - pc) > N * 2 || Math.abs((int) k - pr) > N * 2; });
        fresh = true;
    }

    // Terrain fetcher
    private static void runFetcher() {
        while (running && fetcher == Thread.currentThread()) {
            try {
                Thread.sleep(500);
                if (!enabled) continue;
                double x = px, z = pz;
                if (Double.isNaN(x)) continue;
                int pbx = Math.floorDiv((int) Math.floor(x / size), BLK), pbz = Math.floorDiv((int) Math.floor(z / size), BLK);
                int R = N / BLK / 2 + 1;
                int[] best = null; double bd = Double.MAX_VALUE;
                for (int a = -R; a <= R; a++) for (int b = -R; b <= R; b++) {
                    int bx = pbx + a, bz = pbz + b;
                    if (TERR.containsKey(dev.mcweather.Keys.mix(key(bx * BLK, bz * BLK))) || pending.contains(key(bx, bz))) continue;
                    double d = a * a + b * b;
                    if (d < bd) { bd = d; best = new int[]{bx, bz}; }
                }
                if (best == null) continue;
                pending.add(key(best[0], best[1]));
                try { fetch(best[0], best[1]); }
                catch (Exception e) {
                    if (TdSampler.interrupted(e)) return;
                    ArwenWeather.LOG.warn("flood map: terrain block {} {} failed: {}", best[0], best[1], e.toString());
                    Thread.sleep(10_000);
                }
                pending.remove(key(best[0], best[1]));
            } catch (InterruptedException e) { return; }
            catch (Throwable t) { ArwenWeather.LOG.warn("flood map: terrain thread: {}", t.toString()); }
        }
    }

    private static void fetch(int bx, int bz) throws Exception {
        ServerLevel lv = level;
        if (lv == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("id", -1); req.addProperty("n", BLK); req.addProperty("sub", SUB);
        req.addProperty("dx", size); req.addProperty("x0", (double) bx * BLK * size); req.addProperty("z0", (double) bz * BLK * size);
        boolean td = WorldScale.td;
        TerrainSampler.Result res = td ? TdSampler.sample(lv, req) : TerrainSampler.sample(lv, req);
        JsonArray bl = res.head().getAsJsonArray("biomes");
        String[] grp = new String[bl.size()];
        for (int i = 0; i < grp.length; i++) grp[i] = soil(bl.get(i).getAsJsonObject().get("name").getAsString());
        int side = res.side();
        for (int j = 0; j < BLK; j++) for (int i = 0; i < BLK; i++) {
            float[] zs = new float[K];
            double ksum = 0, ssum = 0; int oc = 0, q = 0;
            for (int a = 0; a < SUB; a++) for (int b = 0; b < SUB; b++) {
                int idx = (j * SUB + a) * side + i * SUB + b;
                double g = td ? res.ground()[idx] : (res.ground()[idx] - sea) * kV;
                double sf = td ? res.surface()[idx] : (res.surface()[idx] - sea) * kV;
                int bi = res.biome()[idx];
                String gr = bi >= 0 && bi < grp.length ? grp[bi] : "B";
                ksum += ks(gr); ssum += smax(gr);
                if (sf <= 0 && g < 0) oc++;
                zs[q++] = (float) g;
            }
            float[] at = zs.clone(); java.util.Arrays.sort(zs);
            float[] cum = new float[K];
            double acc = 0;
            for (int k = 0; k < K; k++) { acc += zs[k]; cum[k] = (float) acc; }
            TERR.put(dev.mcweather.Keys.mix(key(bx * BLK + i, bz * BLK + j)), new Terr(zs, cum, (float) (ksum / K), (float) (ssum / K), oc * 2 > K, at));
        }
        synchronized (LOCK) {
            if (cx0 == Integer.MIN_VALUE) return;
            for (int r = 0; r < N; r++) for (int c = 0; c < N; c++)
                if (T[r * N + c] == null) T[r * N + c] = TERR.get(dev.mcweather.Keys.mix(key(cx0 + c, cz0 + r)));
            fresh = true;
        }
    }

    // Routing worker
    private static void runWorker() {
        lastWall = System.nanoTime();
        while (running && worker == Thread.currentThread()) {
            try {
                Thread.sleep(250);
                if (!enabled) { lastWall = System.nanoTime(); continue; }
                double x = px, z = pz;
                synchronized (LOCK) {
                    if (!Double.isNaN(x)) {
                        int pc = (int) Math.floor(x / size), pr = (int) Math.floor(z / size);
                        if (cx0 == Integer.MIN_VALUE || Math.abs(pc - (cx0 + N / 2)) > N / 4 || Math.abs(pr - (cz0 + N / 2)) > N / 4)
                            recentre(pc, pr);
                    }
                    if (cx0 != Integer.MIN_VALUE) advance();
                }
            } catch (InterruptedException e) { return; }
            catch (Throwable t) { ArwenWeather.LOG.warn("flood map: routing thread: {}", t.toString(), t); }
        }
    }

    /** Move the flood clock on: with the model while it runs, by wall time x speed while it does not. Under LOCK. */
    private static void advance() {
        long now = System.nanoTime();
        double wall = (now - lastWall) / 1e9;
        lastWall = now;
        WeatherState.Snapshot sn = WeatherState.latest;
        boolean live = sn != null && now - sn.receivedNanos() < 30_000_000_000L;
        boolean any = false;
        for (int i = 0; i < N * N; i++) if (V[i] > 0) { any = true; break; }
        if (live) {
            if (sn == seenSnap) { if (fresh) publish(); return; }
            seenSnap = sn;
            double t = sn.modelSeconds(), dt = t - lastModelS;
            lastModelS = t;
            if (!(dt >= 0)) dt = 0;
            boolean rain = dt <= 3 * 3600 && rainFrom(sn);
            if (dt > 0 && (any || rain)) run(Math.min(dt, 7 * 86400), rain);
            else floodS += dt;
        } else {
            lastModelS = Double.NaN; seenSnap = null;
            double sp = WeatherState.achieved;
            double dt = wall * (Double.isFinite(sp) && sp > 0 ? sp : 24);
            boolean melt = rainFrom(null);
            if (any || melt) run(dt, melt); else floodS += dt;
        }
        publish();
    }

    /**
     * Rain (m/s, liquid only: less the hail, plus the hail cover's melt water) and frozen ground per cell from a
     * snapshot (null: the melt water alone); false when nothing falls.
     */
    private static boolean rainFrom(WeatherState.Snapshot sn) {
        boolean anyRain = false;
        double str = strength;
        for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
            int i = r * N + c;
            double x = (cx0 + c + 0.5) * size, z = (cz0 + r + 0.5) * size;
            WeatherState.Grid g = sn == null ? null : sn.at(x, z);
            RAIN[i] = 0; FROZEN[i] = false;
            double melt = HailMap.meltMmH(x, z);
            if (g == null) {
                if (melt > 0) { RAIN[i] = melt / 3.6e6 * str * dev.mcweather.river.Rivers.pondShare(x, z); anyRain = true; }
                continue;
            }
            float rn = g.sample("rain", x, z), snw = g.sample("snow", x, z), tsk = g.sample("tsk", x, z);
            float hr = Hail.at(sn, x, z).rate();
            double liq = Math.max(0, (Float.isFinite(rn) ? rn : 0) - hr) + melt;
            RAIN[i] = liq / 3.6e6 * str * dev.mcweather.river.Rivers.pondShare(x, z);
            FROZEN[i] = Float.isFinite(tsk) && tsk < 0;
            if (RAIN[i] > 0) anyRain = true;
        }
        return anyRain;
    }

    private static void run(double total, boolean rain) {
        double done = 0;
        int steps = 0;
        while (done < total && steps < 20000) {
            double hmax = 0.1;
            for (int i = 0; i < N * N; i++) {
                Terr t = T[i];
                if (t == null) { ETA[i] = Double.NaN; continue; }
                ETA[i] = V[i] > 0 ? stage(t, V[i]) : t.zs[0];
                double d = ETA[i] - t.zs[0];
                if (d > hmax) hmax = d;
            }
            double dt = Math.min(60, 0.7 * DX / Math.sqrt(G * hmax));
            if (total - done > 6 * 3600 && hmax < 0.15) dt = Math.min(total - done, 600);
            dt = Math.min(dt, total - done);
            route(dt);
            for (int i = 0; i < N * N; i++) if (T[i] != null) lossCell(i, dt, rain ? RAIN[i] : 0);
            done += dt; steps++;
        }
        floodS += total;
    }

    private static double face(double q, double hf, double s, double dt) {
        if (hf <= 1e-3) return 0;
        return (q - G * hf * dt * s) / (1 + G * dt * MAN * MAN * Math.abs(q) / Math.pow(hf, 7.0 / 3.0));
    }

    private static double normal(double h) { return h <= 0 ? 0 : Math.pow(h, 5.0 / 3.0) * 0.1 / MAN; }

    /** One local-inertial step; ETA holds the stages. */
    private static void route(double dt) {
        int W1 = N + 1;
        for (int r = 0; r < N; r++) {
            for (int c = 1; c < N; c++) {
                int a = r * N + c - 1, b = a + 1, f = r * W1 + c;
                Terr ta = T[a], tb = T[b];
                if (ta == null || tb == null) { QX[f] = 0; continue; }
                double hf = Math.max(ETA[a], ETA[b]) - Math.max(ta.zs[0], tb.zs[0]);
                QX[f] = face(QX[f], hf, (ETA[b] - ETA[a]) / DX, dt);
            }
            int a = r * N, b = r * N + N - 1;
            QX[r * W1] = T[a] == null ? 0 : -normal(ETA[a] - T[a].zs[0]);
            QX[r * W1 + N] = T[b] == null ? 0 : normal(ETA[b] - T[b].zs[0]);
        }
        for (int r = 1; r < N; r++) for (int c = 0; c < N; c++) {
            int a = (r - 1) * N + c, b = r * N + c, f = r * N + c;
            Terr ta = T[a], tb = T[b];
            if (ta == null || tb == null) { QY[f] = 0; continue; }
            double hf = Math.max(ETA[a], ETA[b]) - Math.max(ta.zs[0], tb.zs[0]);
            QY[f] = face(QY[f], hf, (ETA[b] - ETA[a]) / DX, dt);
        }
        for (int c = 0; c < N; c++) {
            int a = c, b = (N - 1) * N + c;
            QY[c] = T[a] == null ? 0 : -normal(ETA[a] - T[a].zs[0]);
            QY[N * N + c] = T[b] == null ? 0 : normal(ETA[b] - T[b].zs[0]);
        }
        double[] lim = new double[N * N];
        for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
            int i = r * N + c;
            double out = (Math.max(QX[r * W1 + c + 1], 0) + Math.max(-QX[r * W1 + c], 0)
                    + Math.max(QY[(r + 1) * N + c], 0) + Math.max(-QY[r * N + c], 0)) * dt * DX;
            lim[i] = out > V[i] ? V[i] / Math.max(out, 1e-9) : 1;
        }
        for (int r = 0; r < N; r++) for (int c = 0; c <= N; c++) {
            int f = r * W1 + c; double q = QX[f];
            if (q > 0) { if (c > 0) QX[f] = q * lim[r * N + c - 1]; }
            else if (q < 0) { if (c < N) QX[f] = q * lim[r * N + c]; }
        }
        for (int r = 0; r <= N; r++) for (int c = 0; c < N; c++) {
            int f = r * N + c; double q = QY[f];
            if (q > 0) { if (r > 0) QY[f] = q * lim[(r - 1) * N + c]; }
            else if (q < 0) { if (r < N) QY[f] = q * lim[r * N + c]; }
        }
        for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
            int i = r * N + c;
            if (T[i] == null) continue;
            V[i] = Math.max(0, V[i] + dt * DX * (QX[r * W1 + c] - QX[r * W1 + c + 1] + QY[r * N + c] - QY[(r + 1) * N + c]));
        }
    }

    /** Rain, infiltration (saturation excess), soil drying and slow drainage of ponded water for one cell. */
    private static void lossCell(int i, double dt, double r) {
        Terr t = T[i];
        if (t.ocean) { V[i] = 0; return; }
        double ks = FROZEN[i] ? t.ks * 0.1 : t.ks;
        double cap = dev.mcweather.river.Ground.takes(ks, W[i], t.smax * 1000) * dt * A;
        double inf = Math.min(cap, V[i] + r * dt * A);
        W[i] = Math.max(0, Math.min(1, W[i] + inf / A / t.smax));
        W[i] -= W[i] * Math.min(1, dt / (6 * 86400.0));
        V[i] = Math.max(0, V[i] + r * dt * A - inf);
        if (V[i] > 0) {
            double d = stage(t, V[i]) - t.zs[0];
            if (d > 0) {
                double frac = Math.max(0, Math.min(1, V[i] / A / d));
                V[i] -= Math.min(V[i], C_REC * Math.sqrt(d) * dt * A * frac);
            }
        }
    }

    private static void publish() {
        float[] eta = new float[N * N], dep = new float[N * N];
        boolean[] wet = new boolean[N * N];
        for (int i = 0; i < N * N; i++) {
            Terr t = T[i];
            if (t == null) { eta[i] = Float.NaN; continue; }
            double e = V[i] > 0 ? stage(t, V[i]) : t.zs[0];
            eta[i] = (float) (e / kV + sea);
            dep[i] = (float) (e - t.zs[0]);
            wet[i] = !t.ocean && dep[i] > MIN_WET;
        }
        view = new View(cx0, cz0, size, floodS, eta, dep, wet);
        fresh = false;
    }

    // Queries
    /** Flood water surface in block y (fractional) at (x, z), NaN where the cell is not flooded. */
    public static double levelAt(View v, double x, double z) {
        int oc = (int) Math.floor(x / v.size) - v.cx0, orr = (int) Math.floor(z / v.size) - v.cz0;
        if (oc < 0 || orr < 0 || oc >= N || orr >= N || !v.wet[orr * N + oc]) return Double.NaN;
        double own = v.eta[orr * N + oc];
        double fx = x / v.size - v.cx0 - 0.5, fz = z / v.size - v.cz0 - 0.5;
        int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
        double ax = fx - c, az = fz - r, s = 0;
        double[] w = {(1 - ax) * (1 - az), ax * (1 - az), (1 - ax) * az, ax * az};
        int[][] p = {{c, r}, {c + 1, r}, {c, r + 1}, {c + 1, r + 1}};
        for (int k = 0; k < 4; k++) {
            int cc = p[k][0], rr = p[k][1];
            double e = cc >= 0 && rr >= 0 && cc < N && rr < N ? v.eta[rr * N + cc] : Double.NaN;
            s += w[k] * (Double.isFinite(e) ? e : own);
        }
        return Math.min(s, own);
    }

    /** Ground (m above the sea) between the flood map's samples (a quarter of a cell apart), NaN where not fetched. */
    static double fine(double x, double z) {
        double st = size / (double) SUB, u = x / st - 0.5, v = z / st - 0.5, s = 0; int c = (int) Math.floor(u), r = (int) Math.floor(v);
        for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) {
            Terr t = TERR.get(dev.mcweather.Keys.mix(key(Math.floorDiv(c + a, SUB), Math.floorDiv(r + b, SUB)))); if (t == null) return Double.NaN;
            s += t.at[Math.floorMod(r + b, SUB) * SUB + Math.floorMod(c + a, SUB)] * (a == 0 ? 1 - u + c : u - c) * (b == 0 ? 1 - v + r : v - r);
        }
        return s;
    }

    /** From this many metres a block on, blocks are too coarse to tell where water stands. */
    private static final double COARSE = 2;
    /** Metres of water a pond really has at a place: its level less the ground, both from the terrain in metres. */
    public static double standing(View v, double x, double z) {
        int oc = (int) Math.floor(x / v.size) - v.cx0, orr = (int) Math.floor(z / v.size) - v.cz0;
        if (oc < 0 || orr < 0 || oc >= N || orr >= N || !v.wet[orr * N + oc]) return 0;
        if (kV < COARSE) return Double.POSITIVE_INFINITY;
        double g = fine(x, z); if (g != g) return 0;
        double fx = x / v.size - v.cx0 - 0.5, fz = z / v.size - v.cz0 - 0.5, w = 0; int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
        for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) {
            int cc = Math.max(0, Math.min(N - 1, c + a)), rr = Math.max(0, Math.min(N - 1, r + b));
            if (v.wet[rr * N + cc]) w += (a == 0 ? 1 - fx + c : fx - c) * (b == 0 ? 1 - fz + r : fz - r);
        }
        double e = (levelAt(v, x, z) - sea) * kV;
        return Math.max(0, e - g) * Math.max(0, Math.min(1, (w - 0.5) / 0.3));
    }
    public static double standing(double x, double z) { View v = view; return v == null ? 0 : standing(v, x, z); }
    public static boolean coarse() { return kV >= COARSE; }

    /** Flood water surface in block y, NaN where dry. Any thread. */
    public static double viewLevel(double x, double z) { View v = view; return v == null ? Double.NaN : levelAt(v, x, z); }

    /** Flood depth of the cell (m) for the map; 0 where dry or unknown. */
    public static float viewDepth(double x, double z) {
        View v = view;
        if (v == null) return 0;
        int oc = (int) Math.floor(x / v.size) - v.cx0, orr = (int) Math.floor(z / v.size) - v.cz0;
        if (oc < 0 || orr < 0 || oc >= N || orr >= N || !v.wet[orr * N + oc]) return 0;
        return v.depth[orr * N + oc];
    }

    // Blocks
    static final class ChunkRec {
        final short[] base = new short[256];
        final byte[] n = new byte[256];
        int topY = Integer.MIN_VALUE;
        double lastT = Double.NaN;
        int[] orig; byte[] st; float[] wetH, dryH;
        BlockState[][] cut; boolean cutRead;

        int high = Integer.MIN_VALUE; short[] low;
        short[] fall;

        int dug(int j) { return cut == null || cut[j] == null ? 0 : cut[j].length; }

        void ground() { if (orig == null) { orig = new int[256]; st = new byte[256]; wetH = new float[256]; dryH = new float[256]; } }

        boolean idle() {
            if (topY != Integer.MIN_VALUE || high != Integer.MIN_VALUE || fall != null) return false;
            if (cut != null) for (BlockState[] c : cut) if (c != null) return false;
            for (byte b : n) if (b != 0) return false;
            if (orig != null) for (int j = 0; j < 256; j++) if (st[j] != 0 || wetH[j] > 0) return false;
            return true;
        }
    }
    /**
     * The dug ground of a chunk: block states, and per column (index | layers dug << 8 | layers of water above ground
     * << 12), ground height, then a state index per layer dug.
     */
    record Cut(List<BlockState> pal, List<Integer> data) {
        static final com.mojang.serialization.Codec<Cut> CODEC = com.mojang.serialization.codecs.RecordCodecBuilder.create(i -> i.group(
                BlockState.CODEC.listOf().fieldOf("pal").forGetter(Cut::pal), com.mojang.serialization.Codec.INT.listOf().fieldOf("data").forGetter(Cut::data)).apply(i, Cut::new));
    }
    private static final net.fabricmc.fabric.api.attachment.v1.AttachmentType<Cut> CUT = net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry.createPersistent(
            net.minecraft.resources.Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, "stream_beds"), Cut.CODEC);
    /** Registers what is stored with chunks; before any world loads. */
    public static void init() {}

    private static void readCut(LevelChunk ch, ChunkRec rec) {
        rec.cutRead = true; rec.cut = null;
        Cut c = ch.getAttached(CUT); if (c == null) return;
        rec.cut = new BlockState[256][];
        List<Integer> d = c.data();
        for (int i = 0; i + 1 < d.size(); ) {
            int j = d.get(i) & 255, n = d.get(i) >> 8 & 15; rec.n[j] = (byte) (d.get(i) >> 12 & 15); rec.base[j] = (short) (int) d.get(i + 1); i += 2;
            if (i + n > d.size()) break;
            if (n == 0) continue;
            BlockState[] b = new BlockState[n]; for (int k = 0; k < n; k++) b[k] = c.pal().get(Math.max(0, Math.min(c.pal().size() - 1, d.get(i++))));
            rec.cut[j] = b;
        }
    }

    private static void writeCut(LevelChunk ch, ChunkRec rec) {
        List<BlockState> pal = new ArrayList<>(); List<Integer> d = new ArrayList<>();
        for (int j = 0; j < 256; j++) {
            int n = rec.dug(j); if (n == 0 && rec.n[j] == 0) continue;
            d.add(j | n << 8 | rec.n[j] << 12); d.add((int) rec.base[j]);
            if (n > 0) for (BlockState b : rec.cut[j]) { int k = pal.indexOf(b); if (k < 0) { k = pal.size(); pal.add(b); } d.add(k); }
        }
        if (d.isEmpty()) { ch.removeAttached(CUT); rec.cut = null; } else ch.setAttached(CUT, new Cut(pal, d));
    }

    private static final Map<Long, ChunkRec> CHUNKS = new HashMap<>();
    private static final List<Long> todo = new ArrayList<>();
    private static int todoAt, tickN, saveTick, rebaseAt;

    public static void tick(MinecraftServer s) {
        ServerLevel ow = s.overworld();
        ServerPlayer pl = null;
        for (ServerPlayer p : ow.players()) { if (pl == null || pl.isSpectator() && !p.isSpectator()) pl = p; }
        if (pl != null) { px = pl.getX(); pz = pl.getZ(); }
        if (++saveTick >= 6000) { saveTick = 0; save(s); dev.mcweather.river.Rivers.saveSoon(s); }
        if (enabled) {
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            dev.mcweather.river.Rivers.tick(s, pl, (cx, cz) -> {
                ChunkRec rec = CHUNKS.get(key(cx, cz)); LevelChunk ch = ow.getChunkSource().getChunkNow(cx, cz);
                if (ch == null) return null;
                if (rec != null && !rec.cutRead) readCut(ch, rec);
                return rec != null ? rec.base : newRec(ow, mp, cx, cz).base;
            });
        }
        View v = view;
        if (v == null || !enabled && CHUNKS.isEmpty()) return;
        // streams first: their front moves
        if (!CHANGED_IT.hasNext()) CHANGED_IT = List.copyOf(dev.mcweather.river.Rivers.CHANGED).iterator();
        long tm = System.nanoTime();
        for (int e = 0, c = 0; e < 24 && c < 2 * BUDGET && CHANGED_IT.hasNext() && System.nanoTime() - tm < 6_000_000L; e++) {
            long ck = CHANGED_IT.next(); dev.mcweather.river.Rivers.CHANGED.remove(ck);
            c += visit(ow, v, (int) (ck >> 32), (int) ck);
        }
        if (!enabled) return;
        tickN++;
        if (todoAt >= todo.size() && tickN >= 20) { tickN = 0; rebuildTodo(s, ow); }
        int changes = 0, visited = 0, looked = 0;
        while (todoAt < todo.size() && visited < CHUNKS_PER_TICK && changes < BUDGET && looked++ < 64) {
            long ck = todo.get(todoAt++);
            changes += visit(ow, v, (int) (ck >> 32), (int) ck);
            if (CHUNKS.containsKey(ck)) visited++;
        }
    }

    private static java.util.Iterator<Long> CHANGED_IT = java.util.Collections.emptyIterator();

    private static volatile Set<Long> muddy = Set.of();
    /** Any thread. */
    public static boolean muddy(double x0, double z0, double w) {
        Set<Long> m = muddy; if (m.isEmpty()) return false;
        int a1 = (int) Math.floor((x0 + w - 0.01) / 16), b1 = (int) Math.floor((z0 + w - 0.01) / 16);
        for (int a = (int) Math.floor(x0 / 16); a <= a1; a++) for (int b = (int) Math.floor(z0 / 16); b <= b1; b++) if (m.contains(key(a, b))) return true;
        return false;
    }

    private static void rebuildTodo(MinecraftServer s, ServerLevel ow) {
        Set<Long> set = new HashSet<>();
        int rad = Math.min(10, s.getPlayerList().getViewDistance());
        for (ServerPlayer p : ow.players()) {
            int pcx = p.chunkPosition().x, pcz = p.chunkPosition().z;
            for (int a = -rad; a <= rad; a++) for (int b = -rad; b <= rad; b++) set.add(key(pcx + a, pcz + b));
        }
        set.addAll(CHUNKS.keySet());
        set.addAll(dev.mcweather.river.Rivers.wetChunks());
        todo.clear(); todo.addAll(set); todoAt = 0;
        Set<Long> m = new HashSet<>();
        for (var e : CHUNKS.entrySet()) for (byte b : e.getValue().n) if (b > 0) { m.add(e.getKey()); break; }
        muddy = m;
    }

    private static boolean soilBlock(BlockState s) {
        return s.is(Blocks.DIRT) || s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.PODZOL) || s.is(Blocks.ROOTED_DIRT);
    }

    /** Something growing that the water goes through (bushes, flowers, saplings, crops): no ground. */
    private static boolean plant(ServerLevel lv, BlockPos p, BlockState s) {
        return s.getFluidState().isEmpty() && (s.getBlock() instanceof net.minecraft.world.level.block.VegetationBlock || s.is(Blocks.SUGAR_CANE)) && s.getCollisionShape(lv, p).isEmpty();
    }

    /** First free y above the ground or natural water surface (through air, plants, logs, leaves, flowing water). */
    private static int baseline(ServerLevel lv, BlockPos.MutableBlockPos p, int x, int z) {
        int y = lv.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1, min = lv.getMinY();
        while (y > min) {
            BlockState s = lv.getBlockState(p.set(x, y, z));
            FluidState f = s.getFluidState();
            if (s.isAir()) { y--; continue; }
            if (f.is(FluidTags.WATER)) { if (f.isSource()) return y + 1; y--; continue; }
            if (s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES) || s.is(Blocks.SNOW) || (s.canBeReplaced() && f.isEmpty()) || plant(lv, p, s)) { y--; continue; }
            return y + 1;
        }
        return min;
    }

    private static final int STILL = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_ON_PLACE;

    private static boolean natural(BlockState s) {
        return s.is(BlockTags.DIRT) || s.is(BlockTags.SAND) || s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.TERRACOTTA) || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY)
                || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.CALCITE) || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.MUD);
    }

    /**
     * Digs column j down to c layers below its ground (fewer: puts the ground back) and fills it up to y top. Returns
     * block changes, or -1 where it may not dig.
     */
    private static int dig(ServerLevel lv, BlockPos.MutableBlockPos p, ChunkRec rec, int j, int x, int z, int c, int top) {
        int b = rec.base[j], was = rec.dug(j), changes = 0;
        if (c > was) {
            if (was == 0) {
                BlockState s = lv.getBlockState(p.set(x, b, z));
                if (!(s.isAir() || ours(s) || s.is(Blocks.SNOW) || s.canBeReplaced() && s.getFluidState().isEmpty() || s.getCollisionShape(lv, p).isEmpty() && s.getFluidState().isEmpty() && !s.hasBlockEntity())) return -1;
            }
            for (int k = was; k < c; k++) if (!natural(lv.getBlockState(p.set(x, b - 1 - k, z)))) return -1;
            if (lv.getBlockState(p.set(x, b - 1 - c, z)).getCollisionShape(lv, p).isEmpty()) return -1;
            BlockState[] n = new BlockState[c]; if (was > 0) System.arraycopy(rec.cut[j], 0, n, 0, was);
            for (int k = was; k < c; k++) n[k] = lv.getBlockState(p.set(x, b - 1 - k, z));
            if (was == 0) {
                if (rec.st != null && rec.st[j] != 0) { BlockState o = Block.stateById(rec.orig[j]); n[0] = o.isAir() ? Blocks.DIRT.defaultBlockState() : o; }
                if (rec.st != null) { rec.st[j] = 0; rec.wetH[j] = 0; rec.dryH[j] = 0; }
                BlockState s = lv.getBlockState(p.set(x, b, z));
                if (top <= b && !s.isAir() && !ours(s)) lv.setBlock(p, Blocks.AIR.defaultBlockState(), STILL);
            }
            if (rec.cut == null) rec.cut = new BlockState[256][];
            rec.cut[j] = n;
        } else if (c < was) {
            for (int k = was - 1; k >= c; k--) {
                BlockState s = lv.getBlockState(p.set(x, b - 1 - k, z));
                if (s.isAir() || ours(s)) { lv.setBlock(p, rec.cut[j][k], STILL); changes++; }
            }
            rec.cut[j] = c == 0 ? null : java.util.Arrays.copyOf(rec.cut[j], c);
        }
        for (int k = c - 1; k >= 0; k--) {
            int y = b - 1 - k; BlockState s = lv.getBlockState(p.set(x, y, z));
            if (k < was && !s.isAir() && !ours(s)) continue;
            if (y < top ? s.getFluidState().isSource() : s.isAir()) continue;
            lv.setBlock(p, (y < top ? Blocks.WATER : Blocks.AIR).defaultBlockState(), STILL); changes++;
        }
        return changes;
    }

    private static boolean ours(BlockState s) {
        return s.getBlock() instanceof LiquidBlock && s.getFluidState().is(FluidTags.WATER);
    }

    /**
     * Lava the flood runs over, or (sides) stands against, sets as the game has it: a pool to obsidian, a flow to
     * cobblestone.
     */
    private static int quench(ServerLevel lv, BlockPos.MutableBlockPos p, int x, int b, int z, int n, boolean sides) {
        int c = set(lv, p.set(x, b - 1, z));
        if (sides) for (int d = 0; d < 4; d++) {
            int a = x + (d == 0 ? 1 : d == 1 ? -1 : 0), e = z + (d == 2 ? 1 : d == 3 ? -1 : 0);
            if (lv.getChunkSource().getChunkNow(a >> 4, e >> 4) == null) continue;
            for (int y = b; y < b + Math.min(n, 4); y++) {
                c += set(lv, p.set(a, y, e));
                if (lv.getBlockState(p).is(Blocks.ICE) && WorldWeather.inCurrent(lv, p.immutable())) {
                    lv.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS); rebase(lv, a, e); c++;
                }
            }
        }
        return c;
    }
    private static int tear(ServerLevel lv, BlockPos.MutableBlockPos p, int x, int b, int z, int n, boolean stream) {
        int c = 0; BlockState s = lv.getBlockState(p.set(x, b + n, z));
        if (!s.isAir() && s.getFluidState().isEmpty() && s.getCollisionShape(lv, p).isEmpty() && !s.hasBlockEntity() && !s.canSurvive(lv, p)) { lv.destroyBlock(p, false); c++; }
        if (plant(lv, p, s = lv.getBlockState(p.set(x, b - 1, z)))) { lv.destroyBlock(p, false); rebase(lv, x, z); c++; }
        if (!stream) return c;
        var f = dev.mcweather.river.Rivers.flowAt(x + 0.5, z + 0.5); if (f == null || f.speed() < 0.5) return c;
        int hi = b + Math.min(n, 4) + (f.speed() > 1.2 ? 1 : 0);
        for (int d = 0; d < 4; d++) {
            int a = x + (d == 0 ? 1 : d == 1 ? -1 : 0), e = z + (d == 2 ? 1 : d == 3 ? -1 : 0);
            if (lv.getChunkSource().getChunkNow(a >> 4, e >> 4) == null) continue;
            for (int y = b; y < hi; y++) if (plant(lv, p.set(a, y, e), lv.getBlockState(p))) { lv.destroyBlock(p, false); c++; }
        }
        return c;
    }
    private static int set(ServerLevel lv, BlockPos p) {
        BlockState s = lv.getBlockState(p); if (!(s.getBlock() instanceof LiquidBlock) || !s.getFluidState().is(FluidTags.LAVA)) return 0;
        BlockPos q = p.immutable();
        lv.setBlock(q, (s.getFluidState().isSource() ? Blocks.OBSIDIAN : Blocks.COBBLESTONE).defaultBlockState(), Block.UPDATE_CLIENTS);
        if (lv.getRandom().nextInt(4) == 0) lv.levelEvent(1501, q, 0);
        return 1;
    }

    /** One chunk: water up or down to the flood level, ground timers. Returns block changes. */
    private static int visit(ServerLevel lv, View v, int cx, int cz) {
        long ck = key(cx, cz);
        ChunkRec rec = CHUNKS.get(ck);
        int cell = Math.floorDiv(cx * 16, v.size), cellR = Math.floorDiv(cz * 16, v.size);
        int oc = cell - v.cx0, orr = cellR - v.cz0;
        boolean pond = oc >= 0 && orr >= 0 && oc < N && orr < N && v.wet[orr * N + oc], stream = dev.mcweather.river.Rivers.wet(cx, cz), cellWet = pond || stream;
        LevelChunk ch = lv.getChunkSource().getChunkNow(cx, cz);
        if (ch == null || rec == null && !cellWet && !ch.hasAttached(CUT)) return 0;
        if (!dev.mcweather.river.Rivers.known(cx, cz)) return 0;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        if (rec == null && ch.hasAttached(CUT)) { rec = newRec(lv, p, cx, cz); rec.lastT = v.floodS; CHUNKS.put(ck, rec); }
        if (rec != null && !rec.cutRead) readCut(ch, rec);
        int[] tgt = new int[256], bed = new int[256], part = new int[256];
        boolean anyT = false;
        if (cellWet) {
            double hi = pond ? v.eta[orr * N + oc] : Double.NEGATIVE_INFINITY;
            int minHm = Integer.MAX_VALUE;
            for (int j = 0; j < 256; j++) minHm = Math.min(minHm, ch.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, j & 15, j >> 4) + 1);
            if (rec == null && !stream && hi - minHm < 0.5) return 0;
            for (int j = 0; j < 256; j++) {
                int x = cx * 16 + (j & 15), z = cz * 16 + (j >> 4);
                double ys = pond ? levelAt(v, x + 0.5, z + 0.5) : Double.NaN, yr = stream ? dev.mcweather.river.Rivers.levelAt(x + 0.5, z + 0.5) : Double.NaN;
                boolean run = Double.isFinite(yr) && !(ys >= yr); if (run) ys = yr;
                if (!Double.isFinite(ys)) continue;
                int b = rec != null ? rec.base[j] : Integer.MIN_VALUE;
                if (rec == null) {
                    if (ys - (ch.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, j & 15, j >> 4) + 1) < -MAX_LAYERS) continue;
                    b = baseline(lv, p, x, z);
                }
                double d = run ? ys - b : Math.min(ys - b, standing(v, x + 0.5, z + 0.5));
                if (run) {
                    int a = Math.min(MAX_LAYERS * 8, (int) Math.round(d * 8)); if (a > 0) { tgt[j] = (a + 7) / 8; part[j] = a & 7; anyT = true; }
                    continue;
                }
                if (d >= 0.5) { tgt[j] = Math.min(MAX_LAYERS, (int) Math.floor(d + 0.5)); anyT = true; }
            }
            if (rec == null && !anyT) return 0;
        }
        if (rec == null) { rec = newRec(lv, p, cx, cz); rec.lastT = v.floodS; CHUNKS.put(ck, rec); }
        int changes = 0, top = Integer.MIN_VALUE;
        boolean anyN = false, cutNew = false; rebaseAt++;
        for (int j = 0; j < 256; j++) {
            int x = cx * 16 + (j & 15), z = cz * 16 + (j >> 4), b = rec.base[j], n0 = rec.n[j], t = tgt[j];
            if (bed[j] > 0 || rec.dug(j) > 0) {
                int was = rec.dug(j), surf = bed[j] == 0 ? b : t > 0 ? b + t : (int) dev.mcweather.river.Rivers.levelAt(x + 0.5, z + 0.5), c = dig(lv, p, rec, j, x, z, bed[j], surf);
                if (c > 0) changes += c;
                cutNew |= was != rec.dug(j);
            }
            if (t == 0 && n0 == 0 && rec.dug(j) == 0 && (rec.st == null || rec.st[j] == 0) && (j + rebaseAt & 7) == 0) rec.base[j] = (short) baseline(lv, p, x, z);
            if (t > 0 && (t > n0 || stream)) {
                int k = 0;
                for (; k < t; k++) {
                    BlockState s = lv.getBlockState(p.set(x, b + k, z));
                    FluidState f = s.getFluidState();
                    boolean last = k == t - 1; int want = last && part[j] > 0 ? part[j] : 8;
                    if (f.is(FluidTags.WATER) && ours(s)) {
                        int is = f.isSource() || s.getValue(LiquidBlock.LEVEL) >= 8 ? 8 : 8 - s.getValue(LiquidBlock.LEVEL);
                        if (is == want || last && part[j] > 0 && is < 8 && Math.abs(is - want) <= 1) continue;
                    } else if (!(s.isAir() || s.is(Blocks.SNOW) || s.canBeReplaced() && f.isEmpty() || (stream || plant(lv, p, s)) && dev.mcweather.river.Torrent.light(lv, p, s))) {
                        if (s.blocksMotion() && f.isEmpty()) {
                            int nb = baseline(lv, p, x, z);
                            if (nb > b + k && lv.getFluidState(p.set(x, nb - 1, z)).isEmpty()) { rec.base[j] = (short) nb; k = 0; }
                        }
                        break;
                    }
                    lv.setBlock(p, want == 8 ? Blocks.WATER.defaultBlockState() : Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8 - want), STILL);
                    changes++;
                }
                for (int e = n0 - 1; e >= k; e--) { BlockState s = lv.getBlockState(p.set(x, b + e, z)); if (ours(s)) { lv.setBlock(p, Blocks.AIR.defaultBlockState(), STILL); changes++; } }
                rec.n[j] = (byte) k;
                if (k > 0 && pond) top = Math.max(top, b + k);
                if (k > 0) rec.high = Math.max(rec.high, b + k);
            } else if (t < n0) {
                for (int k = n0 - 1; k >= t; k--) {
                    BlockState s = lv.getBlockState(p.set(x, b + k, z));
                    if (ours(s)) { lv.setBlock(p, Blocks.AIR.defaultBlockState(), STILL); changes++; }
                }
                rec.n[j] = (byte) t;
            }
            if (rec.n[j] > 0) { anyN = true; changes += quench(lv, p, x, rec.base[j], z, rec.n[j], (j + rebaseAt & 3) == 0); changes += tear(lv, p, x, rec.base[j], z, rec.n[j], stream); }
            cutNew |= rec.n[j] != n0;
        }
        if (stream || rec.fall != null) changes += falls(lv, p, rec, cx, cz, stream);
        if (top != Integer.MIN_VALUE) {
            for (int a = -1; a <= 1; a++) for (int c = -1; c <= 1; c++) {
                long nk = key(cx + a, cz + c);
                ChunkRec nr = CHUNKS.get(nk);
                if (nr == null) {
                    if (lv.getChunkSource().getChunkNow(cx + a, cz + c) == null) continue;
                    nr = newRec(lv, p, cx + a, cz + c); nr.lastT = v.floodS; CHUNKS.put(nk, nr);
                }
                nr.topY = Math.max(nr.topY, top);
            }
        }
        if (!cellWet && rec.high != Integer.MIN_VALUE) {
            for (int j = 0; j < 256; j++) {
                int x = cx * 16 + (j & 15), z = cz * 16 + (j >> 4);
                for (int y = rec.low == null ? rec.base[j] : Math.min(rec.low[j], rec.base[j]); y <= rec.high; y++) if (ours(lv.getBlockState(p.set(x, y, z)))) { lv.setBlock(p, Blocks.AIR.defaultBlockState(), STILL); changes++; }
                if (rec.low != null && rec.low[j] < rec.base[j]) rec.base[j] = (short) baseline(lv, p, x, z);
            }
            rec.high = Integer.MIN_VALUE; rec.low = null;
        }
        if (!anyN && !cellWet && rec.topY != Integer.MIN_VALUE) {
            boolean by = false; for (int a = -1; a <= 1; a++) for (int c = -1; c <= 1; c++) by |= dev.mcweather.river.Rivers.wet(cx + a, cz + c);
            int how = by ? STILL : Block.UPDATE_ALL;
            for (int j = 0; j < 256; j++) {
                int x = cx * 16 + (j & 15), z = cz * 16 + (j >> 4);
                for (int y = rec.base[j]; y <= rec.topY; y++) {
                    BlockState s = lv.getBlockState(p.set(x, y, z));
                    if (ours(s)) { lv.setBlock(p, Blocks.AIR.defaultBlockState(), how); changes++; }
                }
            }
            rec.topY = Integer.MIN_VALUE;
        }
        if (cutNew) writeCut(ch, rec);
        changes += ground(lv, p, rec, cx, cz, v.floodS);
        if (rec.idle() && !cellWet) CHUNKS.remove(ck);
        return changes;
    }

    /** Where the stream steps down, water falls from the higher surface to the lower one. */
    private static int falls(ServerLevel lv, BlockPos.MutableBlockPos p, ChunkRec rec, int cx, int cz, boolean stream) {
        int changes = 0; boolean any = false;
        for (int j = 0; j < 256; j++) {
            int x = cx * 16 + (j & 15), z = cz * 16 + (j >> 4), was = rec.fall == null ? 0 : rec.fall[j], hi = 0, t = 0;
            double own = stream ? dev.mcweather.river.Rivers.levelAt(x + 0.5, z + 0.5) : Double.NaN;
            if (own == own) {
                t = (int) Math.ceil(own);
                for (int s = 0; s < 4; s++) {
                    int xx = x + (s == 0 ? 1 : s == 1 ? -1 : 0), zz = z + (s == 2 ? 1 : s == 3 ? -1 : 0);
                    double u = dev.mcweather.river.Rivers.levelAt(xx + 0.5, zz + 0.5);
                    if (u - own >= 1.5 && u > hi && u - own <= 24 && lv.getChunkSource().getChunkNow(xx >> 4, zz >> 4) != null && lv.getFluidState(p.set(xx, (int) Math.ceil(u) - 1, zz)).is(FluidTags.WATER)) hi = (int) Math.floor(u);
                }
            }
            if (was == 0 && hi == 0) continue;
            for (int y = was - 1; was > 0 && y >= Math.max(hi, rec.base[j] - rec.dug(j)); y--) {
                BlockState s = lv.getBlockState(p.set(x, y, z));
                if (!ours(s) || s.getFluidState().isSource()) break;
                lv.setBlock(p, Blocks.AIR.defaultBlockState(), STILL); changes++;
            }
            int top = hi <= t ? 0 : hi;
            for (int y = t; y < hi; y++) {
                if (hi <= t) { top = 0; break; }
                BlockState s = lv.getBlockState(p.set(x, y, z)), w = Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, y == hi - 1 ? 1 : 8);
                if (s == w) continue;
                if (!(s.isAir() || ours(s) || s.is(Blocks.SNOW) || s.canBeReplaced() && s.getFluidState().isEmpty())) { top = y == t ? 0 : y; break; }
                lv.setBlock(p, w, STILL); changes++;
            }
            if (rec.fall == null) rec.fall = new short[256];
            rec.fall[j] = (short) top; any |= top != 0;
        }
        if (!any) rec.fall = null;
        return changes;
    }

    /** Server thread. */
    public static boolean isFlood(int x, int y, int z) {
        if (dev.mcweather.river.Rivers.flowAt(x + 0.5, z + 0.5) != null) return true;
        ChunkRec rec = CHUNKS.get(key(x >> 4, z >> 4)); int j = (z & 15) * 16 + (x & 15);
        return rec != null && (rec.n[j] > 0 || rec.dug(j) > 0) && y >= rec.base[j] - rec.dug(j) && y < rec.base[j] + Math.max(0, rec.n[j]);
    }
    public static void rebase(ServerLevel lv, int x, int z) {
        ChunkRec rec = CHUNKS.get(key(x >> 4, z >> 4)); BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(); int j = (z & 15) * 16 + (x & 15);
        int y;
        if (rec != null) {
            if (rec.low == null) rec.low = rec.base.clone();
            if (rec.n[j] == 0) { y = baseline(lv, p, x, z); while (y > rec.low[j] - 4 && ours(lv.getBlockState(p.set(x, y - 1, z))) && around(x, z)) y--; }
            else { y = rec.base[j]; }
            while (y > lv.getMinY() && lv.getBlockState(p.set(x, y - 1, z)).isAir()) y--;
            if (rec.n[j] > 0) rec.n[j] = (byte) Math.min(MAX_LAYERS, rec.n[j] + rec.base[j] - y);
            rec.base[j] = (short) y; rec.low[j] = (short) Math.min(rec.low[j], y);
        } else y = baseline(lv, p, x, z);
        dev.mcweather.river.Rivers.dugAt(x, z, y);
    }
    private static boolean around(int x, int z) { return !Double.isNaN(dev.mcweather.river.Rivers.levelAt(x + 1.5, z + 0.5)) || !Double.isNaN(dev.mcweather.river.Rivers.levelAt(x - 0.5, z + 0.5)) || !Double.isNaN(dev.mcweather.river.Rivers.levelAt(x + 0.5, z + 1.5)) || !Double.isNaN(dev.mcweather.river.Rivers.levelAt(x + 0.5, z - 0.5)) || !Double.isNaN(dev.mcweather.river.Rivers.levelAt(x + 0.5, z + 0.5)); }

    private static ChunkRec newRec(ServerLevel lv, BlockPos.MutableBlockPos p, int cx, int cz) {
        ChunkRec r = new ChunkRec();
        for (int j = 0; j < 256; j++) r.base[j] = (short) baseline(lv, p, cx * 16 + (j & 15), cz * 16 + (j >> 4));
        LevelChunk ch = lv.getChunkSource().getChunkNow(cx, cz); if (ch != null) readCut(ch, r);
        return r;
    }

    static final double GREEN_H = 3, MUD_WET_H = 24, MUD_MIN_H = 1, REVERT_H = 48;

    /**
     * Ground under flood water: green after GREEN_H, mud after MUD_WET_H or when it drains; back after REVERT_H dry.
     */
    private static int ground(ServerLevel lv, BlockPos.MutableBlockPos p, ChunkRec rec, int cx, int cz, double now) {
        double dtH = Double.isNaN(rec.lastT) ? 0 : Math.max(0, (now - rec.lastT) / 3600.0);
        rec.lastT = now;
        if (dtH <= 0) return 0;
        int changes = 0;
        for (int j = 0; j < 256; j++) {
            if (rec.dug(j) > 0) continue;
            boolean wet = rec.n[j] > 0;
            if (!wet && (rec.orig == null || (rec.st[j] == 0 && rec.wetH[j] == 0))) continue;
            rec.ground();
            BlockState s = lv.getBlockState(p.set(cx * 16 + (j & 15), rec.base[j] - 1, cz * 16 + (j >> 4)));
            byte st = rec.st[j];
            if (st == 1 && !s.is(Blocks.MOSS_BLOCK) || st == 2 && !s.is(Blocks.MUD)) { rec.st[j] = 0; rec.wetH[j] = 0; continue; }
            if (wet) {
                rec.wetH[j] += (float) dtH; rec.dryH[j] = 0;
                if (st == 0 && soilBlock(s) && rec.wetH[j] >= GREEN_H) {
                    rec.orig[j] = Block.getId(s);
                    lv.setBlock(p, Blocks.MOSS_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS); rec.st[j] = 1; changes++;
                } else if (st == 1 && rec.wetH[j] >= MUD_WET_H) {
                    lv.setBlock(p, Blocks.MUD.defaultBlockState(), Block.UPDATE_CLIENTS); rec.st[j] = 2; changes++;
                }
            } else {
                if (st == 0) {
                    if (rec.wetH[j] >= MUD_MIN_H && soilBlock(s)) {
                        rec.orig[j] = Block.getId(s);
                        lv.setBlock(p, Blocks.MUD.defaultBlockState(), Block.UPDATE_CLIENTS); rec.st[j] = 2; changes++;
                    }
                    rec.wetH[j] = 0; rec.dryH[j] = 0;
                } else if (st == 1) {
                    lv.setBlock(p, Blocks.MUD.defaultBlockState(), Block.UPDATE_CLIENTS); rec.st[j] = 2; rec.dryH[j] = 0; rec.wetH[j] = 0; changes++;
                } else {
                    rec.wetH[j] = 0;
                    rec.dryH[j] += (float) dtH;
                    if (rec.dryH[j] >= REVERT_H) {
                        BlockState o = Block.stateById(rec.orig[j]);
                        lv.setBlock(p, o.isAir() ? Blocks.DIRT.defaultBlockState() : o, Block.UPDATE_CLIENTS);
                        rec.st[j] = 0; rec.dryH[j] = 0; changes++;
                    }
                }
            }
        }
        return changes;
    }

    // Commands
    public static String status() {
        View v = view;
        int wet = 0, terr = 0; double max = 0;
        if (v != null) for (int i = 0; i < N * N; i++) { if (v.wet[i]) { wet++; max = Math.max(max, v.depth[i]); } if (Float.isFinite(v.eta[i])) terr++; }
        return String.format(java.util.Locale.ROOT, "flood %s x%.1f: cells %d blocks (%.0f m), terrain %d/%d, flooded cells %d, deepest %.1f m, clock %.1f h, chunk records %d, stored cells %d",
                enabled ? "on" : "off", strength, size, DX, terr, N * N, wet, max, v == null ? 0 : v.floodS / 3600, CHUNKS.size(), STORE.size());
    }

    /** Add mm of water to every cell within radius blocks of (x, z); returns the number of cells. */
    public static int inject(double x, double z, double radius, double mm) {
        int n = 0;
        synchronized (LOCK) {
            if (cx0 == Integer.MIN_VALUE) return 0;
            for (int r = 0; r < N; r++) for (int c = 0; c < N; c++) {
                double ccx = (cx0 + c + 0.5) * size, ccz = (cz0 + r + 0.5) * size;
                if (Math.hypot(ccx - x, ccz - z) > radius + size / 2.0 || T[r * N + c] == null || T[r * N + c].ocean) continue;
                V[r * N + c] += mm / 1000.0 * A * dev.mcweather.river.Rivers.pondShare(ccx, ccz); n++;
            }
            publish();
        }
        return n;
    }

    public static void clear() {
        synchronized (LOCK) {
            java.util.Arrays.fill(V, 0); java.util.Arrays.fill(QX, 0); java.util.Arrays.fill(QY, 0);
            STORE.clear();
            if (cx0 != Integer.MIN_VALUE) publish();
        }
    }
}
