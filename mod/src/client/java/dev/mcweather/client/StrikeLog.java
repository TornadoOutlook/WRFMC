package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.strike.Strikes;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.util.RandomSource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Every lightning flash of the last model hour, for the map's lightning tab: cloud-to-ground strikes near the player
 * come from the server (with what they hit and who they hurt), the far ones and the in-cloud flashes from
 * ClientLightning, which decides those on its own.
 */
public final class StrikeLog {
    private StrikeLog() {}

    public enum Kind { NEG_CG("ground, negative"), POS_CG("ground, positive"), IC("cloud to cloud");
        final String label; Kind(String l) { label = l; } }

    /** kA signed for ground strikes; model seconds; wall clock ms; server = details are real (target, hits). */
    public record Strike(Kind kind, double x, double y, double z, float kA, double modelS, String iso, long wallMs,
                         String target, String hits, boolean server) {}

    private static final RandomSource RNG = RandomSource.create();
    static final double KEEP_S = 3600, HOLD_S = 3 * 3600;
    private static final int CAP = 18000;
    private static final Deque<Strike> LOG = new ArrayDeque<>();
    private static double lastNow = Double.NaN;

    /** Last server strike, for the bolt's flash strength (the packet arrives just before the bolt's thunder tick). */
    static volatile Strike lastServer;

    /**
     * Brightness factor of a bolt at (x, z) from the server strike's peak current: (|kA| / 30)^0.35, 1 when unknown.
     */
    public static float ampNear(double x, double z) {
        Strike s = lastServer;
        if (s == null || System.currentTimeMillis() - s.wallMs > 2500 || Math.hypot(s.x - x, s.z - z) > 8) return 1f;
        return (float) Math.max(0.6, Math.min(2.2, Math.pow(Math.abs(s.kA) / 30.0, 0.35)));
    }

    public static void init() {
        dev.mcweather.strike.FarStrikes.told = StrikeLog::done;
        ClientPlayNetworking.registerGlobalReceiver(Strikes.Strike.TYPE, (p, ctx) -> ctx.client().execute(() -> {
            Kind k = p.kA() > 0 ? Kind.POS_CG : Kind.NEG_CG;
            Strike s = new Strike(k, p.x(), p.y(), p.z(), p.kA(), now(), WeatherState.modelTime, System.currentTimeMillis(), p.target(), p.hits(), true);
            lastServer = s;
            if (Boolean.getBoolean("arwen.devShots")) dev.mcweather.ArwenWeather.LOG.info("strike {} kA at {} {} {}: {} | {}", p.kA(), p.x(), p.y(), p.z(), p.target(), p.hits());
            add(s);
        }));
    }

    static double now() {
        WeatherState.Snapshot s = ClientWeather.active ? ClientWeather.snap() : null;
        if (s == null) return Double.isFinite(lastNow) ? lastNow : 0;
        double rate = Double.isFinite(WeatherState.rateNow) && WeatherState.rateNow >= 0 ? WeatherState.rateNow
                : Double.isFinite(WeatherState.achieved) && WeatherState.achieved >= 0 ? WeatherState.achieved : 1.0;
        if (WeatherState.lastTimeNanos != 0 && System.nanoTime() - WeatherState.lastTimeNanos > 2_000_000_000L) rate = 0;
        double t = s.modelSeconds() + rate * Math.min(30.0, (System.nanoTime() - s.receivedNanos()) * 1e-9);
        if (Double.isFinite(lastNow) && t < lastNow && t > lastNow - 60) t = lastNow;
        return t;
    }

    static final double POS_SHARE = 0.1;
    static float groundKA(boolean pos, double n) {
        double a = Math.min(pos ? 300 : 250, Math.max(3, (pos ? 45 : 30) * Math.exp((pos ? 0.8 : 0.6) * n)));
        return (float) (pos ? a : -a);
    }

    static float cloudKA(double n) { return (float) Math.min(150, Math.max(2, 10 * Math.exp(0.6 * n))); }

    static void client(boolean ic, double x, double y, double z, float rain) {
        float kA;
        Kind k;
        if (ic) { k = Kind.IC; kA = cloudKA(RNG.nextGaussian()); }
        else {
            boolean pos = RNG.nextDouble() < POS_SHARE;
            k = pos ? Kind.POS_CG : Kind.NEG_CG; kA = groundKA(pos, RNG.nextGaussian());
        }
        boolean real = !ic && net.minecraft.client.Minecraft.getInstance().hasSingleplayerServer();
        if (real && Double.isFinite(x) && Double.isFinite(z)) dev.mcweather.strike.FarStrikes.add(x, z, kA, rain);
        add(new Strike(k, x, y, z, kA, now(), WeatherState.modelTime, System.currentTimeMillis(),
                ic ? "inside the cloud" : real ? NOT_YET : "ground (far)", "", false));
    }
    private static final String NOT_YET = "ground, land not loaded: what it did shows when you get there";

    private static synchronized void done(dev.mcweather.strike.FarStrikes.Done d) {
        List<Strike> all = new ArrayList<>(LOG); boolean found = false;
        for (int i = all.size() - 1; i >= 0 && !found; i--) {
            Strike s = all.get(i);
            if (s.server || s.kind == Kind.IC || s.kA != d.kA() || (int) Math.floor(s.x) != d.x() || (int) Math.floor(s.z) != d.z()) continue;
            all.set(i, new Strike(s.kind, d.at().x(), d.at().y(), d.at().z(), s.kA, s.modelS, s.iso, s.wallMs, d.at().target(), d.at().hits(), true)); found = true;
        }
        if (found) { LOG.clear(); LOG.addAll(all); }
    }

    private static synchronized void add(Strike s) {
        trim(s.modelS);
        LOG.addLast(s);
        StrikeMap.logged(s);
        while (LOG.size() > CAP) LOG.removeFirst();
    }

    private static void trim(double t) {
        if (Double.isFinite(lastNow) && t < lastNow - 60) LOG.clear();
        lastNow = t;
        while (!LOG.isEmpty() && LOG.peekFirst().modelS < t - HOLD_S) LOG.removeFirst();
    }

    /** Strikes of the last model hour, oldest first. */
    static synchronized List<Strike> recent() {
        double t = now(); trim(t);
        return at(t);
    }

    /** Strikes of the hour before model second t, oldest first. */
    static synchronized List<Strike> at(double t) {
        List<Strike> o = new ArrayList<>();
        for (Strike s : LOG) if (s.modelS >= t - KEEP_S && s.modelS <= t + 1) o.add(s);
        return o;
    }

    static void dev(double x, double z, float kA) { dev.mcweather.strike.FarStrikes.add(x, z, kA, 0); add(new Strike(kA > 0 ? Kind.POS_CG : Kind.NEG_CG, x, 0, z, kA, now(), WeatherState.modelTime, System.currentTimeMillis(), NOT_YET, "", false)); }
    static synchronized String devLast() { StringBuilder b = new StringBuilder(); for (Strike s : LOG) if (s.kind != Kind.IC) b.append(String.format(" [%.0f %.0f %.0f %.0f kA %s %s]", s.x, s.y, s.z, s.kA, s.target, s.hits)); return b.toString(); }

    static synchronized void clear() { LOG.clear(); }

    private static double offset = Double.NaN;
    private static String iso = "";
    /** Client thread, every tick. */
    static void clock() {
        WeatherState.Snapshot s = WeatherState.latest;
        if (s == null) { offset = Double.NaN; iso = ""; return; }
        String t = WeatherState.modelTime;
        if (t.equals(iso)) return;
        double o;
        try { o = java.time.LocalDateTime.parse(t).toEpochSecond(java.time.ZoneOffset.UTC) - s.modelSeconds(); } catch (RuntimeException e) { return; }
        iso = t;
        double by = o - offset; offset = o;
        if (Math.abs(by) > 300) { moved(by); StrikeMap.moved(by); }
    }

    static synchronized void moved(double by) {
        if (by < 0 || by >= HOLD_S) { LOG.clear(); return; }
        List<Strike> old = new ArrayList<>(LOG); LOG.clear();
        for (Strike s : old) LOG.addLast(new Strike(s.kind, s.x, s.y, s.z, s.kA, s.modelS - by, s.iso, s.wallMs, s.target, s.hits, s.server));
        if (Double.isFinite(lastNow)) while (!LOG.isEmpty() && LOG.peekFirst().modelS < lastNow - HOLD_S) LOG.removeFirst();
    }
}
