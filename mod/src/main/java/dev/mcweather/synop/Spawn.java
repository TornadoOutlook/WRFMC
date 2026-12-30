package dev.mcweather.synop;

import dev.mcweather.ArwenWeather;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.ServerLevelData;

import java.util.concurrent.ThreadLocalRandom;

/** Where a new world starts, picked while creating it: as always, somewhere at random on land, or at a chosen place. */
public final class Spawn {
    private Spawn() {}
    public enum Mode { DEFAULT, RANDOM, CUSTOM }
    public static final int MAX = 29_900_000;
    public static volatile Mode mode = Mode.DEFAULT;
    /** Blocks; only for CUSTOM. */
    public static volatile int x, z;

    public static void fresh() { mode = Mode.DEFAULT; x = z = 0; }
    static String text() { return mode.name() + "," + x + "," + z; }
    static void read(String s) {
        fresh();
        try {
            String[] q = s.split(",");
            Mode m = Mode.valueOf(q[0].trim()); int a = Integer.parseInt(q[1].trim()), b = Integer.parseInt(q[2].trim());
            x = Math.clamp(a, -MAX, MAX); z = Math.clamp(b, -MAX, MAX); mode = m;
        } catch (RuntimeException e) { /* a world from before: as always */ }
    }

    public static boolean apply(ServerLevel l, ServerLevelData d, boolean chest) {
        Mode m = mode; int px = x, pz = z;
        fresh();
        if (m == Mode.DEFAULT) return false;
        try {
            BlockPos at = null;
            if (m == Mode.CUSTOM) at = ground(l, px, pz, 5);
            else for (int i = 0; i < 8 && at == null; i++) {
                int[] p = Continent.randomLand(ThreadLocalRandom.current());
                if (p == null) p = new int[]{ThreadLocalRandom.current().nextInt(-100_000, 100_001), ThreadLocalRandom.current().nextInt(-100_000, 100_001)};
                px = p[0]; pz = p[1]; at = ground(l, px, pz, i < 7 ? 1 : 5);
            }
            if (at == null) at = new BlockPos(px, l.getChunk(px >> 4, pz >> 4).getHeight(Heightmap.Types.MOTION_BLOCKING, px & 15, pz & 15) + 1, pz);
            d.setSpawn(LevelData.RespawnData.of(l.dimension(), at, 0, 0));
            BlockPos c = at;
            if (chest) l.registryAccess().lookup(Registries.CONFIGURED_FEATURE).flatMap(r -> r.get(net.minecraft.data.worldgen.features.MiscOverworldFeatures.BONUS_CHEST))
                    .ifPresent(f -> f.value().place(l, l.getChunkSource().getGenerator(), l.random, c));
            ArwenWeather.LOG.info("spawn {}: {} {} {}", m, at.getX(), at.getY(), at.getZ());
            return true;
        } catch (RuntimeException e) { ArwenWeather.LOG.warn("spawn {} at {} {} failed, the usual one is used", m, px, pz, e); return false; }
    }

    /** Dry ground in the chunk at x z or up to r chunks around, nearest first; null: none. */
    private static BlockPos ground(ServerLevel l, int x, int z, int r) {
        for (int k = 0; k <= r; k++) for (int a = -k; a <= k; a++) for (int b = -k; b <= k; b++) {
            if (Math.max(Math.abs(a), Math.abs(b)) != k) continue;
            BlockPos p = PlayerSpawnFinder.getSpawnPosInChunk(l, new ChunkPos((x >> 4) + a, (z >> 4) + b));
            if (p != null) return p;
        }
        return null;
    }
}
