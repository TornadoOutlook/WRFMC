package dev.mcweather.client;

import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import dev.mcweather.link.TdSampler;
import dev.mcweather.link.TerrainSampler;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Heights for the elevation map: the world's own terrain, not the model's smoothed one. The whole domain comes from
 * the sidecar at a third of the outer grid ({@link WeatherState#terrain}); a zoomed-in view is sampled from the world
 * generator in the background, down to its own resolution. Metres above the sea, negative = water depth.
 */
final class TerrainDetail {
    private TerrainDetail() {}

    private static final int N = 512;
    private static final double MAX_KM = 45;
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-mapterrain"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t;
    });
    private static volatile WeatherState.Grid tile;
    private static volatile boolean busy;
    private static volatile long world;
    private static double wx, wz, ws; private static long still;

    static boolean busy() { return busy; }
    /** Changes whenever the heights do. */
    static Object version() { return tile != null ? tile : WeatherState.terrain; }

    /** Called each frame while the elevation map shows [x0, x0 + span): once the view rests, sample it finely. */
    static void want(double x0, double z0, double span) {
        var srv = Minecraft.getInstance().getSingleplayerServer();
        if (srv == null) return;
        long seed = srv.overworld().getSeed() * 31 + dev.mcweather.synop.Continent.tag().hashCode();
        if (seed != world) { world = seed; tile = null; }
        long now = System.currentTimeMillis();
        if (x0 != wx || z0 != wz || span != ws) { wx = x0; wz = z0; ws = span; still = now; return; }
        WeatherState.Grid t = tile;
        if (busy || now - still < 350 || span * WorldScale.h > MAX_KM * 1000) return;
        if (t != null && x0 >= t.x0() - 1 && z0 >= t.z0() - 1 && x0 + span <= t.x0() + t.n() * t.dx() + 1
                && z0 + span <= t.z0() + t.n() * t.dx() + 1 && t.n() * t.dx() < 1.9 * span) return;
        busy = true;
        double m = span * 0.15, sx = x0 - m, sz = z0 - m, dx = (span + 2 * m) / N;
        EXEC.execute(() -> {
            try {
                JsonObject q = new JsonObject();
                q.addProperty("id", -1); q.addProperty("n", N); q.addProperty("sub", 1);
                q.addProperty("dx", dx); q.addProperty("x0", sx); q.addProperty("z0", sz);
                var lv = srv.overworld();
                TerrainSampler.Result r = WorldScale.td ? TdSampler.sample(lv, q) : TerrainSampler.sample(lv, q);
                double sea = WorldScale.td ? 0 : lv.getChunkSource().getGenerator().getSeaLevel(), k = WorldScale.td ? 1 : WorldScale.k;
                float[] h = new float[N * N];
                for (int i = 0; i < h.length; i++) {
                    int g = r.ground()[i], s = r.surface()[i];
                    h[i] = (float) (s > g ? -Math.max(1, (s - g) * k) : Math.max(0.6, (g - sea) * k));
                }
                if (seed == world) tile = new WeatherState.Grid(-1, N, dx, sx, sz, Map.of("h", h), null);
            } catch (Throwable e) { ArwenWeather.LOG.warn("map terrain", e); still = System.currentTimeMillis() + 10_000; }
            finally { busy = false; }
        });
    }

    /** Finest height known at a block position; NaN where there is none. */
    static float height(WeatherState.Snapshot s, double x, double z) {
        WeatherState.Grid t = tile, w = WeatherState.terrain;
        if (t != null && inside(t, x, z)) return t.sample("h", x, z);
        if (w != null && inside(w, x, z)) return w.sample("h", x, z);
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        return g == null ? Float.NaN : g.sample("elev", x, z);
    }

    private static boolean inside(WeatherState.Grid g, double x, double z) {
        double h = g.dx() / 2, e = g.n() * g.dx() - h;
        return x - g.x0() >= h && z - g.z0() >= h && x - g.x0() <= e && z - g.z0() <= e;
    }

    /** Colour by height, relief shading lit from the north-west, contour lines at a spacing that suits the view. */
    static int[] pixels(WeatherState.Snapshot s, double x0, double z0, double span, int res) {
        float[] h = new float[(res + 2) * (res + 2)];
        int w = res + 2;
        double p = span / res, m = p * WorldScale.h;
        java.util.stream.IntStream.range(0, w).parallel().forEach(j -> { for (int i = 0; i < w; i++) {
            double x = x0 + (i - 0.5) * p, z = z0 + (j - 0.5) * p;
            h[j * w + i] = s.at(x, z) == null ? Float.NaN : height(s, x, z);
        } });
        double km = span * WorldScale.h / 1000;
        float iso = km > 90 ? 500 : km > 40 ? 250 : km > 15 ? 100 : km > 6 ? 50 : 20;
        double ex = Math.clamp(0.9 * Math.cbrt(m / 60), 0.8, 2.6);
        int[] out = new int[res * res];
        java.util.stream.IntStream.range(0, res).parallel().forEach(j -> { for (int i = 0; i < res; i++) {
            int q = (j + 1) * w + i + 1;
            float v = h[q];
            if (Float.isNaN(v)) { out[j * res + i] = 0xFF101014; continue; }
            float l = h[q - 1], r = h[q + 1], u = h[q - w], d = h[q + w];
            int c;
            if (v <= 0.5f) {
                float t = (float) Math.min(1, Math.sqrt(Math.max(0, -v) / 3000));
                c = WeatherMapScreen.ramp(t, 0xFF5C9CC8, 0xFF2F6CA4, 0xFF1E4A7A, 0xFF0E2448);
            } else c = WeatherMapScreen.colour(WeatherMapScreen.Layer.ELEV, v);
            if (!Float.isNaN(l) && !Float.isNaN(r) && !Float.isNaN(u) && !Float.isNaN(d)) {
                double k = v <= 0.5f ? 0.35 * ex : ex;
                double gx = (r - l) / (2 * m) * k, gz = (d - u) / (2 * m) * k;
                double sh = (0.5 * gx + 0.5 * gz + 0.7071) / Math.sqrt(1 + gx * gx + gz * gz) / 0.7071;
                c = shade(c, Math.clamp(sh, 0.35, 1.45));
                boolean coast = v > 0.5f != r > 0.5f || v > 0.5f != d > 0.5f;
                if (coast) c = WeatherMapScreen.over(0xB0102030, c);
                else if (v > 0.5f) {
                    int a = (int) Math.floor(v / iso), b = (int) Math.floor(r / iso), e = (int) Math.floor(d / iso);
                    if (a != b || a != e) c = WeatherMapScreen.over(Math.floorMod(Math.max(a, Math.max(b, e)), 5) == 0 ? 0x90201408 : 0x40201408, c);
                }
            }
            out[j * res + i] = c;
        } });
        return out;
    }

    private static int shade(int c, double f) {
        int out = 0xFF000000;
        for (int sh = 0; sh <= 16; sh += 8) {
            double v = (c >> sh) & 255;
            v = f <= 1 ? v * f : v + (255 - v) * (f - 1) * 0.6;
            out |= (int) Math.round(v) << sh;
        }
        return out;
    }
}
