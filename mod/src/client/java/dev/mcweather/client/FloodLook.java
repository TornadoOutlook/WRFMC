package dev.mcweather.client;

import dev.mcweather.link.FloodMap;
import dev.mcweather.river.Rivers;
import net.minecraft.client.Minecraft;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.phys.Vec3;

/** The look of flood water: mud and foam in its colour, spray and wakes on it near the camera. */
public final class FloodLook {
    private FloodLook() {}

    /** Colour of the water at a column (any thread): what the biome gives, or mud where the flood runs. */
    public static int tint(int x, int y, int z, int c) {
        if (!FloodMap.enabled) return c;
        Rivers.Flow f = Rivers.flowAt(x + 0.5, z + 0.5);
        // the game blends the colours of neighbouring columns: a dry one beside the flood must not lend it the clear
        // blue
        if (f == null && !Rivers.wetChunks().isEmpty()) for (int e = 1; e < 9 && f == null; e++) { int k = e < 5 ? e - 1 : e; f = Rivers.flowAt(x + k % 3 - 0.5, z + k / 3 - 0.5); }
        double mud, foam = 0;
        if (f != null) {
            mud = Math.min(1, 0.7 + 0.2 * f.speed()) * 0.95;
            // streaks along the current
            double v = Math.max(0.01, f.top()), ux = f.sx() / v, uz = f.sz() / v, n = noise((x * ux + z * uz) / 9.0, (z * ux - x * uz) / 2.6);
            foam = Math.max(0, Math.min(1, (v - 2.2) / 4)) * Math.max(0, Math.min(1, (n - 0.42) / 0.4)) * 0.75;
            foam = Math.max(foam, Math.min(0.7, (v - f.speed() - 0.8) / 4) * (0.5 + 0.5 * n));
        } else if (y >= dev.mcweather.link.WorldScale.sea() && !Rivers.covers(x + 0.5, z + 0.5) && FloodMap.muddy(x, z, 1)) return far(c);
        else { float d = FloodMap.viewDepth(x + 0.5, z + 0.5); if (!(d > 0.2f)) return c; mud = 0.4; }
        double r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255;
        r += (176 - r) * mud; g += (138 - g) * mud; b += (94 - b) * mud;
        r += (232 - r) * foam; g += (222 - g) * foam; b += (200 - b) * foam;
        return c & 0xff000000 | (int) r << 16 | (int) g << 8 | (int) b;
    }
    public static final net.minecraft.world.level.block.state.BlockState FAR = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 15);
    public static int far(int c) {
        double r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255, mud = 0.9;
        return c & 0xff000000 | (int) (r + (176 - r) * mud) << 16 | (int) (g + (138 - g) * mud) << 8 | (int) (b + (94 - b) * mud);
    }
    private static double noise(double x, double z) {
        int i = (int) Math.floor(x), j = (int) Math.floor(z); double a = x - i, b = z - j; a = a * a * (3 - 2 * a); b = b * b * (3 - 2 * b);
        return (1 - b) * ((1 - a) * hash(i, j) + a * hash(i + 1, j)) + b * ((1 - a) * hash(i, j + 1) + a * hash(i + 1, j + 1));
    }
    private static double hash(int x, int z) { int h = x * 374761393 + z * 668265263; h = (h ^ h >>> 13) * 1274126177; return ((h ^ h >>> 16) & 0xffff) / 65535.0; }

    /** Spray where the water is violent, drifting wakes where it only runs. Client tick. */
    public static void tick(Minecraft mc) {
        if (mc.level == null || mc.isPaused() || !FloodMap.enabled || Rivers.wetChunks().isEmpty()) return;
        Vec3 c = mc.gameRenderer.getMainCamera().position(); var rnd = mc.level.random;
        for (int e = 0; e < 60; e++) {
            double a = rnd.nextDouble() * Math.PI * 2, r = 3 + 42 * Math.sqrt(rnd.nextDouble()), x = c.x + Math.cos(a) * r, z = c.z + Math.sin(a) * r;
            Rivers.Flow f = Rivers.flowAt(x, z); if (f == null || Math.abs(f.surface() - c.y) > 40) continue;
            double v = f.top(), y = f.surface() + 0.05, vx = f.sx() * 0.05, vz = f.sz() * 0.05;
            if (v > 2.5 && rnd.nextDouble() < (v - 2) * 0.16) {
                mc.level.addParticle(ParticleTypes.SPLASH, x, y + 0.1, z, vx, 0.12, vz);
                if (v > 4 && rnd.nextInt(5) == 0) mc.level.addParticle(ParticleTypes.CLOUD, x, y + 0.15, z, vx * 0.7, 0.03, vz * 0.7);
            } else if (v > 0.6 && rnd.nextInt(4) == 0) mc.level.addParticle(ParticleTypes.FISHING, x, y, z, vx, 0, vz);
        }
    }
}
