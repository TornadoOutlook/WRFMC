package dev.mcweather.micro;

import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import dev.mcweather.link.SnowMap;
import dev.mcweather.link.TdSampler;
import dev.mcweather.link.TerrainSampler;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local weather: the model's cell values brought down to the ground they are read on (MicroTile: the terrain's part,
 * MicroSky: the hour's part). Around the player the terrain is known at {@link #spacing} blocks, from the world
 * generator and, where chunks are loaded and the spacing is fine enough, from the blocks themselves; everywhere else
 * at the 200 m of the elevation map. All reads are lock-free and work from any thread.
 */
public final class Micro {
    private Micro() {}

    public static final int MIN = 2, MAX = 40, DEFAULT = 10;
    public static volatile boolean enabled = true;
    /** Blocks between the points the local weather is worked out for. */
    public static volatile int spacing = DEFAULT;
    /** Latitude the model's sun is computed for (Environment tab). */
    public static volatile double lat = 45;

    private static final int N_MAX = 512, C = 128;
    private static final double REACH = 5120;
    private static final int LOADED_R = 192;
    private static volatile MicroTile fine, coarse;
    private static volatile MicroSky sky;
    private static volatile boolean busy;
    private static volatile int epoch;
    private static volatile long retry;
    private static WeatherState.Snapshot seen; private static WeatherState.Grid terr;
    private static int fineSpacing; private static long fineAt;
    private static volatile long skyNs;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-micro"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t;
    });

    public static void reset() {
        epoch++; fine = coarse = null; sky = null; seen = null; terr = null; retry = 0;
        synchronized (CHUNKS) { CHUNKS.clear(); }
    }

    // Reading

    /** Changes whenever the local terrain does (maps redraw). */
    public static Object version() { return enabled ? fine != null ? fine : coarse : null; }
    /**
     * Ground around the player for the far terrain: heights (m, water surface 0), canopy and water share per point;
     * null without.
     */
    public record Near(Object of, int n, double dx, double x0, double z0, float[] h, float[] canopy, float[] water) {}
    public static Near near(Object known) {
        MicroTile f = enabled ? fine : null;
        if (f == null || f == known) return null;
        int m = f.n * f.n; float[] h = new float[m], c = new float[m], w = new float[m];
        for (int i = 0; i < m; i++) { h[i] = f.p[i * MicroTile.F + MicroTile.H]; c[i] = f.p[i * MicroTile.F + MicroTile.CANOPY]; w[i] = f.p[i * MicroTile.F + MicroTile.WATER]; }
        return new Near(f, f.n, f.dx, f.x0, f.z0, h, c, w);
    }

    public static boolean ready() { return enabled && sky != null && (fine != null || coarse != null); }

    private static final class Pair { final MicroSky.Local a = new MicroSky.Local(), b = new MicroSky.Local(); }
    private static final ThreadLocal<Pair> SCRATCH = ThreadLocal.withInitial(Pair::new);

    private static MicroSky.Local raw(WeatherState.Grid g, double x, double z, MicroSky.Local o) {
        o.clear();
        o.t = g.sample("t2", x, z) - 273.15f; o.td = g.sample("td2", x, z); o.rh = g.sample("rh2", x, z);
        o.wx = g.sample("wx", x, z); o.wz = g.sample("wz", x, z); o.gust = g.sample("gust", x, z);
        o.rain = g.sample("rain", x, z); o.snow = g.sample("snow", x, z); o.cover = g.sample("cover", x, z);
        o.elev = g.sample("elev", x, z); o.tsk = g.sample("tsk", x, z);
        return o;
    }

    /** Local weather at a place; the model's own values when switched off or not worked out yet. */
    public static MicroSky.Local at(WeatherState.Grid g, double x, double z) { return at(g, x, z, Float.NaN, true, new MicroSky.Local()); }

    /** The same for loops over many places: the object is this thread's own and good until its next peek. */
    public static MicroSky.Local peek(WeatherState.Grid g, double x, double z) { return at(g, x, z, Float.NaN, true, SCRATCH.get().a); }

    /** For readers that apply Lee themselves (loaded ground): no shelter in the wind, and the real leaves overhead. */
    public static MicroSky.Local at(WeatherState.Grid g, Level lv, double x, double z) {
        return at(g, x, z, enabled ? canopy(lv, x, z) : Float.NaN, false, new MicroSky.Local());
    }

    private static MicroSky.Local at(WeatherState.Grid g, double x, double z, float canopy, boolean shelter, MicroSky.Local o) {
        raw(g, x, z, o);
        MicroSky s = sky; MicroTile f = fine, c = coarse;
        if (!enabled || s == null) return o;
        float w = f == null ? 0 : f.weight(x, z);
        if (c == null || c.weight(x, z) <= 0) { if (w > 0) { if (w < 1) return mix(o, one(s, f, g, x, z, canopy, shelter), w); s.apply(f, g, x, z, canopy, shelter, o); } return o; }
        if (w >= 1) { s.apply(f, g, x, z, canopy, shelter, o); return o; }
        s.apply(c, g, x, z, canopy, shelter, o);
        return w <= 0 ? o : mix(o, one(s, f, g, x, z, canopy, shelter), w);
    }

    private static MicroSky.Local one(MicroSky s, MicroTile t, WeatherState.Grid g, double x, double z, float canopy, boolean shelter) {
        MicroSky.Local o = raw(g, x, z, SCRATCH.get().b); s.apply(t, g, x, z, canopy, shelter, o); return o;
    }

    private static float l(float a, float b, float w) { return a + (b - a) * w; }
    private static MicroSky.Local mix(MicroSky.Local a, MicroSky.Local b, float w) {
        a.t = l(a.t, b.t, w); a.td = l(a.td, b.td, w); a.rh = l(a.rh, b.rh, w); a.wx = l(a.wx, b.wx, w); a.wz = l(a.wz, b.wz, w);
        a.gust = l(a.gust, b.gust, w); a.rain = l(a.rain, b.rain, w); a.snow = l(a.snow, b.snow, w); a.tsk = l(a.tsk, b.tsk, w);
        a.h = a.h == a.h ? l(a.h, b.h, w) : b.h;
        a.dAlt = l(a.dAlt, b.dAlt, w); a.dPool = l(a.dPool, b.dPool, w); a.dSun = l(a.dSun, b.dSun, w); a.dSky = l(a.dSky, b.dSky, w);
        a.dWater = l(a.dWater, b.dWater, w); a.dWood = l(a.dWood, b.dWood, w); a.slopeWind = l(a.slopeWind, b.slopeWind, w);
        a.factor = l(a.factor, b.factor, w); a.canyon = l(a.canyon, b.canyon, w); a.svf = l(a.svf, b.svf, w);
        return a;
    }

    /** Local temperature minus the model's (K), for the map. */
    public static float dT(WeatherState.Grid g, double x, double z) { return ready() ? peek(g, x, z).t - (g.sample("t2", x, z) - 273.15f) : Float.NaN; }

    /** Share of the model's snow cover lying on this ground (1 = all of it). */
    public static float snow(double x, double z) {
        WeatherState.Snapshot s = WeatherState.latest;
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        MicroTile f = fine, c = coarse;
        if (!enabled || g == null) return 1;
        float el = g.sample("elev", x, z), w = f == null ? 0 : f.weight(x, z), k = 1;
        if (w < 1 && c != null && c.weight(x, z) > 0) k = MicroSky.cover(c, x, z, el, dev.mcweather.synop.Continent.latitude(lat));
        return w <= 0 ? k : l(k, MicroSky.cover(f, x, z, el, dev.mcweather.synop.Continent.latitude(lat)), w);
    }

    /** Snow on the ground here: the snow map's cell spread over its hills and hollows. */
    public static SnowMap.At snowAt(double x, double z) {
        WeatherState.Snapshot s = WeatherState.latest;
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        return snowAt(x, z, g == null ? Float.NaN : peek(g, x, z).t);
    }

    /** t: the air temperature at this very place (C): the model's cell can be a valley 300 m below this hill top. */
    public static SnowMap.At snowAt(double x, double z, float t) {
        SnowMap.At m = SnowMap.at(x, z);
        return m == null || !enabled ? m : m.local(t, snow(x, z));
    }

    /** Snow lying here (cm), for maps and the far terrain. Any thread. */
    public static float snowDepth(double x, double z) {
        float t = dT0(x, z);
        return SnowMap.viewDepth(x, z, t == t ? t : 0) * snow(x, z);
    }
    private static float dT0(double x, double z) {
        WeatherState.Snapshot s = WeatherState.latest;
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        return g == null ? Float.NaN : dT(g, x, z);
    }

    /** Share of leaves over the nine columns around a place, below which it stands; NaN where nothing is loaded. */
    private static float canopy(Level lv, double x, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z), n = 0;
        if (!dev.mcweather.Keys.there(lv, bx - 3 >> 4, bz - 3 >> 4) || !dev.mcweather.Keys.there(lv, bx + 3 >> 4, bz + 3 >> 4)
                || !dev.mcweather.Keys.there(lv, bx - 3 >> 4, bz + 3 >> 4) || !dev.mcweather.Keys.there(lv, bx + 3 >> 4, bz - 3 >> 4)) return Float.NaN;
        for (int i = -3; i <= 3; i += 3) for (int j = -3; j <= 3; j += 3)
            if (lv.getHeight(Heightmap.Types.MOTION_BLOCKING, bx + i, bz + j) > lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx + i, bz + j)) n++;
        return n / 9f;
    }

    /** Day of the year on the model's clock. */
    private static int day() {
        String t = WeatherState.modelTime;
        try { if (t.length() >= 10) return LocalDate.parse(t.substring(0, 10)).getDayOfYear(); } catch (RuntimeException e) { /* not a date */ }
        return LocalDate.now().getDayOfYear();
    }

    // Upkeep

    public static void tick(MinecraftServer srv) {
        if (!enabled) { if (fine != null || sky != null) reset(); return; }
        WeatherState.Snapshot s = WeatherState.latest;
        if (s == null || s.outer() == null && s.inner() == null) return;
        ServerLevel lv = srv.overworld();
        if (s != seen) {
            seen = s;
            long t0 = System.nanoTime(), now0 = lv.getDayTime();
            sky = new MicroSky(s, dev.mcweather.synop.Continent.latitude(lat), day(), Math.floorMod(now0 + 6000, 24000L) / 1000.0, sky);
            skyNs = System.nanoTime() - t0;
        }
        if (busy || System.nanoTime() < retry) return;
        WeatherState.Grid t = WeatherState.terrain;
        int ep = epoch; double hm = WorldScale.h;
        if (t != null && t != terr) {
            terr = t; busy = true;
            double md = s.inner() != null ? s.inner().dx() : s.outer().dx();
            EXEC.execute(() -> {
                try {
                    int n = t.n(); float[] h = t.fields().get("h").clone(), w = new float[n * n];
                    for (int i = 0; i < h.length; i++) if (h[i] < 0) { h[i] = 0; w[i] = 1; }
                    // the woods too: without them forest air (cooler and moister by day) ended in a square around the
                    // player
                    WeatherState.Biomes bio = WeatherState.terrainBiomes; float[] ca = null;
                    if (bio != null && bio.at().length == n * n) {
                        float[] lf = new float[bio.names().length]; ca = new float[n * n];
                        for (int i = 0; i < lf.length; i++) lf[i] = leaves(bio.names()[i]);
                        for (int i = 0; i < ca.length; i++) { int b = bio.at()[i] & 255; if (w[i] == 0 && b < lf.length) ca[i] = lf[b]; }
                    }
                    MicroTile c = new MicroTile(n, t.dx(), t.x0(), t.z0(), hm, h, w, ca, md, null);
                    if (ep == epoch) coarse = c;
                    ArwenWeather.LOG.info("local weather: {}x{} points of {} blocks (wide) in {} ms, {} MB", n, n, t.dx(), c.buildMs, c.bytes() >> 20);
                } catch (Throwable e) { ArwenWeather.LOG.warn("local weather, wide terrain", e); }
                finally { busy = false; }
            });
            return;
        }
        var p = lv.players().isEmpty() ? null : lv.players().get(0);
        if (p == null) return;
        int d = Math.max(MIN, Math.min(MAX, spacing)), n = (int) Math.min(N_MAX, REACH / d) & ~1;
        double side = n * d, px = p.getX(), pz = p.getZ();
        MicroTile f = fine;
        boolean real = d <= 8;
        long now = System.nanoTime();
        if (f != null && fineSpacing == d) {
            double off = Math.max(Math.abs(px - f.x0 - side / 2), Math.abs(pz - f.z0 - side / 2));
            if (off < side / 6 && !(real && now - fineAt > (off > 48 ? 30 : 180) * 1_000_000_000L)) return;
        }
        fineSpacing = d; fineAt = now; busy = true;
        double x0 = (Math.floor(px / d) - n / 2) * d, z0 = (Math.floor(pz / d) - n / 2) * d;
        float[][] blocks = real ? loaded(lv, n, d, x0, z0, (int) Math.floor(px), (int) Math.floor(pz)) : null;
        double md = s.inner() != null ? s.inner().dx() : s.outer().dx();
        EXEC.execute(() -> {
            try {
                long t0 = System.nanoTime();
                float[][] g = ground(lv, n, d, x0, z0, ep);
                if (g == null) return;
                long t1 = System.nanoTime();
                if (blocks != null) overlay(g, blocks, n);
                MicroTile c = coarse;
                MicroTile o = new MicroTile(n, d, x0, z0, hm, g[0], g[1], g[2], md, c == null ? null : new Wide(c));
                if (ep == epoch) fine = o;
                ArwenWeather.LOG.info("local weather: {}x{} points of {} blocks around {}, {}: terrain {} ms, effects {} ms, {} MB", n, n, d,
                        (int) px, (int) pz, (t1 - t0) / 1_000_000, o.buildMs, o.bytes() >> 20);
            } catch (Throwable e) {
                retry = System.nanoTime() + 30_000_000_000L;
                fineSpacing = 0;
                ArwenWeather.LOG.warn("local weather terrain, next try in 30 s", e);
            } finally { busy = false; }
        });
    }

    /** The wide tile as the surroundings of a fine one. */
    record Wide(MicroTile c) implements MicroTile.Far {
        private int at(double x, double z) {
            int i = (int) Math.floor((x - c.x0) / c.dx), j = (int) Math.floor((z - c.z0) / c.dx);
            return i < 0 || j < 0 || i >= c.n || j >= c.n ? -1 : j * c.n + i;
        }
        @Override public float h(double x, double z) { int i = at(x, z); return i < 0 ? Float.NaN : c.p[i * MicroTile.F]; }
        @Override public float level(double x, double z) { int i = at(x, z); return i < 0 ? Float.NaN : c.level[i]; }
    }

    // Terrain

    /** Generator terrain in squares of C x C samples: height (m above sea), leaves 0..100 (+128 = water). */
    private record Chunk(short[] h, byte[] c) {}
    private record Key(int step, int cx, int cz) {}
    private static final Map<Key, Chunk> CHUNKS = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Chunk> e) { return size() > 200; }
    };

    private static float leaves(String b) {
        b = b.substring(b.indexOf(':') + 1);
        if (b.equals("grove") && WorldScale.td) return 0.12f;
        if (b.contains("dark_forest") || b.contains("pale_garden") || b.equals("jungle") || b.equals("bamboo_jungle")) return 0.95f;
        if (b.contains("old_growth") || b.contains("mangrove")) return 0.85f;
        if (b.contains("windswept_forest") || b.contains("wooded") || b.contains("grove") || b.contains("sparse")) return 0.45f;
        if (b.contains("forest") || b.contains("taiga")) return 0.75f;
        if (b.contains("cherry")) return 0.5f;
        if (b.contains("swamp")) return 0.35f;
        return b.contains("savanna") ? 0.12f : 0;
    }

    private static Chunk chunk(ServerLevel lv, Key k) throws Exception {
        synchronized (CHUNKS) { Chunk c = CHUNKS.get(k); if (c != null) return c; }
        JsonObject q = new JsonObject();
        q.addProperty("id", -2); q.addProperty("n", C); q.addProperty("sub", 1); q.addProperty("quiet", true);
        q.addProperty("dx", k.step); q.addProperty("x0", (double) k.cx * C * k.step); q.addProperty("z0", (double) k.cz * C * k.step);
        long t0 = System.nanoTime();
        TerrainSampler.Result r = WorldScale.td ? TdSampler.sample(lv, q) : TerrainSampler.sample(lv, q);
        double sea = WorldScale.td ? 0 : lv.getChunkSource().getGenerator().getSeaLevel(), m = WorldScale.td ? 1 : WorldScale.k;
        var bio = r.head().getAsJsonArray("biomes"); int[] lf = new int[bio.size()];
        for (int i = 0; i < lf.length; i++) lf[i] = Math.round(100 * leaves(bio.get(i).getAsJsonObject().get("name").getAsString()));
        short[] h = new short[C * C]; byte[] c = new byte[C * C];
        for (int i = 0; i < h.length; i++) {
            boolean w = r.surface()[i] > r.ground()[i];
            h[i] = (short) Math.round((r.surface()[i] - sea) * m);
            c[i] = (byte) (w ? 128 : lf[r.biome()[i]]);
        }
        Chunk o = new Chunk(h, c);
        synchronized (CHUNKS) { CHUNKS.put(k, o); }
        Thread.sleep(Math.min(200, (System.nanoTime() - t0) / 2_000_000));
        return o;
    }

    /**
     * {height, water, leaves} at n x n points d apart. The generator is asked at its own resolution at best; between
     * its points the ground is interpolated smoothly. null = the world closed meanwhile.
     */
    private static float[][] ground(ServerLevel lv, int n, int d, double x0, double z0, int ep) throws Exception {
        int st = WorldScale.td ? Math.max(1, WorldScale.tdScale) : 4 * Math.max(1, d / 4);
        int a0 = (int) Math.floor(x0 / st) - 2, b0 = (int) Math.floor(z0 / st) - 2, w = (int) Math.ceil(n * (double) d / st) + 5;
        float[] gh = new float[w * w], gw = new float[w * w], gc = new float[w * w];
        int c0 = Math.floorDiv(a0, C), c1 = Math.floorDiv(a0 + w - 1, C), r0 = Math.floorDiv(b0, C), r1 = Math.floorDiv(b0 + w - 1, C);
        for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) {
            if (ep != epoch) return null;
            Chunk k = chunk(lv, new Key(st, c, r));
            for (int j = Math.max(b0, r * C); j < Math.min(b0 + w, (r + 1) * C); j++) for (int i = Math.max(a0, c * C); i < Math.min(a0 + w, (c + 1) * C); i++) {
                int q = (j - r * C) * C + i - c * C, o = (j - b0) * w + i - a0;
                gh[o] = k.h[q]; if ((k.c[q] & 128) != 0) gw[o] = 1; else gc[o] = k.c[q] / 100f;
            }
        }
        int av = (int) Math.round((d / (double) st - 1) / 2);
        if (av > 0) gh = MicroTile.box(gh, w, av);
        float[] h = new float[n * n], wa = new float[n * n], ca = new float[n * n];
        float[] kx = new float[4], kz = new float[4];
        for (int r = 0; r < n; r++) {
            double fz = (z0 + (r + 0.5) * d) / st - 0.5 - b0; int j = (int) Math.floor(fz); cubic((float) (fz - j), kz);
            for (int c = 0; c < n; c++) {
                double fx = (x0 + (c + 0.5) * d) / st - 0.5 - a0; int i = (int) Math.floor(fx); cubic((float) (fx - i), kx);
                float s = 0;
                for (int q = 0; q < 4; q++) { int o = (j - 1 + q) * w + i - 1; s += kz[q] * (kx[0] * gh[o] + kx[1] * gh[o + 1] + kx[2] * gh[o + 2] + kx[3] * gh[o + 3]); }
                int near = (int) Math.round(fz) * w + (int) Math.round(fx), o = r * n + c;
                h[o] = s; wa[o] = gw[near]; ca[o] = gc[near];
            }
        }
        return new float[][]{h, wa, ca};
    }

    /** Catmull-Rom weights. */
    private static void cubic(float t, float[] k) {
        float t2 = t * t, t3 = t2 * t;
        k[0] = 0.5f * (-t3 + 2 * t2 - t); k[1] = 0.5f * (3 * t3 - 5 * t2 + 2); k[2] = 0.5f * (-3 * t3 + 4 * t2 + t); k[3] = 0.5f * (t3 - t2);
    }

    /** The blocks of the loaded chunks around the player: {height or NaN, water, leaves}. Server thread. */
    private static float[][] loaded(ServerLevel lv, int n, int d, double x0, double z0, int px, int pz) {
        float[] h = new float[n * n], w = new float[n * n], c = new float[n * n];
        Arrays.fill(h, Float.NaN);
        double sea = lv.getChunkSource().getGenerator().getSeaLevel(), k = WorldScale.k;
        int lo = Math.max(0, (int) ((px - LOADED_R - x0) / d)), hi = Math.min(n, (int) ((px + LOADED_R - x0) / d));
        int lz = Math.max(0, (int) ((pz - LOADED_R - z0) / d)), hz = Math.min(n, (int) ((pz + LOADED_R - z0) / d));
        var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int r = lz; r < hz; r++) {
            net.minecraft.world.level.chunk.LevelChunk ch = null; int cx = Integer.MIN_VALUE;
            int z = (int) Math.floor(z0 + (r + 0.5) * d);
            for (int q = lo; q < hi; q++) {
                int x = (int) Math.floor(x0 + (q + 0.5) * d);
                if (x >> 4 != cx) { cx = x >> 4; ch = lv.getChunkSource().getChunkNow(cx, z >> 4); }
                if (ch == null) continue;
                int y = ch.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), top = ch.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), i = r * n + q;
                h[i] = (float) ((y + 1 - sea) * k);
                if (top > y) c[i] = 1;
                else if (ch.getFluidState(pos.set(x, y, z)).is(net.minecraft.tags.FluidTags.WATER)) w[i] = 1;
            }
        }
        return new float[][]{h, w, c};
    }

    /** Real ground over the generator's, trunks and posts filtered out (middle of 3 x 3). */
    private static void overlay(float[][] g, float[][] b, int n) {
        float[] m = new float[9];
        for (int r = 1; r < n - 1; r++) for (int c = 1; c < n - 1; c++) {
            int i = r * n + c, k = 0;
            if (b[0][i] != b[0][i]) continue;
            for (int j = -1; j <= 1; j++) for (int e = -1; e <= 1; e++) { float v = b[0][i + j * n + e]; if (v == v) m[k++] = v; }
            Arrays.sort(m, 0, k);
            g[0][i] = m[(k - 1) / 2]; g[1][i] = b[1][i]; g[2][i] = b[2][i];
        }
    }

    // /arwen micro

    public static String info(ServerLevel lv, double x, double z) {
        if (!enabled) return "local weather is off (O > General)";
        WeatherState.Snapshot s = WeatherState.latest;
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        if (g == null) return "no weather here";
        MicroTile f = fine, c = coarse; MicroSky k = sky;
        if (k == null || f == null && c == null) return "local weather: working out the terrain";
        MicroSky.Local a = raw(g, x, z, new MicroSky.Local()), b = at(g, x, z, canopy(lv, x, z), true, new MicroSky.Local());
        return dev.mcweather.Units.text(String.format("here %.1f C (model cell %.1f C), dew point %.1f C (%.1f C), humidity %.0f%% (%.0f), wind %.1f m/s (%.1f) | height %+.1f K (%.1f K/km, ground %.0f m, model's %.0f m), cold air %+.1f K, sun and shade %+.1f K, walls %+.1f K, water %+.1f K, trees %+.1f K | shelter x%.2f, slope wind %+.1f m/s, canyon %.2f, sky %.0f%% | snow cover x%.2f | cold air collected %.0f%% | points every %s blocks%s",
                b.t, a.t, b.td, a.td, b.rh, a.rh, b.speed(), a.speed(), b.dAlt, 1000 * k.lapse(g, x, z), b.h, b.elev, b.dPool, b.dSun, b.dSky, b.dWater, b.dWood,
                b.factor, b.slopeWind, b.canyon, 100 * b.svf, snow(x, z), 100 * k.pool(x, z),
                f != null && f.weight(x, z) >= 1 ? String.valueOf((int) f.dx) : c != null ? String.valueOf((int) c.dx) : "?",
                String.format(" (hour's part %.1f ms per model frame)", skyNs / 1e6)));
    }
}
