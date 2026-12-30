package dev.mcweather.wind;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Weak shelter: how much of the wind reaches a spot that is no room but has something around it, such as a hole in
 * the ground, a snow bank, a wall, trunks or a crown overhead. Looks a few blocks around at eye height: what stands
 * upwind counts most, the other sides and a cover on top add to it. {@link Lee} does hills and cliffs and leaves such
 * small things out, a closed room is Hearth's. Reads loaded chunks only; client or server thread.
 */
public final class Cover {
    private Cover() {}

    private static final double REACH = 6, NEAR = 2.5;
    /** Azimuth from the upwind side (deg), elevation (deg), weight, group: 0 upwind, 1 other sides, 2 above. */
    private static final double[][] RAYS = {
            {0, 0, 1, 0}, {30, 0, .85, 0}, {-30, 0, .85, 0}, {60, 0, .5, 0}, {-60, 0, .5, 0},
            {0, 25, .6, 0}, {30, 25, .5, 0}, {-30, 25, .5, 0}, {60, 25, .3, 0}, {-60, 25, .3, 0},
            {95, 8, 1, 1}, {-95, 8, 1, 1}, {135, 8, 1, 1}, {-135, 8, 1, 1}, {180, 8, 1, 1},
            {0, 90, 2, 2}, {0, 60, 1, 2}, {90, 60, 1, 2}, {180, 60, 1, 2}, {270, 60, 1, 2}};

    /**
     * Share of the wind that gets here, 1 in the open, about 0.2 in a narrow hole. (ux, uz): where the wind blows to.
     */
    public static double share(Level l, double x, double y, double z, double ux, double uz) {
        double h = Math.hypot(ux, uz);
        if (!(h > 1e-6)) return 1;
        double up = Math.atan2(-uz, -ux);
        double[] hit = new double[3], w = new double[3];
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (double[] r : RAYS) {
            double a = up + Math.toRadians(r[0]), e = Math.toRadians(r[1]); int g = (int) r[3];
            hit[g] += r[2] * ray(l, mp, new Vec3(x, y, z), new Vec3(Math.cos(e) * Math.cos(a), Math.sin(e), Math.cos(e) * Math.sin(a)));
            w[g] += r[2];
        }
        return (1 - 0.72 * hit[0] / w[0]) * (1 - 0.3 * hit[1] / w[1]) * (1 - 0.25 * hit[2] / w[2]);
    }

    /** With the terrain's factor: both keep off the same wind, so the stronger one counts, not the product. */
    public static double with(double lee, double share) { return lee >= 1 ? lee * share : Math.min(lee, share); }

    /** 0 nothing in the way .. 1 something solid close by; leaves and fences let part of the wind through. */
    private static double ray(Level l, BlockPos.MutableBlockPos mp, Vec3 c, Vec3 d) {
        double got = 0; int ox = Integer.MIN_VALUE, oy = 0, oz = 0;
        Vec3 end = c.add(d.scale(REACH));
        for (double t = 0; t <= REACH; t += 0.25) {
            int x = (int) Math.floor(c.x + d.x * t), y = (int) Math.floor(c.y + d.y * t), z = (int) Math.floor(c.z + d.z * t);
            if (x == ox && y == oy && z == oz) continue;
            ox = x; oy = y; oz = z;
            if (!dev.mcweather.Keys.there(l, x >> 4, z >> 4)) return got;
            BlockState s = l.getBlockState(mp.set(x, y, z));
            if (s.isAir()) continue;
            double far = t <= NEAR ? 1 : 1 - 0.7 * (t - NEAR) / (REACH - NEAR);
            if (s.is(BlockTags.LEAVES)) got = Math.min(0.6, got + 0.2 * far);
            else if (s.is(BlockTags.FENCES) || s.is(BlockTags.FENCE_GATES)) got = Math.min(0.6, got + 0.2 * far);
            else {
                var sh = s.getCollisionShape(l, mp);
                if (!sh.isEmpty() && sh.clip(c, end, mp) != null) return Math.max(got, far);
            }
        }
        return got;
    }
}
