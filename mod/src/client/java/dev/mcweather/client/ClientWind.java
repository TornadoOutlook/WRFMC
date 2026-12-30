package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.wind.WindField;
import dev.mcweather.wind.WindPush;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;

/** Wind acting on the local player and on particles. */
public final class ClientWind {
    private ClientWind() {}

    public static volatile boolean blowing;
    public static volatile double partX, partZ, partRate;
    /** Local wind at the player, gusts and shelter included (m/s), and its direction. */
    public static volatile double air, dirX, dirZ;

    static void tick(Minecraft mc) {
        blowing = false;
        LocalPlayer p = mc.player;
        if (p != null && mc.level != null && !mc.isPaused() && p.isInWater() && !p.isSpectator() && !p.getAbilities().flying && mc.level.dimension() == net.minecraft.world.level.Level.OVERWORLD) {
            var c = dev.mcweather.river.Torrent.push(p);
            if (c != null) p.setDeltaMovement(p.getDeltaMovement().add(c));
        }
        if (p == null || mc.level == null || !ClientWeather.active || mc.isPaused()) return;
        double wx = ClientWeather.windX, wz = ClientWeather.windZ, sp = Math.hypot(wx, wz);
        if (!(sp > 0.5)) return;
        double ux = wx / sp, uz = wz / sp;
        WeatherState.Snapshot s = ClientWeather.snap();
        WeatherState.Grid g = s == null ? null : s.at(p.getX(), p.getZ());
        double spin = g == null ? 1 : WindField.spin(g, p.getX(), p.getZ());
        double here = WindSounds.heard * spin;
        // particles: 35 % of the wind speed at most, or they would vanish downwind at once
        air = Math.min(Math.max(here, sp * 0.5), 60);
        dirX = ux; dirZ = uz;
        partX = ux * air / 20 * 0.35; partZ = uz * air / 20 * 0.35;
        partRate = Math.min(0.12, air * 0.004);
        blowing = air > 1.5;

        if (p.isSpectator() || p.getAbilities().flying || p.isPassenger() || p.isInWater() || p.onClimbable() || p.isSleeping()) return;
        if (WindPush.exposure(mc.level, p.getX(), p.getY() + 1, p.getZ(), ux, uz) <= 0) return;
        double open = here * WindSounds.openness(), px = ux, pz = uz;
        if (!p.isFallFlying()) {
            double rx = ux * open - p.getDeltaMovement().x * 20, rz = uz * open - p.getDeltaMovement().z * 20;   // m/s
            double rel = Math.hypot(rx, rz);
            if (rel > 0.5) { open = rel; px = rx / rel; pz = rz / rel; }   // elytra keep vanilla's own drag
        }
        double d = WindPush.drift(open);
        if (d <= 0) return;
        if (p.isCrouching()) d *= 0.5;
        if (p.isFallFlying()) d *= 0.2;
        double a = WindPush.accel(d, p.onGround());
        p.setDeltaMovement(p.getDeltaMovement().add(px * a, 0, pz * a));
    }

    /**
     * New velocity (blocks per tick) of a leaf: it reaches the wind's own speed in about a third of a second, give or
     * take 20 % from leaf to leaf, and is thrown up and down and sideways by eddies of about a sixth of the wind
     * speed.
     */
    public static double[] leaf(double xd, double yd, double zd, int id, int t) {
        double w = air / 20, a = id * 0.0123, f = 0.8 + 0.4 * (id * 0.618 % 1), k = Math.min(0.25, 0.05 + 0.02 * air);
        double up = w * 0.17 * (Math.sin(t * 0.31 + a * 7) + 0.6 * Math.sin(t * 0.83 + a * 13));
        double side = w * 0.17 * (Math.sin(t * 0.23 + a * 17) + 0.6 * Math.sin(t * 0.71 + a * 5));
        double vx = dirX * w * f - dirZ * side, vz = dirZ * w * f + dirX * side;
        return new double[]{xd + (vx - xd) * k, yd + (up - 0.05 - yd) * k, zd + (vz - zd) * k};      // falls at 1 m/s
    }

    public static boolean inOpen(double x, double y, double z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return false;
        BlockPos b = BlockPos.containing(x, y, z);
        return mc.level.hasChunk(b.getX() >> 4, b.getZ() >> 4)
                && y >= mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, b.getX(), b.getZ()) - 0.1;
    }
}
