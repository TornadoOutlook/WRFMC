package dev.mcweather.synop;

import dev.mcweather.link.TdSampler;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.structure.Structure;

/**
 * Where nobody would settle or build: high mountains, land without a summer and hot deserts. Structures standing on
 * the ground (villages, pyramids, outposts, igloos, ruins, ...) are not generated there; those under the ground and
 * in the sea stay, and so does whatever leads to the End. Judged by the climate Terrain Diffusion makes the land
 * with, not by the biome's name.
 */
public final class Harsh {
    private Harsh() {}

    public static final float HIGH = 2500, HILLS = 800;          // m above the sea

    /**
     * elev: m; t: mean temperature of the year there (C); spread: its seasonal spread (standard deviation of the
     * months, K); rain: mm a year. Null where people can live, else the reason.
     */
    public static String why(float elev, float t, float spread, float rain) {
        if (elev <= 0) return null;
        if (elev > HIGH) return "high mountain";
        float summer = t + 1.414f * spread;
        if (summer < 5) return "no summer";
        if (summer < 10 && elev > HILLS) return "above the tree line";
        if (t >= 18 && rain < 10 * t + 70) return "hot desert";
        return null;
    }

    /** The reason a structure is not built at this block, or null. Any thread; only in worlds of Terrain Diffusion. */
    public static String at(int x, int z) {
        float[] c = TdSampler.climateAt(x, z);
        return c == null ? null : why(c[0], c[1], c[2], c[3]);
    }

    private static boolean onGround(Structure s, Structure.GenerationContext c) {
        return s.step() == GenerationStep.Decoration.SURFACE_STRUCTURES && TdSampler.is(c.biomeSource())
                && !c.registryAccess().lookupOrThrow(Registries.STRUCTURE).wrapAsHolder(s).is(StructureTags.EYE_OF_ENDER_LOCATED);
    }

    /**
     * In the midst of a hot desert, by the coarse climate map alone: /locate looks at thousands of places there, and
     * the detail of the land for each of them stopped the game for minutes.
     */
    public static boolean barsWide(Structure s, Structure.GenerationContext c) {
        if (!onGround(s, c)) return false;
        int x = c.chunkPos().getMiddleBlockX(), z = c.chunkPos().getMiddleBlockZ();
        for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++) {
            float[] v = TdSampler.wideClimateAt(x, z, i, j);
            if (v == null || !(v[0] > 5) || !(v[1] >= 18.5f) || !(v[3] < 0.95f * (10 * v[1] + 70))) return false;
        }
        return true;
    }

    public static boolean bars(Structure s, Structure.GenerationContext c) {
        if (!onGround(s, c)) return false;
        int x = c.chunkPos().getMiddleBlockX(), z = c.chunkPos().getMiddleBlockZ(); String why = at(x, z);
        if (Boolean.getBoolean("arwen.devShots"))
            dev.mcweather.ArwenWeather.LOG.info("structure at {} {}: {} (elev, t, spread, rain {} wide {})", x, z, why == null ? "built" : why,
                    java.util.Arrays.toString(TdSampler.climateAt(x, z)), java.util.Arrays.toString(TdSampler.wideClimateAt(x, z, 0, 0)));
        return why != null;
    }
}
