package dev.mcweather;

/**
 * Java hashes a Long as its upper half XOR its lower half, so the cells (x, z) of a square share a few hundred
 * hashes: the maps turn into search trees, slow and with garbage at each lookup. mix() spreads them out; plain()
 * gives the key back.
 */
public final class Keys {
    private Keys() {}
    private static final long A = 0x9E3779B97F4A7C15L, B = inverse(A);
    private static long inverse(long a) { long x = a; for (int i = 0; i < 6; i++) x *= 2 - a * x; return x; }
    public static long mix(long k) { return k * A; }
    public static long plain(long m) { return m * B; }

    /** Whether the chunk is there to read. */
    public static boolean there(net.minecraft.world.level.LevelReader l, int cx, int cz) {
        return l instanceof net.minecraft.server.level.ServerLevel s && s.getServer().isSameThread() ? s.getChunkSource().getChunkNow(cx, cz) != null : l.hasChunk(cx, cz);
    }
    public static boolean there(net.minecraft.world.level.LevelReader l, net.minecraft.core.BlockPos p) { return there(l, p.getX() >> 4, p.getZ() >> 4); }
}
