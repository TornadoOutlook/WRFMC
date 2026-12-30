package dev.mcweather.client.far;

import dev.mcweather.ArwenWeather;
import dev.mcweather.client.CloudSettings;
import dev.mcweather.link.FloodMap;
import dev.mcweather.link.HailMap;
import dev.mcweather.link.SnowMap;
import dev.mcweather.link.WeatherState;
import dev.mcweather.wind.WindHistory;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class FarWeather {
    private FarWeather() {}

    public static volatile boolean active;
    private static volatile boolean broken;
    private static volatile WeakReference<FarRouter> router = new WeakReference<>(null);
    private static final ConcurrentHashMap<Long, Integer> DRAWN = new ConcurrentHashMap<>();
    private static final ArrayDeque<Long> QUEUE = new ArrayDeque<>();
    private static final ConcurrentHashMap<Long, Boolean> OUT = new ConcurrentHashMap<>();
    private static volatile long[] stale;
    private static volatile boolean scanning;
    private static ExecutorService pool;
    private static int tick, sinceScan, busy, outTicks;
    private static double bestFps = 1, load = 1;
    public static volatile long meshed, changed, asked;
    private static long loggedAsk;

    private static final int SCAN = 20 * 30, MAX_WAIT = 20 * 300;
    private static final int BATCH = 12, IN_FLIGHT = 96;

    static final FarOverlay.Weather WEATHER = new FarOverlay.Weather() {
        public boolean white(double x, double z) { return dev.mcweather.micro.Micro.snowDepth(x, z) >= 1f || HailMap.depthCm(x, z) >= 3f; }
        public boolean warm(double x, double z) {
            WeatherState.Snapshot s = WeatherState.latest;
            WeatherState.Grid g = s == null ? null : s.at(x, z);
            return g != null && g.sample("t2", x, z) > 275.15f;
        }
        public double flood(double x, double z) { return FloodMap.enabled && FloodMap.standing(x, z) >= 0.5 ? FloodMap.viewLevel(x, z) : Double.NaN; }
        public boolean mud(double x0, double z0, double w) { return FloodMap.enabled && FloodMap.muddy(x0, z0, w); }
        public double sea() { return dev.mcweather.link.WorldScale.sea(); }
        public float peak(double x, double z) { return dev.mcweather.wind.WindDamage.enabled ? WindHistory.viewPeak(x, z) : 0; }
    };

    public static void router(FarRouter r) { router = new WeakReference<>(r); DRAWN.clear(); OUT.clear(); ArwenWeather.LOG.info("far weather: following Voxy's far terrain"); }

    public static boolean on() { return active && !broken; }

    /** Voxy's mesh threads. */
    public static FarOverlay.Sample drawn(FarOverlay.Sample s, long key, int lvl, int sx, int sz) {
        s.take(WEATHER, lvl, sx, sz);
        if (s.sig == 0) DRAWN.remove(dev.mcweather.Keys.mix(key)); else DRAWN.put(dev.mcweather.Keys.mix(key), s.sig);
        OUT.remove(key); meshed++;
        return s;
    }

    /** Drawn plain (switched off). */
    public static void plain(long key) { if (!DRAWN.isEmpty()) DRAWN.remove(dev.mcweather.Keys.mix(key)); OUT.remove(key); }

    public static void fail(Throwable t) {
        if (!broken) ArwenWeather.LOG.warn("far weather: switched off, the far terrain is drawn without it", t);
        broken = true;
    }

    /** Voxy's section position: level, y, z, x packed. */
    static int lvl(long k) { return (int) (k >>> 60) & 15; }
    static int sx(long k) { return (int) (k << 36 >> 40); }
    static int sz(long k) { return (int) (k << 12 >> 40); }

    public static void tick(Minecraft mc) {
        FarRouter r = router.get();
        active = CloudSettings.farWeather && mc.level != null && mc.level.dimension() == Level.OVERWORLD && mc.hasSingleplayerServer();
        if (r == null || mc.level == null || mc.isPaused()) { QUEUE.clear(); return; }
        if (++tick % 20 == 0) gauge(mc);
        long[] st = stale;
        if (st != null) { stale = null; QUEUE.clear(); for (long k : st) QUEUE.add(k); }
        boolean quiet = load < 0.7;
        busy = QUEUE.isEmpty() || quiet ? 0 : busy + 1;
        if (!QUEUE.isEmpty() && OUT.size() < IN_FLIGHT) {
            outTicks = 0;
            int n = quiet ? BATCH : busy > MAX_WAIT && tick % 4 == 0 ? 1 : 0;
            for (int i = 0; i < n && !QUEUE.isEmpty(); i++) {
                long k = QUEUE.poll();
                OUT.put(k, true);
                int sig = active && !broken ? new FarOverlay.Sample().take(WEATHER, lvl(k), sx(k), sz(k)).sig : 0;
                if (sig == 0) DRAWN.remove(dev.mcweather.Keys.mix(k)); else DRAWN.put(dev.mcweather.Keys.mix(k), sig);
                r.arwen$remesh(k); asked++;
            }
        } else if (++outTicks > 100) { OUT.clear(); outTicks = 0; }
        if (++sinceScan >= SCAN && QUEUE.isEmpty() && !scanning) {
            sinceScan = 0; scanning = true;
            if (asked != loggedAsk) { loggedAsk = asked; ArwenWeather.LOG.info("far weather: {} sections redrawn so far, {} meshed, {} changed by weather, load {}", asked, meshed, changed, String.format("%.2f", load)); }
            if (pool == null) pool = Executors.newSingleThreadExecutor(q -> { Thread t = new Thread(q, "arwen-far-weather"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t; });
            double px = mc.player == null ? 0 : mc.player.getX(), pz = mc.player == null ? 0 : mc.player.getZ();
            pool.execute(() -> { try { stale = scan(r, px, pz); } catch (Throwable t) { fail(t); } finally { scanning = false; } });
        }
    }

    public static void rescan() { sinceScan = SCAN; }

    private static long[] scan(FarRouter r, double px, double pz) {
        long[] w = r.arwen$watched();
        boolean on = active && !broken;
        it.unimi.dsi.fastutil.longs.LongOpenHashSet have = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(w);
        DRAWN.keySet().removeIf(k -> !have.contains(dev.mcweather.Keys.plain(k)));
        FarOverlay.Sample s = new FarOverlay.Sample();
        // the same column of sections comes up once per height: sample it once
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap col = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        it.unimi.dsi.fastutil.longs.LongArrayList l = new it.unimi.dsi.fastutil.longs.LongArrayList();
        for (long k : w) {
            int sig = 0;
            if (on) {
                long c = k & ~(255L << 52);
                if (col.containsKey(c)) sig = col.get(c); else col.put(c, sig = s.take(WEATHER, lvl(k), sx(k), sz(k)).sig);
            }
            if (DRAWN.getOrDefault(dev.mcweather.Keys.mix(k), 0) != sig) l.add(k);
        }
        long[] a = l.toLongArray();
        double[] d = new double[a.length];
        Integer[] o = new Integer[a.length];
        for (int i = 0; i < a.length; i++) {
            double e = 32 << lvl(a[i]);
            d[i] = Math.hypot((sx(a[i]) + 0.5) * e - px, (sz(a[i]) + 0.5) * e - pz) / e; o[i] = i;
        }
        java.util.Arrays.sort(o, (x, y) -> Double.compare(d[x], d[y]));
        long[] out = new long[a.length];
        for (int i = 0; i < out.length; i++) out[i] = a[o[i]];
        return out;
    }

    /** 0 idle to 1 busy: CPU, server tick time, and how far the frame rate is below its usual. Smoothed over ~5 s. */
    private static void gauge(Minecraft mc) {
        double cpu = 0, mspt = 0;
        if (java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean b) cpu = Math.max(0, b.getCpuLoad());
        var srv = mc.getSingleplayerServer();
        if (srv != null) mspt = srv.getAverageTickTimeNanos() / 1e6;
        double fps = Math.max(1, mc.getFps());
        bestFps = Math.max(fps, bestFps * 0.99);                            // the usual rate here, forgotten over a minute or two
        double f = fps >= 0.75 * bestFps ? 0 : Math.min(1, (0.75 - fps / bestFps) * 4 + 0.7);
        double now = Math.max(Math.max(cpu, mspt / 50), f);
        load += (now - load) * 0.2;
    }
}
