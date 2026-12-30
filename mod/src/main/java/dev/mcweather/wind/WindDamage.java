package dev.mcweather.wind;

import com.mojang.serialization.Codec;
import dev.mcweather.ArwenWeather;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Works only in chunks that are already loaded, with all neighbours loaded. */
public final class WindDamage {
    private WindDamage() {}

    /** Settings screen: wind may change blocks. */
    public static volatile boolean enabled = true;

    private static final AttachmentType<Integer> APPLIED =
            AttachmentRegistry.createPersistent(Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, "wind_applied"), Codec.INT);
    private static final int SET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final float STEP = 2f;                              // m/s per level
    private static final long BUDGET = 4_000_000L;                     // ns per tick
    private static final int LOOK = 400;                               // chunks checked per tick
    private static final float SPRUCE_LEAF = 41f;                     // m/s; spruce needles hold until then
    private static final float FIRST_TREE = 26f;                       // m/s
    private static final int MAX_LOGS = 220;
    private static int cursor; private static long at = Long.MIN_VALUE;
    public static volatile long worst, worstLoose, sum, chunks;
    public static volatile int felled, seenTrees;

    public static void init() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents.CHUNK_LOAD.register((l, c) -> {
            if (l.dimension() != net.minecraft.world.level.Level.OVERWORLD) return;
            dev.mcweather.river.Rivers.loaded(c.getPos().x, c.getPos().z);
            Integer lv = c.getAttached(APPLIED);
            if (lv != null) seen(c.getPos().toLong(), lv);
        });
    }

    private static final java.util.concurrent.ConcurrentHashMap<Long, Integer> SEEN = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean seenDirty;
    private static void seen(long k, int lv) { Integer o = SEEN.put(dev.mcweather.Keys.mix(k), lv); if (o == null || o != lv) seenDirty = true; }
    static boolean had(int cx, int cz, float peak) { Integer lv = SEEN.get(dev.mcweather.Keys.mix(net.minecraft.world.level.ChunkPos.asLong(cx, cz))); return lv != null && (lv + 1.5f) * STEP >= peak; }
    private static java.nio.file.Path seenFile(MinecraftServer s) { return s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("arwenweather_windseen.dat"); }

    static void loadSeen(MinecraftServer s) {
        SEEN.clear(); seenDirty = false;
        java.nio.file.Path f = seenFile(s);
        if (!java.nio.file.Files.exists(f)) return;
        try (var in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.util.zip.GZIPInputStream(java.nio.file.Files.newInputStream(f))))) {
            if (in.readInt() != 1) return;
            for (int n = in.readInt(); n > 0; n--) SEEN.put(dev.mcweather.Keys.mix(in.readLong()), (int) in.readUnsignedByte());
        } catch (Exception e) { dev.mcweather.ArwenWeather.LOG.warn("wind damage: could not read {}: {}", f, e.toString()); }
    }

    static void saveSeen(MinecraftServer s) {
        if (!seenDirty) return;
        seenDirty = false;
        java.nio.file.Path f = seenFile(s), t = f.resolveSibling("arwenweather_windseen.dat.tmp");
        try {
            var m = new java.util.HashMap<>(SEEN);
            try (var o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.util.zip.GZIPOutputStream(java.nio.file.Files.newOutputStream(t))))) {
                o.writeInt(1); o.writeInt(m.size());
                for (var e : m.entrySet()) { o.writeLong(dev.mcweather.Keys.plain(e.getKey())); o.writeByte(Math.min(255, e.getValue())); }
            }
            java.nio.file.Files.move(t, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { seenDirty = true; dev.mcweather.ArwenWeather.LOG.warn("wind damage: could not write {}: {}", f, e.toString()); }
    }

    /** Share of the leaves gone, of the trees down, of the forest floor covered. */
    static final float FIRST_LEAF = 24f;
    public static float leafLoss(float p) { return p <= FIRST_LEAF ? 0 : Math.min(0.85f, (float) Math.pow((p - FIRST_LEAF) / 44, 1.5)); }
    /** A leaf right at the wood holds better, so a torn crown thins instead of leaving a bare pole. */
    private static boolean atWood(ServerLevel l, BlockPos p) { for (Direction d : Direction.values()) if (l.getBlockState(p.relative(d)).is(BlockTags.LOGS)) return true; return false; }
    /** Spruce: the same curve from SPRUCE_LEAF on. */
    public static float needleLoss(float p) { return leafLoss(p - (SPRUCE_LEAF - FIRST_LEAF)); }
    /**
     * p: strongest gust that reached the tree. 6 % at 36 m/s, 14 % at 41, 20 % at 44, 36 % at 50, 53 % at 55; spruce
     * stands 6 m/s more.
     */
    public static float treeLoss(float p, boolean spruce) {
        float q = p - (spruce ? FIRST_TREE + 6 : FIRST_TREE);
        return q <= 0 ? 0 : Math.min(0.9f, (q / 40) * (q / 40));
    }
    static final float CANOPY_MIN = 0.75f, CANOPY_MAX = 1f;
    static float canopyFactor(float cover) { return CANOPY_MAX - (CANOPY_MAX - CANOPY_MIN) * Math.max(0, Math.min(1, cover)); }
    /**
     * On top of that for a small tree under the crowns of taller ones; and what a trunk two blocks thick stands more
     * (m/s).
     */
    private static final float UNDER = 0.1f, THICK = 4f;

    /**
     * Share of the ground within 5 tree heights upwind (weighted to the near trees) under a canopy at least half as
     * tall as this tree: a top block of leaves or logs that high above this tree's foot. Columns not loaded are
     * skipped.
     */
    private static float canopy(ServerLevel l, BlockPos base, int height, float[] towards) {
        double ux = towards[0], uz = towards[1], n = Math.hypot(ux, uz);
        if (!(n > 0.01)) return 1;
        ux /= n; uz /= n;
        int reach = Math.min(60, 5 * height), need = base.getY() + Math.max(3, height / 2);
        double cov = 0, wsum = 0, over = 0;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int s = 2; s <= reach; s += 2) for (int side = -1; side <= 1; side++) {
            int x = (int) Math.floor(base.getX() + 0.5 - ux * s - uz * side * 2), z = (int) Math.floor(base.getZ() + 0.5 - uz * s + ux * side * 2);
            if (l.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
            double w = Math.exp(-s / (2.0 * height));
            int top = l.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            BlockState t = l.getBlockState(p.set(x, top - 1, z));
            boolean tall = top > need && (t.is(BlockTags.LEAVES) || t.is(BlockTags.LOGS));
            cov += tall ? w : 0; wsum += w; if (tall && top > base.getY() + height + 3) over += w;
        }
        if (wsum <= 0) return 1;
        // gaps between crowns, and those the storm has already torn: 60% cover is a closed stand
        return canopyFactor((float) (cov / wsum / 0.6)) - UNDER * (float) Math.min(1, over / wsum / 0.6);
    }

    static void tick(MinecraftServer s) {
        if (!enabled || WindHistory.isEmpty()) return;
        ServerLevel ow = s.overworld();
        List<ServerPlayer> pl = ow.players();
        if (pl.isEmpty()) return;
        int view = Math.min(32, s.getPlayerList().getViewDistance()), side = 2 * view + 1, total = side * side;
        // ground that comes into sight must not stand there unharmed for long: more time for it while the server has
        // time to spare
        double ms = s.getAverageTickTimeNanos() / 1e6; long end = System.nanoTime() + (long) (BUDGET * Math.max(1, Math.min(4, (40 - ms) / 6)));
        long c0 = pl.get(0).chunkPosition().toLong(); if (c0 != at) { at = c0; cursor = 0; }
        for (int i = 0; i < LOOK; i++) {
            int q = cursor++;
            if (cursor >= total * pl.size()) cursor = 0;
            ServerPlayer p = pl.get(q / total % pl.size());
            int[] o = spiral(q % total);
            LevelChunk c = ow.getChunkSource().getChunkNow(p.chunkPosition().x + o[0], p.chunkPosition().z + o[1]);
            if (c == null) continue;
            if (chunk(ow, c) && System.nanoTime() > end) return;
        }
    }

    private static int[] spiral(int i) {
        if (i == 0) return new int[]{0, 0};
        int r = (int) Math.ceil((Math.sqrt(i + 1) - 1) / 2), k = i - (2 * r - 1) * (2 * r - 1), l = 2 * r;
        return switch (k / l) {
            case 0 -> new int[]{r, -r + 1 + k % l};
            case 1 -> new int[]{r - 1 - k % l, r};
            case 2 -> new int[]{-r, r - 1 - k % l};
            default -> new int[]{-r + 1 + k % l, -r};
        };
    }

    public static void forget(ServerLevel l, double x, double z, int radius) {
        int r = (radius >> 4) + 1, cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
        for (int a = -r; a <= r; a++) for (int b = -r; b <= r; b++) {
            LevelChunk c = l.getChunkSource().getChunkNow(cx + a, cz + b);
            if (c != null) { c.removeAttached(APPLIED); SEEN.remove(dev.mcweather.Keys.mix(c.getPos().toLong())); seenDirty = true; }
        }
        cursor = 0;
    }

    private static boolean chunk(ServerLevel l, LevelChunk c) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        float m = WindHistory.peak(x0 + 8, z0 + 8);
        for (int k = 0; k < 4; k++) m = Math.max(m, WindHistory.peak(x0 + (k & 1) * 16, z0 + (k >> 1) * 16));
        int lv = (int) (m / STEP);
        if (m < WindHistory.MIN + 1) return false;
        Integer had = c.getAttached(APPLIED);
        if (had != null && had >= lv) return false;
        for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++)
            if (l.getChunkSource().getChunkNow(c.getPos().x + a, c.getPos().z + b) == null) return false;
        // the ground upwind must be known, loaded or not, so the shelter does not depend on what happened to be
        // loaded
        if (!upwindKnown(l, x0, z0)) return false;
        long tl = System.nanoTime();
        shelter(l, x0, z0);
        leeNs = Math.max(leeNs, System.nanoTime() - tl);
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        long t0 = System.nanoTime();
        if (m * 1.35f > FIRST_TREE) for (int i = 0; i < 256; i++) trunkColumn(l, x0 + (i & 15), z0 + (i >> 4));
        if (m * 1.35f > FIRST_LEAF) for (int i = 0; i < 256; i++) leafColumn(l, x0 + (i & 15), z0 + (i >> 4), p);
        if (m * 1.35f > GLASS_MIN * 0.8f) openings(l, c, x0, z0);
        if (m * 1.35f > HOUSE_MIN * 0.8f) buildings(l, c, x0, z0);
        long t1 = System.nanoTime();
        dropFloating(l);
        long t2 = System.nanoTime();
        worst = Math.max(worst, t2 - t0); worstLoose = Math.max(worstLoose, t2 - t1); sum += t2 - t0; chunks++;
        c.setAttached(APPLIED, lv);
        seen(c.getPos().toLong(), lv);
        c.markUnsaved();
        return true;
    }

    /**
     * Effective peak (open-ground peak per direction x terrain shelter, best direction) on a 4-block lattice over the
     * chunk.
     */
    private static final int G = 4, GN = 16 / G + 1;
    private static final float[] EFF = new float[GN * GN];
    private static final int[] SEC = new int[GN * GN];
    private static int ex0 = Integer.MIN_VALUE, ez0;
    public static volatile long leeNs;

    /** Ground height from loaded chunks (no leaves), UNKNOWN elsewhere. */
    public static Lee.Heights heights(ServerLevel l) {
        return new Lee.Heights() {
            LevelChunk last; int lx = Integer.MIN_VALUE, lz;
            public int at(int x, int z) {
                int cx = x >> 4, cz = z >> 4;
                if (cx != lx || cz != lz) { last = l.getChunkSource().getChunkNow(cx, cz); lx = cx; lz = cz; }
                return last == null ? Lee.UNKNOWN : last.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
            }
        };
    }

    private static boolean upwindKnown(ServerLevel l, int x0, int z0) {
        int r = Lee.rangeBlocks() + 2;
        for (int s = 0; s < WindHistory.S; s++) {
            if (WindHistory.peak(x0 + 8, z0 + 8, s) < WindHistory.MIN) continue;
            double[] u = WindHistory.centre(s);
            for (int k = 0; k < 4; k++) for (double f : new double[]{0.5, 1}) {
                int x = (int) Math.floor(x0 + (k & 1) * 16 - u[0] * r * f), z = (int) Math.floor(z0 + (k >> 1) * 16 - u[1] * r * f);
                if (l.getChunkSource().getChunkNow(x >> 4, z >> 4) == null && Lee.LAND.at(x, z) == Lee.UNKNOWN) return false;
            }
        }
        return true;
    }

    private static void shelter(ServerLevel l, int x0, int z0) {
        Lee.Heights hl = heights(l), h = (x, z) -> { int y = hl.at(x, z); return y == Lee.UNKNOWN ? Lee.LAND.at(x, z) : y; };
        ex0 = x0; ez0 = z0;
        for (int j = 0; j < GN; j++) for (int i = 0; i < GN; i++) {
            double x = x0 + i * G + 0.5, z = z0 + j * G + 0.5;
            float best = 0; int bs = 0;
            float[] pk = new float[WindHistory.S];
            for (int s = 0; s < WindHistory.S; s++) pk[s] = WindHistory.peak(x, z, s);
            for (int s = 0; s < WindHistory.S; s++) {
                if (pk[s] <= 0 || pk[s] * 1.35f <= best) continue;
                double[] u = WindHistory.centre(s);
                float e = pk[s] * Lee.gust(Lee.factor(h, x, z, u[0], u[1]));
                if (e > best) { best = e; bs = s; }
            }
            EFF[j * GN + i] = best; SEC[j * GN + i] = bs;
        }
    }

    /** Effective peak at a column of the chunk being worked on. */
    static float eff(double x, double z) {
        double fx = (x - 0.5 - ex0) / G, fz = (z - 0.5 - ez0) / G;
        if (ex0 == Integer.MIN_VALUE || fx < -4 || fz < -4 || fx > GN + 3 || fz > GN + 3) return WindHistory.peak(x, z);
        fx = Math.max(0, Math.min(GN - 1, fx)); fz = Math.max(0, Math.min(GN - 1, fz));
        int i = Math.min(GN - 2, (int) fx), j = Math.min(GN - 2, (int) fz);
        float a = (float) (fx - i), b = (float) (fz - j);
        int q = j * GN + i;
        return (1 - b) * ((1 - a) * EFF[q] + a * EFF[q + 1]) + b * ((1 - a) * EFF[q + GN] + a * EFF[q + GN + 1]);
    }

    private static float[] effDir(double x, double z) {
        int i = (int) Math.round((x - 0.5 - ex0) / G), j = (int) Math.round((z - 0.5 - ez0) / G);
        if (ex0 == Integer.MIN_VALUE || i < -4 || j < -4 || i > GN + 3 || j > GN + 3) return WindHistory.dir(x, z);
        i = Math.max(0, Math.min(GN - 1, i)); j = Math.max(0, Math.min(GN - 1, j));
        return WindHistory.dir(x, z, SEC[j * GN + i]);
    }

    private static float hash(int x, int y, int z, int salt) {
        long h = x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL ^ y * 0x165667B19E3779F9L ^ salt * 0x27D4EB2F165667C5L;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L; h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL; h ^= h >>> 31;
        return (h >>> 40) / (float) (1 << 24);
    }

    private static boolean wildLeaf(BlockState s) {
        return s.is(BlockTags.LEAVES) && s.hasProperty(LeavesBlock.PERSISTENT) && !s.getValue(LeavesBlock.PERSISTENT);
    }

    private static void leafColumn(ServerLevel l, int x, int z, BlockPos.MutableBlockPos p) {
        float pk = eff(x + 0.5, z + 0.5), loss = leafLoss(pk), needles = needleLoss(pk);
        if (loss <= 0) return;
        int top = l.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), bottom = Math.max(l.getMinY(), top - 40);
        for (int y = top - 1, gap = 0, above = 0; y >= bottom; y--) {
            BlockState s = l.getBlockState(p.set(x, y, z));
            if (wildLeaf(s)) {
                gap = 0;
                // the top of the crown takes the wind, the leaves under it less
                float h = hash(x, y, z, 3), go = (s.is(Blocks.SPRUCE_LEAVES) ? needles : loss) * Math.max(0.4f, 1 - 0.12f * above++);
                if (h < go && (h < go * 0.4f || !atWood(l, p))) remove(l, p.immutable(), s);
            } else if (s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD) || ++gap > 24) return;
        }
    }

    /**
     * Hail thins the crowns of a chunk (all neighbours loaded): share = leaves gone at the top of a crown, less under
     * the leaves above and next to the wood. Which ones depends on the position alone, so a growing share only adds
     * to the gaps.
     */
    public static int hailLeaves(ServerLevel l, LevelChunk c, float share) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ(), n = 0;
        for (int i = 0; i < 256; i++) {
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = l.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), bottom = Math.max(l.getMinY(), top - 40);
            float go = share;
            for (int y = top - 1, gap = 0; y >= bottom && go > 0.02f; y--) {
                BlockState s = l.getBlockState(p.set(x, y, z));
                if (wildLeaf(s)) {
                    gap = 0;
                    float h = hash(x, y, z, 11);
                    if (h < go && (h < go * 0.4f || !atWood(l, p))) { remove(l, p.immutable(), s); n++; }
                    go *= 0.65f;
                } else if (s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD) || ++gap > 24) break;
            }
        }
        dropFloating(l);
        return n;
    }

    private static void remove(ServerLevel l, BlockPos p, BlockState s) {
        l.setBlock(p, s.getFluidState().createLegacyBlock(), SET);
        for (Direction d : Direction.values()) {
            BlockPos q = p.relative(d);
            BlockState n = l.getBlockState(q);
            if (wildLeaf(n)) LOOSE.add(q);
            if (n.isAir() || n.is(BlockTags.LEAVES) || n.is(BlockTags.LOGS) || !n.getFluidState().isEmpty()) continue;
            Block.updateOrDestroy(n, Block.updateFromNeighbourShapes(n, l, q), l, q, Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
        }
    }

    private static final ArrayDeque<BlockPos> LOOSE = new ArrayDeque<>();

    private static void dropFloating(ServerLevel l) {
        Set<BlockPos> held = new HashSet<>();
        for (BlockPos p; (p = LOOSE.poll()) != null; ) {
            if (held.contains(p) || l.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4) == null) continue;
            BlockState s = l.getBlockState(p);
            if (!wildLeaf(s)) continue;
            if (attached(l, p)) held.add(p); else remove(l, p, s);
        }
    }

    /** A log within six steps through leaves, the vanilla rule. Unloaded ground counts as a log. */
    private static boolean attached(ServerLevel l, BlockPos from) {
        Set<BlockPos> seen = new HashSet<>();
        seen.add(from);
        List<BlockPos> ring = List.of(from);
        for (int d = 1; d <= 6; d++) {
            List<BlockPos> next = new ArrayList<>();
            for (BlockPos p : ring) for (Direction dir : Direction.values()) {
                BlockPos n = p.relative(dir);
                if (!seen.add(n)) continue;
                if (l.getChunkSource().getChunkNow(n.getX() >> 4, n.getZ() >> 4) == null) return true;
                BlockState s = l.getBlockState(n);
                if (s.is(BlockTags.LOGS)) return true;
                if (s.is(BlockTags.LEAVES)) next.add(n);
            }
            if (next.isEmpty()) return false;
            ring = next;
        }
        return false;
    }

    private static Map<Block, Block> STRIPPED;
    private static Map<Block, Block> twins() {
        Map<Block, Block> m = STRIPPED; if (m != null) return m;
        m = new java.util.IdentityHashMap<>(); var reg = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        for (Block b : reg) {
            Identifier id = reg.getKey(b);
            if (!b.defaultBlockState().is(BlockTags.OVERWORLD_NATURAL_LOGS)) continue;
            Block t = reg.getValue(Identifier.fromNamespaceAndPath(id.getNamespace(), "stripped_" + id.getPath()));
            if (t != Blocks.AIR) m.put(b, t);
        }
        if (!m.isEmpty()) { STRIPPED = m; BARE = new HashSet<>(m.values()); }
        return m;
    }
    private static Set<Block> BARE = Set.of();
    public static Block stripped(Block b) { return twins().get(b); }
    public static boolean treeLog(BlockState s) { return s.is(BlockTags.OVERWORLD_NATURAL_LOGS) || s.is(BlockTags.LOGS) && !twins().isEmpty() && BARE.contains(s.getBlock()); }
    public static void settle(ServerLevel l) { dropFloating(l); }
    /** Drop s where it comes to rest near p; false if there is no room. */
    public static boolean strew(ServerLevel l, BlockPos p, BlockState s) {
        BlockPos at = land(l, p, 3); if (at == null) return false;
        place(l, at, s); return true;
    }

    private static boolean upright(BlockState s) {
        return treeLog(s) && s.hasProperty(RotatedPillarBlock.AXIS) && s.getValue(RotatedPillarBlock.AXIS) == Direction.Axis.Y;
    }

    private static void trunkColumn(ServerLevel l, int x, int z) {
        if (eff(x + 0.5, z + 0.5) <= FIRST_TREE - 1) return;
        BlockPos b = new BlockPos(x, l.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1, z);
        if (!upright(l.getBlockState(b))) return;
        for (int i = 0; i < 48 && upright(l.getBlockState(b.below())); i++) b = b.below();
        if (l.getBlockState(b.below()).is(BlockTags.DIRT)) tree(l, b);
    }

    public static boolean isGlass(BlockState s) { return glass(s); }
    public static boolean isNatural(BlockState s) { return natural(s); }
    public static void take(ServerLevel l, BlockPos p, BlockState s) { remove(l, p, s); }
    private static List<BlockPos> swept;
    /** A flood takes the tree standing on foot, roots, trunk and crown. */
    public static List<BlockPos> fell(ServerLevel l, BlockPos foot) {
        int was = felled; List<BlockPos> r = swept = new ArrayList<>();
        try { tree(l, foot); } finally { swept = null; }
        dropFloating(l); return felled != was ? r : null;
    }

    /** Another tree's trunk: an upright log out of this one's reach with logs below it all the way to the ground. */
    private static boolean ownRoots(ServerLevel l, BlockPos p, BlockPos foot) {
        if (Math.max(Math.abs(p.getX() - foot.getX()), Math.abs(p.getZ() - foot.getZ())) < 3 || !upright(l.getBlockState(p))) return false;
        BlockPos.MutableBlockPos q = p.mutable();
        for (int i = 0; i < 48 && upright(l.getBlockState(q)); i++) q.move(Direction.DOWN);
        BlockState g = l.getBlockState(q);
        return g.is(BlockTags.DIRT) || g.is(BlockTags.SAND) || g.is(Blocks.GRAVEL);
    }

    /** Where its logs lay; empty if p is no fallen tree or something built holds it. */
    public static List<BlockPos> sweep(ServerLevel l, BlockPos p) {
        Map<BlockPos, BlockState> all = new HashMap<>(); ArrayDeque<BlockPos> q = new ArrayDeque<>(); List<BlockPos> logs = new ArrayList<>();
        if (!lying(l.getBlockState(p))) return logs;
        all.put(p, l.getBlockState(p)); q.add(p);
        while (!q.isEmpty() && all.size() < 400) {
            BlockPos c = q.poll(); boolean log = all.get(c).is(BlockTags.LOGS); if (log) logs.add(c);
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) for (int d = -1; d <= 1; d++) {
                BlockPos n = c.offset(a, b, d); if (all.containsKey(n)) continue;
                BlockState s = l.getBlockState(n);
                if (mat(s.getBlock()) > 0) return List.of();
                if (lying(s) && (log || Math.abs(a) + Math.abs(b) + Math.abs(d) == 1) && Math.abs(n.getX() - p.getX()) < 24 && Math.abs(n.getZ() - p.getZ()) < 24) { all.put(n, s); q.add(n); }
            }
        }
        for (BlockPos c : q) if (all.get(c).is(BlockTags.LOGS)) logs.add(c);
        if (logs.isEmpty()) return logs;
        for (var e : all.entrySet()) remove(l, e.getKey(), e.getValue());
        dropFloating(l); return logs;
    }
    private static boolean lying(BlockState s) {
        return s.is(BlockTags.LEAVES) && s.hasProperty(LeavesBlock.PERSISTENT) && s.getValue(LeavesBlock.PERSISTENT)
                || treeLog(s) && s.hasProperty(RotatedPillarBlock.AXIS) && s.getValue(RotatedPillarBlock.AXIS).isHorizontal();
    }

    private static void tree(ServerLevel l, BlockPos foot) {
        // the whole tree: connected natural logs
        Set<BlockPos> logs = new HashSet<>();
        ArrayDeque<BlockPos> q = new ArrayDeque<>();
        logs.add(foot); q.add(foot);
        BlockPos base = foot;
        int top = foot.getY();
        while (!q.isEmpty()) {
            BlockPos p = q.poll();
            top = Math.max(top, p.getY());
            if (p.getY() == foot.getY() && (p.getX() < base.getX() || p.getX() == base.getX() && p.getZ() < base.getZ())) base = p;
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) for (int c = -1; c <= 1; c++) {
                if (a == 0 && b == 0 && c == 0) continue;
                BlockPos n = p.offset(a, b, c);
                if (logs.contains(n)) continue;
                if (Math.abs(n.getX() - foot.getX()) > 12 || Math.abs(n.getZ() - foot.getZ()) > 12) { if (swept != null) continue; return; }
                BlockState s = l.getBlockState(n);
                if (treeLog(s)) {
                    if (swept != null && ownRoots(l, n, foot)) continue;
                    if (logs.size() >= (swept != null ? 3 * MAX_LOGS : MAX_LOGS)) return;
                    logs.add(n); q.add(n);
                } else if (Math.abs(a) + Math.abs(b) + Math.abs(c) == 1 && (swept != null ? mat(s.getBlock()) > 0 : !natural(s))) return;
            }
        }
        int height = top - base.getY() + 1;
        if (height < 4) return;
        seenTrees++;
        if (swept == null) {
        float pk = eff(base.getX() + 0.5, base.getZ() + 0.5);
        if (pk > FIRST_TREE) pk *= canopy(l, base, height, effDir(base.getX() + 0.5, base.getZ() + 0.5));
        BlockPos bb = base; int thick = 0;
        for (int i = 0; i < 4; i++) if (logs.contains(bb.offset(i & 1, 1, i >> 1))) thick++;
        if (thick >= 3) pk -= THICK;
        if (hash(base.getX(), 0, base.getZ(), 4) >= treeLoss(pk, l.getBlockState(foot).is(BlockTags.SPRUCE_LOGS))) return;
        }

        // its leaves: those whose nearest log is one of ours
        Map<BlockPos, BlockState> leaves = new HashMap<>();
        Set<BlockPos> seen = new HashSet<>(logs);
        List<BlockPos> ring = new ArrayList<>(logs);
        for (int d = 1; d <= 6; d++) {
            List<BlockPos> next = new ArrayList<>();
            for (BlockPos p : ring) for (Direction dir : Direction.values()) {
                BlockPos n = p.relative(dir);
                if (!seen.add(n)) continue;
                BlockState s = l.getBlockState(n);
                if (!wildLeaf(s) || s.getValue(LeavesBlock.DISTANCE) < d) continue;
                leaves.put(n, s); next.add(n);
            }
            ring = next;
        }
        if (leaves.size() < 5 && swept == null) return;                                  // bare poles are more likely somebody's work

        if (swept != null) {
            for (BlockPos p : logs) for (Direction d : Direction.values()) { BlockState n = l.getBlockState(p.relative(d)); if (n.is(BlockTags.BEEHIVES)) remove(l, p.relative(d), n); }
            BlockState ls = l.getBlockState(foot);
            for (BlockPos p : logs) remove(l, p, l.getBlockState(p));
            for (var e : leaves.entrySet()) remove(l, e.getKey(), e.getValue());
            swept.addAll(logs); felled++;
            l.playSound(null, foot.getX() + 0.5, foot.getY(), foot.getZ() + 0.5, SoundEvents.WOOD_BREAK, SoundSource.WEATHER, 5f, 0.5f);
            l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, ls), foot.getX() + 0.5, foot.getY() + 1.5, foot.getZ() + 0.5, 60, 1.5, 1.5, 1.5, 0.1);
            return;
        }

        // downwind, one of the four log directions; a slanting wind throws some trees each way
        float[] w = effDir(base.getX() + 0.5, base.getZ() + 0.5);
        double ang = Math.atan2(w[1], w[0]) + (hash(base.getX(), 1, base.getZ(), 5) - 0.5) * 1.2;
        Direction to = Math.abs(Math.cos(ang)) >= Math.abs(Math.sin(ang))
                ? (Math.cos(ang) >= 0 ? Direction.EAST : Direction.WEST) : (Math.sin(ang) >= 0 ? Direction.SOUTH : Direction.NORTH);
        Direction across = to.getClockWise();
        int stump = hash(base.getX(), 2, base.getZ(), 6) < 0.3f ? 2 : 1;

        Map<BlockPos, BlockState> fallen = new HashMap<>();
        for (BlockPos p : logs) if (p.getY() - base.getY() >= stump) fallen.put(p, l.getBlockState(p));
        // bee nests and hives on the falling trunk come down with it, bees, honey and all
        Map<BlockPos, BlockState> nests = new HashMap<>();
        Map<BlockPos, net.minecraft.core.component.DataComponentMap> nestData = new HashMap<>();
        for (BlockPos p : fallen.keySet()) for (Direction d : Direction.values()) {
            BlockPos n = p.relative(d);
            if (nests.containsKey(n)) continue;
            BlockState s = l.getBlockState(n);
            if (!s.is(BlockTags.BEEHIVES)) continue;
            nests.put(n, s);
            var be = l.getBlockEntity(n);
            if (be != null) nestData.put(n, be.collectComponents());
        }
        for (var e : nests.entrySet()) remove(l, e.getKey(), e.getValue());
        for (var e : fallen.entrySet()) remove(l, e.getKey(), e.getValue());
        for (var e : leaves.entrySet()) remove(l, e.getKey(), e.getValue());

        // lay it down, foot first; it ends where the ground or another trunk stops it
        List<BlockPos> order = new ArrayList<>(fallen.keySet());
        BlockPos b0 = base;
        order.sort(Comparator.<BlockPos>comparingInt(p -> p.getY()).thenComparingInt(p -> Math.abs(side(p, b0, across))).thenComparing(p -> p));
        Map<Integer, Integer> last = new HashMap<>();
        Set<Integer> stopped = new HashSet<>();
        int reach = 0;
        for (BlockPos p : order) {
            int lane = side(p, b0, across), along = p.getY() - base.getY() - stump + 2;
            if (Math.abs(lane) > 3 || stopped.contains(lane)) continue;
            int from = last.getOrDefault(lane, last.getOrDefault(0, base.getY()));
            BlockPos at = land(l, base.relative(to, along).relative(across, lane).atY(from), 3);
            if (at == null) { if (Math.abs(lane) <= 1) stopped.add(lane); continue; }
            if (at.getY() > base.getY() + 4) continue;
            BlockState s = fallen.get(p);
            if (s.hasProperty(RotatedPillarBlock.AXIS)) s = s.setValue(RotatedPillarBlock.AXIS, to.getAxis());
            place(l, at, s);
            if (Math.abs(lane) <= 1) reach = Math.max(reach, along);
            last.putIfAbsent(lane, at.getY());
            last.put(lane, Math.min(at.getY(), last.get(lane) + 1));
        }
        for (var e : nests.entrySet()) {
            BlockPos p = e.getKey();
            int lane = side(p, b0, across), along = Math.max(2, p.getY() - base.getY() - stump + 2);
            BlockPos at = Math.abs(lane) > 3 ? null
                    : land(l, base.relative(to, along).relative(across, lane).atY(last.getOrDefault(lane, last.getOrDefault(0, base.getY()))), 3);
            if (at == null || at.getY() > base.getY() + 5) at = land(l, base.relative(to, Math.max(2, Math.min(along, reach))).relative(across, lane > 0 ? 2 : -2).atY(base.getY()), 4);
            BlockState s = e.getValue();
            if (s.hasProperty(BlockStateProperties.HORIZONTAL_FACING) && to.getAxis() != Direction.Axis.Y)
                s = s.setValue(BlockStateProperties.HORIZONTAL_FACING, hash(p.getX(), 7, p.getZ(), 8) < 0.5f ? across : across.getOpposite());
            if (at == null) continue;
            place(l, at, s);
            var be = l.getBlockEntity(at);
            var data = nestData.get(p);
            if (be != null && data != null) { be.applyComponents(data, net.minecraft.core.component.DataComponentPatch.EMPTY); be.setChanged(); }
        }
        for (var e : leaves.entrySet()) {
            BlockPos p = e.getKey();
            int lane = side(p, b0, across), along = p.getY() - base.getY() - stump + 2;
            if (Math.abs(lane) > 3 || along < 2 || along > reach + 2) continue;
            int t = (p.getX() - b0.getX()) * to.getStepX() + (p.getZ() - b0.getZ()) * to.getStepZ();
            BlockPos at = land(l, base.relative(to, along).relative(across, lane).atY(last.getOrDefault(lane, last.getOrDefault(0, base.getY()))), 3);
            if (at == null || at.getY() > base.getY() + 4) continue;
            int up = Math.max(0, Math.min(2, -t));
            while (up > 0 && !soft(l.getBlockState(at.above(up)))) up--;
            place(l, at.above(up), e.getValue().setValue(LeavesBlock.PERSISTENT, true).setValue(BlockStateProperties.WATERLOGGED, false));
        }
        felled++;
        BlockState ls = leaves.values().iterator().next();
        double cx = base.getX() + 0.5 + to.getStepX() * height / 2.0, cz = base.getZ() + 0.5 + to.getStepZ() * height / 2.0;
        l.playSound(null, cx, base.getY(), cz, SoundEvents.WOOD_BREAK, SoundSource.WEATHER, 5f, 0.5f);
        l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, ls), cx, base.getY() + 1.5, cz, 60, 2.5, 1, 2.5, 0.1);
    }

    private static int side(BlockPos p, BlockPos b, Direction across) {
        return (p.getX() - b.getX()) * across.getStepX() + (p.getZ() - b.getZ()) * across.getStepZ();
    }

    private static boolean natural(BlockState s) {
        return soft(s) || s.is(BlockTags.LOGS) || s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(Blocks.GRAVEL)
                || s.is(BlockTags.SAND) || s.is(Blocks.BEE_NEST) || s.is(Blocks.COCOA) || s.is(Blocks.MANGROVE_ROOTS)
                || s.is(Blocks.PALE_HANGING_MOSS) || s.is(Blocks.CREAKING_HEART) || s.is(Blocks.BROWN_MUSHROOM) || s.is(Blocks.RED_MUSHROOM)
                || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.CLAY) || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS) || s.is(BlockTags.LEAVES);
    }

    /** Gives way to a falling tree: air, grass, small flowers, snow, litter, wild leaves; not water. */
    private static boolean soft(BlockState s) {
        if (!s.getFluidState().isEmpty()) return false;
        if (s.is(BlockTags.LEAVES)) return wildLeaf(s);
        return s.isAir() || s.canBeReplaced() || s.is(Blocks.SNOW) || s.is(Blocks.LEAF_LITTER) || s.is(BlockTags.REPLACEABLE_BY_TREES);
    }

    /**
     * Where a block dropped at p (start up to `up` higher) comes to rest; null when the way is blocked or it falls
     * too far.
     */
    private static BlockPos land(ServerLevel l, BlockPos p, int up) {
        if (l.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4) == null) return null;
        BlockPos q = p.above(up);
        if (!soft(l.getBlockState(q))) return null;
        for (int i = 0; i < up + 6; i++, q = q.below()) if (!soft(l.getBlockState(q.below())))
            return q;
        return null;
    }

    private static void place(ServerLevel l, BlockPos p, BlockState s) {
        l.setBlock(p, s, SET);
        BlockPos a = p.above();
        BlockState n = l.getBlockState(a);
        if (!n.isAir() && !n.is(BlockTags.LEAVES) && !n.is(BlockTags.LOGS) && n.getFluidState().isEmpty())
            Block.updateOrDestroy(n, Block.updateFromNeighbourShapes(n, l, a), l, a, Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
    }

    // Windows and doors
    /** Glass and doors. */
    static final float GLASS_MIN = 35f;
    private static final double GLASS_PA = 0.6 * 53 * 53 * 0.98, WOOD_DOOR_PA = 0.6 * 58 * 58 * 0.98, IRON_DOOR_PA = 0.6 * 78 * 78 * 0.98;
    /** Glass cracks (without breaking) at 70 % of its breaking load, i.e. ~84 % of the breaking wind speed. */
    private static final double CRACK = 0.7;
    public static volatile int panes, doors, cracked;
    private static final Direction[] FLAT = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    private static boolean glass(BlockState s) {
        Block b = s.getBlock();
        return s.getSoundType() == SoundType.GLASS && (b instanceof TransparentBlock || b instanceof IronBarsBlock);
    }
    private static boolean opening(BlockState s) {
        return glass(s) || (s.getBlock() instanceof DoorBlock && s.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER);
    }

    /**
     * External pressure coefficient on a wall; cos = cosine between the face's outward normal and where the wind
     * comes from.
     */
    static double cpOut(double cos) {
        double th = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
        if (th <= 30) return 0.8;
        if (th <= 70) return 0.8 * (70 - th) / 40;
        if (th <= 90) return -0.7 * (th - 70) / 20;
        if (th <= 135) return -0.7 + 0.25 * (th - 90) / 45;
        return -0.45;
    }

    private static void openings(ServerLevel l, LevelChunk c, int x0, int z0) {
        var secs = c.getSections();
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        List<BlockPos> hit = new ArrayList<>(), crack = new ArrayList<>();
        for (int i = 0; i < secs.length; i++) {
            var sec = secs[i];
            if (sec.hasOnlyAir() || !sec.maybeHas(WindDamage::opening)) continue;
            int y0 = SectionPos.sectionToBlockCoord(c.getSectionYFromSectionIndex(i));
            for (int k = 0; k < 4096; k++) {
                BlockState s = sec.getBlockState(k & 15, k >> 8, (k >> 4) & 15);
                if (!opening(s)) continue;
                p.set(x0 + (k & 15), y0 + (k >> 8), z0 + ((k >> 4) & 15));
                double r = fails(l, p, s);
                if (r >= 1) hit.add(p.immutable());
                else if (r >= CRACK && CrackedGlass.crackable(s)) crack.add(p.immutable());
            }
        }
        for (BlockPos q : hit) shatter(l, q);
        for (BlockPos q : crack) if (CrackedGlass.crack(l, q)) cracked++;
    }

    /** Walk out from the face: the outdoors when the sky shows within a few blocks before a wall. */
    private static boolean outdoors(ServerLevel l, BlockPos p, Direction d) {
        BlockPos.MutableBlockPos q = p.mutable();
        for (int i = 0; i < 6; i++) {
            q.move(d);
            BlockState s = l.getBlockState(q);
            if (s.blocksMotion() || opening(s)) return false;
            if (l.canSeeSky(q)) return true;
        }
        return false;
    }

    private static float normal(int x, int y, int z, int salt) {
        return (hash(x, y, z, salt) + hash(x, y, z, salt + 1) + hash(x, y, z, salt + 2) - 1.5f) * 2f;
    }

    /** Load over strength: >= 1 breaks, >= CRACK cracks clean glass. */
    private static double fails(ServerLevel l, BlockPos p, BlockState s) {
        double x = p.getX() + 0.5, z = p.getZ() + 0.5;
        float e = eff(x, z), open = WindHistory.peak(x, z);
        if (e < GLASS_MIN * 0.8f || open <= 0) return 0;
        float shelter = Math.min(1.5f, e / open);
        boolean door = s.getBlock() instanceof DoorBlock;
        double strength = (door ? (s.is(BlockTags.WOODEN_DOORS) ? WOOD_DOOR_PA : IRON_DOOR_PA) : GLASS_PA)
                * Math.exp(0.35 * normal(p.getX(), p.getY(), p.getZ(), 21));
        if (door && s.getValue(DoorBlock.OPEN)) strength *= 0.7;
        Direction.Axis only = null;
        if (door) { Direction f = s.getValue(DoorBlock.FACING); only = (s.getValue(DoorBlock.OPEN) ? f.getClockWise() : f).getAxis(); }
        boolean[] out = new boolean[4];
        boolean any = false;
        for (int i = 0; i < 4; i++) if (only == null || FLAT[i].getAxis() == only) any |= out[i] = outdoors(l, p, FLAT[i]);
        boolean roof = !door && !l.getBlockState(p.above()).blocksMotion() && l.canSeeSky(p.above());
        if (!any && !roof) return 0;
        double worst = roof ? 0.6 * e * e * (0.9 + 0.18) : 0;
        if (any) for (int sct = 0; sct < WindHistory.S; sct++) {
            float v = WindHistory.peak(x, z, sct) * shelter;
            if (v < GLASS_MIN * 0.75f) continue;
            float[] to = WindHistory.dir(x, z, sct);
            double q = 0.6 * v * v;
            for (int i = 0; i < 4; i++) {
                if (!out[i]) continue;
                Direction n = FLAT[i];
                double cos = -(n.getStepX() * to[0] + n.getStepZ() * to[1]), cp = cpOut(cos);
                double net;
                if (out[(i + 2) & 3]) net = cp - cpOut(-cos);
                else net = door ? cp + 0.18 : Math.abs(cp) + 0.18;
                if (net <= 0) continue;
                double load = q * net;
                if (!door && cos > 0.3) load /= 1 - 0.3 * Math.max(0, Math.min(1, (v - 35) / 15.0));
                worst = Math.max(worst, load);
            }
        }
        return worst / strength;
    }

    private static void shatter(ServerLevel l, BlockPos q) {
        BlockState s = l.getBlockState(q);
        if (!opening(s)) return;
        l.levelEvent(LevelEvent.PARTICLES_DESTROY_BLOCK, q, Block.getId(s));
        if (s.getBlock() instanceof DoorBlock) {
            BlockPos up = q.above();
            BlockState u = l.getBlockState(up);
            if (u.getBlock() instanceof DoorBlock) l.setBlock(up, u.getFluidState().createLegacyBlock(), SET);
            remove(l, q, s);
            float[] to = effDir(q.getX() + 0.5, q.getZ() + 0.5);
            ItemEntity it = new ItemEntity(l, q.getX() + 0.5 + to[0], q.getY() + 1, q.getZ() + 0.5 + to[1], new ItemStack(s.getBlock().asItem()));
            it.setDeltaMovement(to[0] * 0.6, 0.3, to[1] * 0.6);
            l.addFreshEntity(it);
            doors++;
        } else {
            remove(l, q, s);
            panes++;
        }
    }

    // Roofs and walls
    /**
     * House damage, EF-scale "one- and two-family residence" (3-s gust): roof covering lost ~35 m/s, roof deck uplift
     * ~43, large roof sections ~55; exterior walls collapse ~59, most walls ~68, all walls ~76.
     */
    static final float HOUSE_MIN = 38f;
    private static final boolean DEV = Boolean.getBoolean("arwen.devShots");
    private static final double ROOF_PA = 0.6 * 56 * 56 * 1.58, WALL_PA = 0.6 * 70 * 70 * 0.98;
    public static volatile int roofs, walls;
    private static final Map<Block, Float> MAT = new java.util.IdentityHashMap<>();

    /**
     * Speed factor of a building block over wood planks; 0: not a building block (nature, concrete, terracotta, ...).
     */
    public static float mat(Block b) {
        Float f = MAT.get(b);
        if (f != null) return f;
        BlockState s = b.defaultBlockState();
        String n = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
        float v = 0;
        if (natural(s) || s.is(BlockTags.LOGS)) v = 0;
        else if (n.contains("cobble")) v = 1.267f;
        else if (n.contains("brick") || n.contains("tiles") || n.startsWith("polished_") || n.startsWith("cut_sandstone")
                || n.startsWith("smooth_sandstone") || n.startsWith("smooth_red_sandstone") || n.startsWith("smooth_stone")
                || n.startsWith("smooth_quartz") || n.startsWith("quartz_")) v = 1.133f;
        else if (s.is(BlockTags.PLANKS) || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.WOODEN_SLABS)) v = 1f;
        else if (s.is(BlockTags.WOOL) || s.is(Blocks.HAY_BLOCK)) v = 0.85f;
        MAT.put(b, v);
        return v;
    }
    private static boolean building(BlockState s) { return mat(s.getBlock()) > 0; }
    private static boolean wallPart(BlockState s) {
        return building(s) || glass(s) || s.getBlock() instanceof DoorBlock;
    }
    /**
     * Per-spot strength (in pressure, x factor^2): a 4-block cell draw shared by all materials, and a little per
     * block.
     */
    private static double scatter(int x, int y, int z) {
        double f = Math.exp(0.08 * normal(x >> 2, y >> 2, z >> 2, 31) + 0.03 * normal(x, y, z, 33));
        return f * f;
    }

    private static void buildings(ServerLevel l, LevelChunk c, int x0, int z0) {
        var secs = c.getSections();
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        List<BlockPos> roof = new ArrayList<>();
        Map<Long, double[]> wall = new HashMap<>();
        for (int i = 0; i < secs.length; i++) {
            var sec = secs[i];
            if (sec.hasOnlyAir() || !sec.maybeHas(WindDamage::building)) continue;
            int y0 = SectionPos.sectionToBlockCoord(c.getSectionYFromSectionIndex(i));
            for (int k = 0; k < 4096; k++) {
                BlockState s = sec.getBlockState(k & 15, k >> 8, (k >> 4) & 15);
                float f = mat(s.getBlock());
                if (f <= 0) continue;
                int x = x0 + (k & 15), y = y0 + (k >> 8), z = z0 + ((k >> 4) & 15);
                float e = eff(x + 0.5, z + 0.5);
                if (e < HOUSE_MIN * 0.8f) continue;
                p.set(x, y, z);
                // roof: sky above, open room below
                BlockPos up = p.above();
                if (!l.getBlockState(up).blocksMotion() && l.canSeeSky(up) && !l.getBlockState(p.below()).blocksMotion()) {
                    int open = 0;
                    for (Direction d : FLAT) if (!l.getBlockState(p.relative(d)).blocksMotion() && !opening(l.getBlockState(p.relative(d)))) open++;
                    double cp = open >= 2 ? 1.98 : open == 1 ? 1.58 : 1.18;
                    double r = 0.6 * e * e * cp / (ROOF_PA * f * f * scatter(x, y, z));
                    if (r >= 1) { roof.add(p.immutable()); continue; }
                }
                if (e < 0.8 * 68 * f * 0.9) continue;                  // far below any wall's strength
                // wall: the face of a stack >= 2 high that opens to the outdoors
                boolean[] out = new boolean[4];
                boolean any = false;
                for (int j = 0; j < 4; j++) any |= out[j] = outdoors(l, p, FLAT[j]);
                if (!any) continue;
                int yb = y, yt = y;
                while (yb > y - 12 && wallPart(l.getBlockState(p.setY(yb - 1)))) yb--;
                while (yt < y + 12 && wallPart(l.getBlockState(p.setY(yt + 1)))) yt++;
                p.setY(y);
                if (yt - yb < 1) continue;
                long key = BlockPos.asLong(x, yb, z);
                double[] have = wall.get(key);
                if (have != null && have[0] >= 1) continue;
                double r = wallRatio(l, p, out, f, yt);
                if (have == null || r > have[0]) wall.put(key, new double[]{r, yt});
            }
        }
        float[] to = effDir(x0 + 8, z0 + 8);
        if (DEV && (!roof.isEmpty() || !wall.isEmpty()))
            dev.mcweather.ArwenWeather.LOG.info("house chunk {} {} eff {} peak {}", x0, z0, eff(x0 + 8, z0 + 8), WindHistory.peak(x0 + 8, z0 + 8));
        for (BlockPos q : roof) tearRoof(l, q, to);
        for (var en : wall.entrySet()) {
            double r = en.getValue()[0];
            if (r < 1) continue;
            BlockPos b = BlockPos.of(en.getKey());
            int yt = (int) en.getValue()[1], h = yt - b.getY() + 1;
            int d = (int) Math.ceil(h * Math.max(0.35, Math.min(1, 0.35 + (r - 1) / 0.15)));
            collapse(l, b.getX(), b.getZ(), yt, d, effDir(b.getX() + 0.5, b.getZ() + 0.5));
        }
    }

    /** Worst face load over the wall's strength, from the per-direction peaks (as for glass). */
    private static double wallRatio(ServerLevel l, BlockPos p, boolean[] out, float f, int yt) {
        double x = p.getX() + 0.5, z = p.getZ() + 0.5;
        float e = eff(x, z), open = WindHistory.peak(x, z);
        if (open <= 0) return 0;
        float shelter = Math.min(1.5f, e / open);
        double sf = f;
        BlockPos top = new BlockPos(p.getX(), yt + 1, p.getZ());
        if (!l.getBlockState(top).blocksMotion() && l.canSeeSky(top)) sf *= 0.95;
        double worst = 0;
        for (int sct = 0; sct < WindHistory.S; sct++) {
            float v = WindHistory.peak(x, z, sct) * shelter;
            if (v < 45) continue;
            float[] to = WindHistory.dir(x, z, sct);
            double q = 0.6 * v * v;
            for (int i = 0; i < 4; i++) {
                if (!out[i]) continue;
                Direction n = FLAT[i];
                double cos = -(n.getStepX() * to[0] + n.getStepZ() * to[1]), cp = cpOut(cos);
                double net = out[(i + 2) & 3] ? Math.min(1.1, cp - cpOut(-cos)) : Math.abs(cp) + 0.18;
                if (net <= 0) continue;
                int thick = 0;                                           // building blocks behind the face
                for (int t = 1; t <= 3 && building(l.getBlockState(p.relative(n, -t))); t++) thick++;
                double s = sf * (1 + 0.12 * thick);
                worst = Math.max(worst, q * net / (s * s));
            }
        }
        return worst / (WALL_PA * scatter(p.getX(), p.getY(), p.getZ()));
    }

    private static void tearRoof(ServerLevel l, BlockPos q, float[] to) {
        BlockState s = l.getBlockState(q);
        if (!building(s)) return;
        remove(l, q, s);
        roofs++;
        l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, s), q.getX() + 0.5, q.getY() + 0.8, q.getZ() + 0.5, 12, 0.4, 0.3, 0.4, 0.1);
        if (hash(q.getX(), q.getY(), q.getZ(), 35) < 0.25f) {
            int k = 3 + (int) (hash(q.getX(), q.getY(), q.getZ(), 36) * 8);
            BlockPos at = land(l, BlockPos.containing(q.getX() + 0.5 + to[0] * k, q.getY(), q.getZ() + 0.5 + to[1] * k), 2);
            if (at != null && at.getY() > q.getY() - 24) place(l, at, s.getBlock().defaultBlockState());
        }
        if (roofs % 6 == 1) l.playSound(null, q, s.getSoundType().getBreakSound(), SoundSource.WEATHER, 3f, 0.7f);
    }

    /**
     * Take the top d blocks off the wall stack at (x, z) ending at yt, top down; half of them land as rubble
     * downwind.
     */
    private static void collapse(ServerLevel l, int x, int z, int yt, int d, float[] to) {
        BlockState first = null;
        for (int y = yt; y > yt - d; y--) {
            BlockPos q = new BlockPos(x, y, z);
            BlockState s = l.getBlockState(q);
            if (!wallPart(s)) break;
            if (first == null && building(s)) first = s;
            remove(l, q, s);
            if (glass(s)) { panes++; continue; }
            if (s.getBlock() instanceof DoorBlock || !building(s) || hash(x, y, z, 37) >= 0.5f) continue;
            int k = 1 + (int) (hash(x, y, z, 38) * 4);
            BlockPos at = land(l, BlockPos.containing(x + 0.5 + to[0] * k, y, z + 0.5 + to[1] * k), 1);
            if (at != null && at.getY() > y - 24) place(l, at, s.getBlock().defaultBlockState());
        }
        if (first == null) return;
        walls++;
        l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, first), x + 0.5, yt - d / 2.0, z + 0.5, 30, 0.4, d / 3.0, 0.4, 0.1);
        l.playSound(null, x + 0.5, yt, z + 0.5, first.getSoundType().getBreakSound(), SoundSource.WEATHER, 4f, 0.6f);
    }
}
