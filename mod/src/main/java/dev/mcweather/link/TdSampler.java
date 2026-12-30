package dev.mcweather.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Terrain for a Terrain Diffusion world, read straight from its pipeline (reflection, no compile dependency).
 * Elevation comes in metres at 30 m native pixels; ground = mean over each sample's footprint, surface = max(ground,
 * 0), biome = TD's own classifier at the footprint centre. Work is done in tiles nearest the region centre first, one
 * inference call each, so chunk generation queued on TD's single inference thread interleaves.
 */
public final class TdSampler {
    private TdSampler() {}

    private static final String P = "com.github.xandergos.terraindiffusionmc.";
    private static Method getData, classify, requireMap, getScale;
    private static Field nativeRes, idMap;

    private static synchronized void bind() throws ReflectiveOperationException {
        if (getData != null) return;
        ClassLoader cl = TdSampler.class.getClassLoader();
        Class<?> ltp = Class.forName(P + "pipeline.LocalTerrainProvider", true, cl);
        Class<?> bc = Class.forName(P + "pipeline.BiomeClassifier", true, cl);
        Class<?> bs = Class.forName(P + "world.TerrainDiffusionBiomeSource", true, cl);
        Class<?> wsm = Class.forName(P + "world.WorldScaleManager", true, cl);
        getScale = wsm.getMethod("getCurrentScale");
        nativeRes = ltp.getDeclaredField("NATIVE_RESOLUTION"); nativeRes.setAccessible(true);
        classify = bc.getMethod("classify", float[].class, float[].class, int.class, int.class, float[].class, int.class, int.class, float.class);
        requireMap = bs.getDeclaredMethod("requireBiomeIdMap"); requireMap.setAccessible(true);
        idMap = bs.getDeclaredField("biomeIdMap"); idMap.setAccessible(true);
        getData = ltp.getMethod("getPipelineData", int.class, int.class, int.class, int.class, boolean.class);
    }

    public static int scale() {
        try { bind(); return (int) getScale.invoke(null); }
        catch (ReflectiveOperationException | RuntimeException e) {
            ArwenWeather.LOG.warn("TD scale unavailable, assuming 2", e); return 2;
        }
    }

    /** float[][]{elev, climate} for native rows i1..i2 (z) and columns j1..j2 (x), exclusive. */
    private static float[][] data(int i1, int j1, int i2, int j2, boolean climate) throws Exception {
        try { return (float[][]) getData.invoke(null, i1, j1, i2, j2, climate); }
        catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        }
    }

    /** Is this a world of Terrain Diffusion? */
    public static boolean is(BiomeSource s) { return s.getClass().getName().equals(P + "world.TerrainDiffusionBiomeSource"); }

    private static boolean climateOff;
    /** Leaving a world interrupts what is being worked out; that says nothing about the next world. */
    static boolean interrupted(Throwable e) { for (int i = 0; e != null && i < 9; i++, e = e.getCause()) if (e instanceof InterruptedException) return true; return false; }
    private static int misses;
    private static boolean lasting(Throwable e) {
        if (interrupted(e)) return false;
        while (e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null) e = e.getCause();
        return e instanceof ReflectiveOperationException || e instanceof LinkageError || ++misses >= 3;
    }
    private static float[] unknown(Throwable e) {
        if (lasting(e)) { climateOff = true; ArwenWeather.LOG.warn("no climate for structures, they are built everywhere", e); }
        else if (!interrupted(e)) ArwenWeather.LOG.warn("no climate for a structure this time: {}", e.toString());
        return null;
    }
    /**
     * {height (m), mean temperature of the year (C), its seasonal spread (K), rain (mm a year)} at a block, null when
     * not known. Any thread.
     */
    public static float[] climateAt(int x, int z) {
        if (climateOff) return null;
        try {
            bind();
            int s = Math.max(1, (int) getScale.invoke(null)), i = Math.floorDiv(z, s), j = Math.floorDiv(x, s);
            float[][] d = data(i, j, i + 1, j + 1, true);
            return d[1] == null || d[1].length < 5 ? null : new float[]{d[0][0], d[1][0], d[1][1] / 100, d[1][2]};
        } catch (Exception | LinkageError e) { return unknown(e); }
    }

    private static final int CC = 256, CT = 16;
    private static final Map<String, float[][]> COARSE = new java.util.concurrent.ConcurrentHashMap<>();
    private static Method getCoarse, getSeed; private static Field cdata;

    public static float[] wideClimateAt(int x, int z, int di, int dj) {
        if (climateOff) return null;
        try {
            bind();
            if (cdata == null) {
                ClassLoader cl = TdSampler.class.getClassLoader(); Class<?> ltp = Class.forName(P + "pipeline.LocalTerrainProvider", true, cl);
                getCoarse = ltp.getMethod("getPipelineCoarse", int.class, int.class, int.class, int.class); getSeed = ltp.getMethod("getSeed");
                Field f = Class.forName(P + "infinitetensor.FloatTensor", true, cl).getDeclaredField("data"); f.setAccessible(true); cdata = f;
            }
            int s = Math.max(1, (int) getScale.invoke(null)), i = Math.floorDiv(Math.floorDiv(z, s), CC) + di, j = Math.floorDiv(Math.floorDiv(x, s), CC) + dj;
            int a = Math.floorDiv(i, CT), b = Math.floorDiv(j, CT); String k = getSeed.invoke(null) + dev.mcweather.synop.Continent.tag() + "/" + a + "/" + b;
            float[][] m = COARSE.get(k);
            if (m == null) {
                float[] d = (float[]) cdata.get(getCoarse.invoke(null, a * CT, b * CT, a * CT + CT, b * CT + CT)); int n = CT * CT; m = new float[n][];
                for (int q = 0; q < n; q++) { float w = Math.max(1e-6f, d[6 * n + q]), e = d[q] / w; m[q] = new float[]{e * Math.abs(e), d[2 * n + q] / w, d[3 * n + q] / w / 100, d[4 * n + q] / w}; }
                if (COARSE.size() > 400) COARSE.clear();
                COARSE.put(k, m);
            }
            return m[Math.floorMod(i, CT) * CT + Math.floorMod(j, CT)];
        } catch (Exception | LinkageError e) { return unknown(e); }
    }

    // The coarse way
    private static Method submit, slice, climate;
    private static Field instance, pipeline, latents, tdata;
    private static boolean coarseOff;

    private static void bindCoarse() throws ReflectiveOperationException {
        if (submit != null) return;
        ClassLoader cl = TdSampler.class.getClassLoader();
        Class<?> ltp = Class.forName(P + "pipeline.LocalTerrainProvider", true, cl), wp = Class.forName(P + "pipeline.WorldPipeline", true, cl),
                it = Class.forName(P + "infinitetensor.InfiniteTensor", true, cl), ft = Class.forName(P + "infinitetensor.FloatTensor", true, cl);
        instance = ltp.getDeclaredField("INSTANCE"); instance.setAccessible(true);
        pipeline = ltp.getDeclaredField("pipeline"); pipeline.setAccessible(true);
        latents = wp.getDeclaredField("latents"); latents.setAccessible(true);
        tdata = ft.getDeclaredField("data"); tdata.setAccessible(true);
        slice = it.getDeclaredMethod("getSlice", int[].class, int[].class); slice.setAccessible(true);
        climate = wp.getDeclaredMethod("computeClimate", int.class, int.class, int.class, int.class, float[].class, int.class, int.class); climate.setAccessible(true);
        Method m = ltp.getDeclaredMethod("submitToInferenceThread", java.util.concurrent.Callable.class); m.setAccessible(true); submit = m;
    }

    private static final int LC = 8;
    private static final float LOW_STD = 38.6f, LOW_MEAN = -31.4f;

    /** Like data(), without the 30 m detail: the 240 m heights, interpolated. */
    private static float[][] coarseData(int i1, int j1, int i2, int j2) throws Exception {
        bindCoarse();
        java.util.concurrent.Callable<float[][]> job = () -> {
            Object wp = pipeline.get(instance.get(null));
            int a0 = Math.floorDiv(i1, LC) - 1, b0 = Math.floorDiv(j1, LC) - 1, a1 = Math.floorDiv(i2 - 1, LC) + 2, b1 = Math.floorDiv(j2 - 1, LC) + 2;
            int n = a1 - a0, m = b1 - b0, h = i2 - i1, w = j2 - j1, np = n * m;
            float[] d = (float[]) tdata.get(slice.invoke(latents.get(wp), new int[]{0, a0, b0}, new int[]{6, a1, b1})), low = new float[np], e = new float[h * w];
            if (d.length < 6 * np) throw new IllegalStateException("latents: " + d.length + " values for 6x" + n + "x" + m);
            for (int q = 0; q < np; q++) low[q] = (d[5 * np + q] > 1e-6f ? d[4 * np + q] / d[5 * np + q] : 0) * LOW_STD + LOW_MEAN;
            for (int r = 0; r < h; r++) {
                float y = (i1 + r + 0.5f) / LC - 0.5f - a0; int ya = Math.max(0, Math.min(n - 2, (int) Math.floor(y))); y -= ya;
                for (int c = 0; c < w; c++) {
                    float x = (j1 + c + 0.5f) / LC - 0.5f - b0; int xa = Math.max(0, Math.min(m - 2, (int) Math.floor(x))); x -= xa;
                    int q = ya * m + xa;
                    float v = (1 - y) * ((1 - x) * low[q] + x * low[q + 1]) + y * ((1 - x) * low[q + m] + x * low[q + m + 1]);
                    e[r * w + c] = v * Math.abs(v);
                }
            }
            dev.mcweather.synop.Continent.rugged(e, i1, j1, i2, j2);
            return new float[][]{e, (float[]) climate.invoke(wp, i1, j1, i2, j2, e, h, w)};
        };
        try { return (float[][]) submit.invoke(null, job); }
        catch (java.lang.reflect.InvocationTargetException x) { throw x.getCause() instanceof Exception y ? y : x; }
    }

    private static final int TILE = Integer.getInteger("arwen.tdTile", 128);

    /** A few tries with backoff: chunk generation shares the GPU and a session can fail to allocate transiently. */
    private static float[][] dataRetry(int i1, int j1, int i2, int j2, boolean coarse) throws Exception {
        if (coarse && !coarseOff) try { return coarseData(i1, j1, i2, j2); }
        catch (Exception | LinkageError e) {
            if (interrupted(e)) throw e;
            coarseOff = lasting(e); ArwenWeather.LOG.warn("TD coarse terrain unavailable, using the full detail{}", coarseOff ? "" : " this time", e);
        }
        for (int a = 0; ; a++) {
            try { return data(i1, j1, i2, j2, true); }
            catch (Exception e) {
                if (a >= 2 || interrupted(e)) throw e;
                ArwenWeather.LOG.warn("TD terrain tile failed ({}), retry in {} s", e.toString(), 5 << a);
                Thread.sleep(5000L << a);
            }
        }
    }

    /** Edge-replicated (h+2) x (w+2) copy, the neighbourhood the biome classifier wants. */
    private static float[] pad(float[] e, int h, int w) {
        int W = w + 2; float[] p = new float[(h + 2) * W];
        for (int r = -1; r <= h; r++) {
            int rr = Math.max(0, Math.min(h - 1, r));
            for (int c = -1; c <= w; c++) p[(r + 1) * W + c + 1] = e[rr * w + Math.max(0, Math.min(w - 1, c))];
        }
        return p;
    }

    /** Native pixel index range [lo, hi) covered by block interval [a, b). */
    private static int pxLo(double a, int s) { return (int) Math.floor(a / s); }
    private static int pxHi(double a, double b, int s) { return Math.max(pxLo(a, s) + 1, (int) Math.floor(b / s)); }

    /** req in blocks: x0, z0, dx, n, sub. Shorts out: ground/surface in metres, biome = index into head.biomes. */
    @SuppressWarnings("unchecked")
    public static synchronized TerrainSampler.Result sample(ServerLevel level, JsonObject req) throws Exception {
        bind();
        long t0 = System.nanoTime();
        int n = req.get("n").getAsInt(), sub = req.get("sub").getAsInt();
        double dx = req.get("dx").getAsDouble(), x0 = req.get("x0").getAsDouble(), z0 = req.get("z0").getAsDouble();
        int side = n * sub, s = Math.max(1, (int) getScale.invoke(null));
        double step = dx / sub;
        float res = nativeRes.getFloat(null);
        BiomeSource src = level.getChunkSource().getGenerator().getBiomeSource();
        requireMap.invoke(src);
        Map<Short, Holder<Biome>> tdBiomes = (Map<Short, Holder<Biome>>) idMap.get(src);

        short[] ground = new short[side * side], surface = new short[side * side], biome = new short[side * side];
        // TD climate at the footprint centre: sea-level temperature (0.01 C) and lapse rate (1e-5 K/m)
        short[] tsl = new short[side * side], lapse = new short[side * side], rain = new short[side * side];      // rain: mm a year
        boolean hasClim = true;
        Map<Short, Integer> ids = new HashMap<>();
        List<Holder<Biome>> order = new ArrayList<>();

        double fp = step / s;                                     // footprint in native px
        boolean coarse = req.has("coarse") && req.get("coarse").getAsBoolean();
        int ts = Math.max(1, Math.min(side, (int) Math.round((coarse ? 4 * TILE : TILE) / Math.max(fp, 1e-6))));
        int nt = (side + ts - 1) / ts;
        List<int[]> tiles = new ArrayList<>();
        for (int a = 0; a < nt; a++) for (int b = 0; b < nt; b++) tiles.add(new int[]{a, b});
        double mid = (nt - 1) / 2.0;
        tiles.sort((p, q) -> Double.compare(Math.hypot(p[0] - mid, p[1] - mid), Math.hypot(q[0] - mid, q[1] - mid)));

        long px = 0, tInf = 0; int done = 0;
        for (int[] t : tiles) {
            int r0 = t[0] * ts, r1 = Math.min(side, r0 + ts), c0 = t[1] * ts, c1 = Math.min(side, c0 + ts);
            int i1 = pxLo(z0 + r0 * step, s), i2 = pxHi(z0 + (r1 - 1) * step, z0 + r1 * step, s);
            int j1 = pxLo(x0 + c0 * step, s), j2 = pxHi(x0 + (c1 - 1) * step, x0 + c1 * step, s);
            int hh = i2 - i1, ww = j2 - j1;
            long ti = System.nanoTime();
            float[][] d = dataRetry(i1, j1, i2, j2, coarse);
            float[] padded = pad(d[0], hh, ww);
            short[] cls = (short[]) classify.invoke(null, d[0], d[1], i1, j1, padded, hh, ww, res);
            tInf += System.nanoTime() - ti;
            px += (long) hh * ww;
            if (++done % 25 == 0) ArwenWeather.LOG.info("TD terrain {}/{} tiles, {} s", done, tiles.size(), (System.nanoTime() - t0) / 1_000_000_000L);
            float[] e = d[0], cl = d[1];
            int np = hh * ww;
            boolean clim = cl != null && cl.length >= 5 * np;
            if (!clim) hasClim = false;
            for (int r = r0; r < r1; r++) {
                double za = z0 + r * step, zb = za + step;
                int a1 = pxLo(za, s) - i1, a2 = pxHi(za, zb, s) - i1, am = pxLo((za + zb) / 2, s) - i1;
                for (int c = c0; c < c1; c++) {
                    double xa = x0 + c * step, xb = xa + step;
                    int b1 = pxLo(xa, s) - j1, b2 = pxHi(xa, xb, s) - j1, bm = pxLo((xa + xb) / 2, s) - j1;
                    double sum = 0; int cnt = 0;
                    for (int a = Math.max(0, a1); a < Math.min(hh, a2); a++)
                        for (int b = Math.max(0, b1); b < Math.min(ww, b2); b++) { sum += e[a * ww + b]; cnt++; }
                    double m = cnt > 0 ? sum / cnt : 0;
                    short id = cls[Math.min(hh - 1, Math.max(0, am)) * ww + Math.min(ww - 1, Math.max(0, bm))];
                    Integer k = ids.get(id);
                    if (k == null) {
                        k = order.size(); ids.put(id, k);
                        Holder<Biome> hb = tdBiomes.get(id);
                        if (hb == null) hb = tdBiomes.values().iterator().next();
                        order.add(hb);
                    }
                    int i = r * side + c;
                    short g = (short) Math.round(Math.max(-12000, Math.min(12000, m)));
                    ground[i] = g; surface[i] = (short) Math.max(g, 0); biome[i] = (short) (int) k;
                    if (clim) {
                        int q = Math.min(hh - 1, Math.max(0, am)) * ww + Math.min(ww - 1, Math.max(0, bm));
                        // TD: T = sea-level baseline + lapse * max(0, elev) (WorldPipeline.computeClimate)
                        float lr = cl[4 * np + q], tb = cl[q] - lr * Math.max(0f, e[q]);
                        tsl[i] = (short) Math.round(Math.max(-9000f, Math.min(9000f, tb * 100f)));
                        lapse[i] = (short) Math.round(Math.max(-3000f, Math.min(3000f, lr * 1e5f)));
                        rain[i] = (short) Math.round(Math.max(0f, Math.min(20000f, cl[2 * np + q])));
                    }
                }
            }
        }

        JsonArray biomes = new JsonArray();
        for (Holder<Biome> hb : order) {
            JsonObject o = new JsonObject();
            o.addProperty("name", hb.unwrapKey().map(k -> k.identifier().toString()).orElse("unknown"));
            o.addProperty("temp", hb.value().getBaseTemperature());
            o.addProperty("downfall", TerrainSampler.downfall(hb.value()));
            o.addProperty("precip", hb.value().hasPrecipitation());
            biomes.add(o);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        JsonObject head = new JsonObject();
        head.add("id", req.get("id"));
        head.addProperty("n", n);
        head.addProperty("sub", sub);
        head.addProperty("unit", "m");
        if (coarse && !coarseOff) head.addProperty("coarse", true);
        head.add("biomes", biomes);
        head.addProperty("ms", ms);
        if (!req.has("quiet")) ArwenWeather.LOG.info((coarse && !coarseOff ? "coarse " : "") + "TD terrain {}x{} samples, {} tiles, {} Mpx native in {} ms (inference {} ms, {} kpx/s)",
                side, side, tiles.size(), px / 1_000_000.0, ms, tInf / 1_000_000, tInf > 0 ? px * 1_000_000L / tInf : 0);
        java.util.Map<String, short[]> climate = hasClim ? Map.of("tsl", tsl, "lapse", lapse, "rain", rain) : Map.of();
        if (!hasClim) ArwenWeather.LOG.warn("TD climate planes missing; sidecar falls back to biome temperatures");
        return new TerrainSampler.Result(head, ground, surface, biome, side, climate);
    }

    /** /arwen tdbench n: n x n km square around spawn at 300 m samples (sub 1). */
    public static String bench(ServerLevel level, int km) throws Exception {
        double h = WorldScale.h, dxm = 300.0;
        int n = Math.max(1, (int) Math.round(km * 1000 / dxm));
        var pos = level.getRespawnData().pos();
        JsonObject req = new JsonObject();
        req.addProperty("id", 0); req.addProperty("n", n); req.addProperty("sub", 1);
        req.addProperty("dx", dxm / h);
        req.addProperty("x0", pos.getX() - n * dxm / h / 2); req.addProperty("z0", pos.getZ() - n * dxm / h / 2);
        TerrainSampler.Result r = sample(level, req);
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE, land = 0;
        for (short g : r.ground()) { lo = Math.min(lo, g); hi = Math.max(hi, g); if (g > 0) land++; }
        return String.format("tdbench %d km (%dx%d @ 300 m): %s ms | elev %d..%d m | land %.0f%% | biomes %d",
                km, n, n, r.head().get("ms"), lo, hi, 100.0 * land / (n * n), r.head().getAsJsonArray("biomes").size());
    }
}
