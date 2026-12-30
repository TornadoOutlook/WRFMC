package dev.mcweather.body;

import dev.mcweather.link.Hail;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import dev.mcweather.micro.Micro;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelData;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * How loud the weather is at a bed, in dB(A): wind, rain and hail outside less what walls, panes, doors and earth
 * keep out, and the thunder of the flashes around. Too loud and nobody falls asleep there, neither players nor
 * villagers nor foxes; who sleeps wakes up. Overworld, server thread only.
 */
public final class Noise {
    private Noise() {}

    static final double SLEEP = 48, WAKE = 51, THUNDER = 60;
    private static final double OFTEN = 0.2;                                // claps that loud per minute of the weather
    private static final int STRIKE_TICKS = 1200;                            // a strike just heard keeps one awake for a minute
    private record Hit(double x, double z, int tick) {}
    private static final ArrayDeque<Hit> HITS = new ArrayDeque<>();
    /** steady dB, claps per minute, what is the loudest. */
    record Level(double db, double claps, String what) {
        boolean loud(boolean asleep) { return db > (asleep ? WAKE : SLEEP) || claps > OFTEN; }
        String cause() { return claps > OFTEN ? "thunder" : what; }
    }
    private record Kept(int tick, Level l) {}
    private static final Map<Long, Kept> KEPT = new HashMap<>();
    private static int now;

    public static void init() {
        EntitySleepEvents.ALLOW_SLEEPING.register((p, bed) -> {
            if (!(p instanceof ServerPlayer sp) || sp.isCreative()) return null;
            Level v = at(sp.level(), bed);
            if (v == null || !v.loud(false)) return null;
            sp.setRespawnPosition(new ServerPlayer.RespawnConfig(new LevelData.RespawnData(GlobalPos.of(sp.level().dimension(), bed), sp.getYRot(), sp.getXRot()), false), true);
            return new Player.BedSleepingProblem(Component.translatable("arwenweather.sleep." + v.cause()));
        });
    }

    public static void clear() { HITS.clear(); KEPT.clear(); }

    /** A strike on the ground (blocks). */
    public static void struck(double x, double z) { HITS.add(new Hit(x, z, now)); if (HITS.size() > 200) HITS.poll(); KEPT.clear(); }

    static void tick(MinecraftServer s, int tick) {
        now = tick;
        while (!HITS.isEmpty() && (now - HITS.peek().tick > STRIKE_TICKS || now < HITS.peek().tick)) HITS.poll();
        if (tick % 20 != 0) return;
        if (KEPT.size() > 2000) KEPT.clear();
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            if (!p.isSleeping() || p.isCreative()) continue;
            Level v = p.getSleepingPos().map(b -> at(p.level(), b)).orElse(null);
            if (v == null || !v.loud(true)) continue;
            p.stopSleepInBed(true, true);
            p.displayClientMessage(Component.translatable("arwenweather.woken." + v.cause()), true);
        }
        if (!MobHeat.on) return;
        for (var e : s.overworld().getAllEntities())
            if (e instanceof net.minecraft.world.entity.npc.villager.Villager v && v.isSleeping() && v.getSleepingPos().map(b -> tooLoud(s.overworld(), b, true)).orElse(false)) v.stopSleeping();
    }

    /** For mobs: too loud to sleep here? */
    public static boolean tooLoud(ServerLevel l, BlockPos p, boolean asleep) { Level v = at(l, p); return v != null && v.loud(asleep); }
    public static boolean keepsAwake(LivingEntity e, BlockPos p) { return MobHeat.on && e.level() instanceof ServerLevel l && tooLoud(l, p, e.isSleeping()); }

    /** Remembered for 5 s per place; null: no weather here. */
    static Level at(ServerLevel l, BlockPos p) {
        if (l.dimension() != net.minecraft.world.level.Level.OVERWORLD) return null;
        long k = p.asLong(); Kept o = KEPT.get(k);
        if (o != null && now - o.tick < 100 && now >= o.tick) return o.l;
        Level v = work(l, p); KEPT.put(k, new Kept(now, v)); return v;
    }

    private static Level work(ServerLevel l, BlockPos p) {
        var snap = WeatherState.latest; double x = p.getX() + 0.5, z = p.getZ() + 0.5;
        var g = snap == null ? null : snap.at(x, z);
        if (g == null) return null;
        var w = Micro.at(g, l, x, z); var h = Hearth.look(l, p.getCenter().add(0, 1, 0));
        double keep = loss(h, l.getHeight(Heightmap.Types.WORLD_SURFACE, p.getX(), p.getZ()) - p.getY());
        double mean = fin(w.speed()), wind = wind(0.5 * mean + 0.5 * Math.max(mean, fin(w.gust))) - keep, rain = rain(Math.max(0, fin(w.rain))) - keep;
        var ha = Hail.at(snap, x, z); double hail = ha.rate() > 0.05 ? 70 + 10 * Math.log10(1 + ha.rate()) - keep : 0;
        double sum = 10 * Math.log10(1 + Math.pow(10, wind / 10) + Math.pow(10, rain / 10) + Math.pow(10, hail / 10));
        String what = hail >= wind && hail >= rain ? "hail" : wind >= rain ? "wind" : "rain";
        // thunder: how often a clap reaches the bed that loud; what is low goes through walls more easily
        double hs = WorldScale.h, kl = Math.max(0, keep - 8), reach = 0, claps = 0;
        for (double d = 25; d > 0.5; d -= 0.5) if (clap(d) - kl > THUNDER) { reach = d; break; }
        if (reach > 0) {
            for (Hit q : HITS) if (Math.hypot(q.x - x, q.z - z) * hs / 1000 < reach) { claps = 1; break; }
            double step = Math.max(1000, g.dx() * hs), r = reach * 1000;                      // m
            if (claps == 0) for (double b = -r; b <= r; b += step) for (double a = -r; a <= r; a += step) {
                if (a * a + b * b > r * r) continue;
                double px = x + a / hs, pz = z + b / hs; var q = snap.at(px, pz); float f = q == null ? 0 : q.sample("ltg", px, pz);
                if (f > 0) claps += f * step * step / 1e6;
            }
        }
        return new Level(sum, claps, what);
    }
    private static double fin(double v) { return Double.isFinite(v) ? v : 0; }

    /** Outside: 54 dB in 10 m/s, 72 in 20, 83 in 30. */
    static double wind(double v) { return v < 1 ? 0 : Math.max(0, 36 + 60 * Math.log10(v / 5)); }
    static double rain(double mm) { return mm < 0.05 ? 0 : 45 + 12 * Math.log10(1 + mm); }
    /** One clap d km away. */
    static double clap(double d) { return 110 - 20 * Math.log10(Math.max(0.1, d)) - d; }

    static double loss(Hearth.Place h, int deep) {
        double under = deep > 8 ? 20 + Math.min(30, 1.5 * (deep - 8)) : 0;
        if (!h.room() || h.shell() == null) return under + 6 * h.enc();
        Room.Shell s = h.shell(); double area = Math.max(20, s.area()), up = 1 - Room.clamp(s.buried());
        double in = s.hole() + up * (0.3 + 0.0003 * area) + 0.005 * s.glass() + 0.01 * h.doors().length;
        return Math.min(60, Math.max(under, -10 * Math.log10(Math.min(1, in / area + 1e-6))));
    }

    /** /arwen body noise */
    static String text(ServerLevel l, BlockPos p) {
        KEPT.remove(p.asLong()); Level v = at(l, p); if (v == null) return "no weather here";
        return String.format("weather noise here %.0f dB (sleep up to %.0f, mostly %s), loud thunder %.2f a minute: %s", v.db, SLEEP, v.what, v.claps, v.loud(false) ? "too loud to sleep" : "quiet enough to sleep");
    }
}
