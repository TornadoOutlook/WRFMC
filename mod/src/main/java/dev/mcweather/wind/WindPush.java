package dev.mcweather.wind;

import dev.mcweather.link.WeatherState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashSet;
import java.util.Set;

/** Strong wind shoves mobs, items, boats and projectiles near players. The local player is pushed on the client. */
public final class WindPush {
    private WindPush() {}

    private static final double RANGE = 64;

    /**
     * Sideways drift in blocks per tick that wind of v m/s gives a standing player: nothing below 13, 2 blocks/s at
     * 35, more than walking speed at 52.
     */
    public static double drift(double v) { return v <= 13 ? 0 : 0.1 * Math.pow((Math.min(v, 80) - 13) / 22, 1.5); }

    public static double accel(double drift, boolean ground) { return ground ? drift * 0.454 : drift * 2 * 0.09; }

    /** 0-1: open sky counts full, leaves overhead half, a wall close by upwind shelters. */
    public static float exposure(Level l, double x, double y, double z, double ux, double uz) {
        BlockPos p = BlockPos.containing(x, y, z);
        if (!dev.mcweather.Keys.there(l, p.getX() >> 4, p.getZ() >> 4)) return 0;
        if (l.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX(), p.getZ()) > p.getY()) return 0;
        float e = l.getHeight(Heightmap.Types.MOTION_BLOCKING, p.getX(), p.getZ()) > p.getY() ? 0.5f : 1f;
        for (int i = 1; i <= 3; i++) {
            BlockPos q = BlockPos.containing(x - ux * i, y, z - uz * i);
            if (dev.mcweather.Keys.there(l, q.getX() >> 4, q.getZ() >> 4) && l.getBlockState(q).blocksMotion()) return e * (0.1f + 0.15f * i);
        }
        return e;
    }

    static void tick(MinecraftServer s) {
        WeatherState.Snapshot snap = WeatherState.latest;
        if (snap == null || System.nanoTime() - snap.receivedNanos() > 30_000_000_000L) return;
        ServerLevel ow = s.overworld();
        if (!ow.tickRateManager().runsNormally()) return;
        double t = ow.getGameTime() / 20.0;
        Set<Entity> done = new HashSet<>();
        for (ServerPlayer p : ow.players()) {
            float[] here = WindField.at(snap, p.getX(), p.getZ());
            if (here == null || here[2] * here[3] < 10) continue;
            for (Entity e : ow.getEntities(p, p.getBoundingBox().inflate(RANGE), WindPush::movable)) if (done.add(e)) push(ow, snap, e, t);
        }
    }

    /** Terrain shelter, cached per 2 blocks and direction sector for a few seconds. */
    private static final java.util.HashMap<Long, Float> LEE = new java.util.HashMap<>();
    private static long leeAge;

    private static float lee(ServerLevel l, double x, double z, double ux, double uz) {
        long now = l.getGameTime();
        if (now - leeAge > 60 || now < leeAge || LEE.size() > 20000) { LEE.clear(); leeAge = now; }
        int s = WindHistory.sector(ux, uz);
        long k = ((long) Math.floorDiv((int) Math.floor(x), 2) << 36) ^ ((long) (Math.floorDiv((int) Math.floor(z), 2) & 0xfffffff) << 3) ^ s;
        Float f = LEE.get(k);
        if (f == null) LEE.put(k, f = Lee.factor(WindDamage.heights(l), x, z, ux, uz));
        return f;
    }

    private static boolean movable(Entity e) {
        if (e instanceof Player || e.isPassenger() || e.isVehicle() || e.isNoGravity() || e.isInWater() && !(e instanceof AbstractBoat)) return false;
        if (e instanceof LivingEntity) return !(e instanceof ArmorStand) && e.isPushable() && !(e instanceof Mob m && (m.isNoAi() || m.isLeashed()));
        if (e instanceof Projectile) return e.getX() != e.xo || e.getZ() != e.zo;
        return e instanceof ItemEntity || e instanceof AbstractBoat;
    }

    private static void push(ServerLevel l, WeatherState.Snapshot snap, Entity e, double t) {
        float[] w = WindField.at(snap, e.getX(), e.getZ());
        if (w == null) return;
        double sp = Math.hypot(w[0], w[1]);
        if (sp < 0.5) return;
        double ux = w[0] / sp, uz = w[1] / sp;
        // gusts travel downwind past the entities
        double ph = t - (e.getX() * ux + e.getZ() * uz) / 15;
        double g = Math.max(0, 0.45 + 0.35 * Math.sin(ph * 1.1) + 0.3 * Math.sin(ph * 2.7 + 1));
        double v = (sp + (w[2] - sp) * g) * w[3] * lee(l, e.getX(), e.getZ(), ux, uz);
        double d = drift(v);
        if (d <= 0) return;
        d *= exposure(l, e.getX(), e.getY() + e.getBbHeight() * 0.6, e.getZ(), ux, uz);
        if (d <= 0) return;
        double a;
        if (e instanceof Projectile) a = d * 0.05;
        else if (e instanceof ItemEntity) a = e.onGround() ? d * 0.6 : d * 0.1;
        else if (e instanceof AbstractBoat) a = d * 0.1;
        else a = accel(d, e.onGround()) * (1 - Math.min(0.8, 0.12 * Math.max(0, e.getBbWidth() * e.getBbHeight() - 1)));
        e.setDeltaMovement(e.getDeltaMovement().add(ux * a, 0, uz * a));
        if (e instanceof ItemEntity && e.tickCount % 5 == 0) e.needsSync = true;
    }
}
