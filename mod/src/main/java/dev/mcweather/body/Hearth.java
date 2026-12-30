package dev.mcweather.body;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.AbstractCandleBlock;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CandleBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * How warm a place is: the air space around a point is flood-filled to find its volume, walls (material and
 * thickness), openings, fires, water and animals, which {@link Room} turns into air temperature and humidity; every
 * fire in sight also warms directly. Rooms remember their state and change over time. Only loaded chunks are read.
 * Server thread only.
 */
public final class Hearth {
    private Hearth() {}

    /**
     * roofed: something solid overhead (leaves do not count); enc 0..1 how closed the space is; full: larger than the
     * search; rad K felt straight from fires in sight; air: its blocks of air; walls: its main materials; gap: under
     * a hole in the roof; doors: doors and hatches around it.
     */
    record Place(boolean roofed, double enc, int cells, int holes, boolean full, double rad, Room.Shell shell, long[] air, String walls, boolean gap, long[] doors, int open) {
        boolean room() { return roofed && enc >= 0.35; }
    }

    private static final int CELLS = 2000, MOB_CELLS = 500, RANGE = 20;    // blocks of air searched; reach sideways
    private static final int SEE = 7, SEE_Y = 5;
    private static final int THICK = 4;                                     // blocks of wall followed; thicker is ground
    private static final int N = 2 * RANGE + 3;

    // Heat sources
    static double watts(BlockState s) {
        Block b = s.getBlock();
        if (b instanceof AbstractFurnaceBlock) return !s.getValue(AbstractFurnaceBlock.LIT) ? 0 : b == Blocks.BLAST_FURNACE ? 9000 : 6000;
        if (b instanceof CampfireBlock) return !CampfireBlock.isLitCampfire(s) ? 0 : b == Blocks.SOUL_CAMPFIRE ? 7000 : 10000;
        if (b instanceof BaseFireBlock) return 10000;
        if (b instanceof TorchBlock) return 400;
        if (b instanceof LanternBlock) return 250;
        if (b instanceof AbstractCandleBlock) return !AbstractCandleBlock.isLit(s) ? 0
                : 60 * (s.hasProperty(CandleBlock.CANDLES) ? s.getValue(CandleBlock.CANDLES) : 1);
        if (b == Blocks.JACK_O_LANTERN) return 60;
        if (b == Blocks.MAGMA_BLOCK) return 3000;
        if (b == Blocks.LAVA_CAULDRON || s.getFluidState().is(FluidTags.LAVA)) return 20000;
        return 0;
    }
    /**
     * Water vapour of an unvented flame, g/s: wood 0.7 g per g burnt (16 kJ/g), wax and oil 1.3 g per g (43 kJ/g).
     * Stoves have a flue; lava and magma are dry.
     */
    static double vapour(BlockState s, double w) {
        Block b = s.getBlock();
        if (b instanceof CampfireBlock || b instanceof BaseFireBlock) return w * 0.7 / 16000;
        if (b instanceof TorchBlock || b instanceof LanternBlock || b instanceof AbstractCandleBlock || b == Blocks.JACK_O_LANTERN) return w * 1.3 / 43000;
        return 0;
    }
    private static boolean openFire(BlockState s) { return s.getBlock() instanceof CampfireBlock || s.getBlock() instanceof BaseFireBlock; }
    /** Direct warmth right beside it, K. */
    private static double sight(double w) { return w >= 15000 ? 60 : w >= 5000 ? 45 : w >= 2000 ? 20 : w / 50; }

    // Walls
    private enum Mat {
        WOOD("wood", 0.13, 40e3), STONE("stone", 2.0, 180e3), BRICK("brick", 0.8, 140e3), EARTH("earth", 1.0, 130e3), GLASS("glass", 1.0, 20e3),
        WOOL("wool", 0.04, 4e3), SNOW("snow", 0.25, 30e3), ICE("ice", 2.2, 150e3), METAL("metal", 50, 100e3);
        final String name; final double k, mass;
        Mat(String n, double k, double m) { name = n; this.k = k; mass = m; }
    }
    private static Mat mat(BlockState s) {
        var t = s.getSoundType(); Block b = s.getBlock();
        if (s.is(BlockTags.ICE)) return Mat.ICE;
        if (t == SoundType.GLASS) return Mat.GLASS;
        if (t == SoundType.WOOL || b == Blocks.HAY_BLOCK) return Mat.WOOL;
        if (t == SoundType.SNOW || t == SoundType.POWDER_SNOW) return Mat.SNOW;
        if (t == SoundType.METAL || t == SoundType.COPPER || t == SoundType.IRON) return Mat.METAL;
        if (s.is(BlockTags.MINEABLE_WITH_AXE)) return Mat.WOOD;
        if (s.is(BlockTags.MINEABLE_WITH_SHOVEL)) return Mat.EARTH;
        String n = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
        return n.contains("brick") || n.contains("terracotta") ? Mat.BRICK : Mat.STONE;
    }
    private static boolean thin(BlockState s) { return s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS); }
    /** Heat resistance of one block of wall (m2K/W); glass of any kind counts as a single pane. */
    private static double resist(BlockState s, Mat m) {
        if (m == Mat.GLASS) return 0.01;
        double d = thin(s) ? 0.05 : s.getBlock() instanceof SlabBlock && s.getValue(SlabBlock.TYPE) != SlabType.DOUBLE ? 0.5 : 1;
        return d / m.k;
    }
    private static boolean hot(BlockState s) { return watts(s) > 0; }

    /** Keeps the air in: solid blocks, glass, closed doors; not fences, bars, leaves or anything open. */
    static boolean seals(BlockState s) {
        if (s.isAir() || !s.blocksMotion()) return false;
        if (s.is(BlockTags.LEAVES) || s.is(BlockTags.FENCES) || s.is(BlockTags.FENCE_GATES) || s.is(Blocks.COBWEB)) return false;
        if (s.getBlock() instanceof IronBarsBlock && s.getSoundType() != SoundType.GLASS) return false;
        return !(s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN)
                && (s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS)));
    }

    private static final class View {
        final ServerLevel l; final BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        LevelChunk last; int lx = Integer.MIN_VALUE, lz;
        View(ServerLevel l) { this.l = l; }
        LevelChunk chunk(int x, int z) {
            int cx = x >> 4, cz = z >> 4;
            if (cx != lx || cz != lz) { last = l.getChunkSource().getChunkNow(cx, cz); lx = cx; lz = cz; }
            return last;
        }
        /** null where nothing is loaded or outside the build height. */
        BlockState at(int x, int y, int z) {
            LevelChunk c = l.isOutsideBuildHeight(y) ? null : chunk(x, z);
            return c == null ? null : c.getBlockState(mp.set(x, y, z));
        }
        boolean roofed(int x, int y, int z) {
            LevelChunk c = chunk(x, z);
            return c != null && y < c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);   // a chunk gives the top block itself (a level: one above)
        }
    }

    private record Kept(int tick, Place p) {}
    private static final Map<Long, Kept> MOBS = new HashMap<>();

    /** Mobs: a smaller search, remembered per block for 5 s. */
    static Place mob(ServerLevel l, Vec3 eye, int now) {
        long k = BlockPos.containing(eye).asLong();
        Kept h = MOBS.get(k);
        if (h != null && now - h.tick < 100 && now >= h.tick) return h.p;
        if (MOBS.size() > 4000) MOBS.clear();
        Place p = look(l, eye, MOB_CELLS);
        MOBS.put(k, new Kept(now, p));
        return p;
    }

    static Place look(ServerLevel l, Vec3 eye) { return look(l, eye, CELLS); }

    /**
     * For a block that stands in the way itself (weather station): from the air above it, or its own cell under a
     * ceiling.
     */
    static Place above(ServerLevel l, BlockPos p) {
        Vec3 c = p.getCenter();
        return look(l, seals(l.getBlockState(p.above())) ? c : c.add(0, 1, 0), CELLS);
    }

    private static Place look(ServerLevel l, Vec3 eye, int max) {
        View v = new View(l);
        int ex = (int) Math.floor(eye.x), ey = (int) Math.floor(eye.y), ez = (int) Math.floor(eye.z);
        double rad = 0;
        // fires in sight: 1/(1 + d2/2), about a third at two blocks
        for (int cx = (ex - SEE) >> 4; cx <= (ex + SEE) >> 4; cx++) for (int cz = (ez - SEE) >> 4; cz <= (ez + SEE) >> 4; cz++) {
            LevelChunk c = l.getChunkSource().getChunkNow(cx, cz);
            if (c == null) continue;
            for (int sy = Math.max(l.getMinSectionY(), (ey - SEE_Y) >> 4); sy <= Math.min(l.getMaxSectionY(), (ey + SEE_Y) >> 4); sy++) {
                var sec = c.getSection(c.getSectionIndexFromSectionY(sy));
                if (sec.hasOnlyAir() || !sec.maybeHas(Hearth::hot)) continue;
                for (int y = Math.max(ey - SEE_Y, sy << 4); y <= Math.min(ey + SEE_Y, (sy << 4) + 15); y++)
                    for (int x = Math.max(ex - SEE, cx << 4); x <= Math.min(ex + SEE, (cx << 4) + 15); x++)
                        for (int z = Math.max(ez - SEE, cz << 4); z <= Math.min(ez + SEE, (cz << 4) + 15); z++) {
                            double q = watts(sec.getBlockState(x & 15, y & 15, z & 15));
                            if (q <= 0) continue;
                            double dx = x + 0.5 - eye.x, dy = y + 0.5 - eye.y, dz = z + 0.5 - eye.z, d2 = dx * dx + dy * dy + dz * dz;
                            double k = sight(q) / (1 + d2 / 2);
                            if (k < 0.1 || rad > 80 || !clear(v, eye, dx, dy, dz, Math.sqrt(d2), x, y, z)) continue;
                            rad += k;
                        }
            }
        }
        boolean gap = !v.roofed(ex, ey, ez);
        if (gap) {
            int[] in = inside(v, ex, ey, ez);
            if (in == null) return new Place(false, 0, 0, 0, false, rad, null, null, "", false, null, 0);
            ex = in[0]; ez = in[1];
        }

        // the air around the point: walls seal it, cells under the open sky are holes
        java.util.BitSet seen = new java.util.BitSet(N * N * N), lit = new java.util.BitSet();
        int[] q = new int[max];
        it.unimi.dsi.fastutil.ints.IntArrayList faces = new it.unimi.dsi.fastutil.ints.IntArrayList();   // cell, direction
        int head = 0, tail = 0, holes = 0, hy0 = Integer.MAX_VALUE, hy1 = Integer.MIN_VALUE;
        double fire = 0, vap = 0, water = 0; boolean full = false;
        int s0 = idx(0, 0, 0);
        seen.set(s0); q[tail++] = s0;
        var doors = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(); var ajar = new it.unimi.dsi.fastutil.ints.IntArrayList();
        while (true) {
            if (head == tail) {
                if (ajar.isEmpty()) break;
                int a = ajar.popInt();
                if (seen.get(a)) continue;
                seen.set(a);
                int ay = a / N % N - RANGE - 1;
                if (leadsOut(v, seen, a, ex, ey, ez)) { holes++; hy0 = Math.min(hy0, ey + ay); hy1 = Math.max(hy1, ey + ay); }
                else if (tail >= max) full = true;
                else q[tail++] = a;
                continue;
            }
            int i = q[head++], rx = i / (N * N) - RANGE - 1, ry = i / N % N - RANGE - 1, rz = i % N - RANGE - 1;
            BlockState here = v.at(ex + rx, ey + ry, ez + rz);
            if (here != null && !lit.get(i)) {
                double w = watts(here);
                if (w > 0) { lit.set(i); double[] a = give(v, here, w, ex + rx, ey + ry, ez + rz); fire += a[0]; vap += a[1]; }
            }
            if (here != null && here.getFluidState().is(FluidTags.WATER)) {
                BlockState up = v.at(ex + rx, ey + ry + 1, ez + rz);
                if (up != null && up.getFluidState().isEmpty() && !seals(up)) water++;
            }
            for (Direction d : Direction.values()) {
                int ax = rx + d.getStepX(), ay = ry + d.getStepY(), az = rz + d.getStepZ(), a = idx(ax, ay, az);
                if (seen.get(a)) continue;
                int x = ex + ax, y = ey + ay, z = ez + az;
                BlockState s = v.at(x, y, z);
                if (s == null) continue;
                boolean gate = gate(s);
                if (gate) doors.add(BlockPos.asLong(x, y, z));
                if (seals(s)) {
                    faces.add(i); faces.add(d.ordinal());
                    if (!lit.get(a)) {
                        double w = watts(s);
                        if (w > 0) { lit.set(a); double[] g = give(v, s, w, x, y, z); fire += g[0]; vap += g[1]; }
                        else if (s.is(Blocks.WATER_CAULDRON) && d == Direction.DOWN) { lit.set(a); water += 0.7; }
                    }
                    continue;
                }
                if (!v.roofed(x, y, z)) { holes++; hy0 = Math.min(hy0, y); hy1 = Math.max(hy1, y); seen.set(a); continue; }
                if (Math.abs(ax) > RANGE || Math.abs(ay) > RANGE || Math.abs(az) > RANGE || tail >= max) { full = true; continue; }
                if (gate) { ajar.add(a); continue; }
                seen.set(a); q[tail++] = a;
            }
        }

        // every wall face: straight outwards through the blocks to what lies behind
        double out = 0, ground = 0, next = 0, mass = 0, glass = 0, sunny = 0; int nf = faces.size() / 2, buried = 0;
        int[] by = new int[Mat.values().length];
        Direction[] dirs = Direction.values();
        for (int n = 0; n < nf; n++) {
            int i = faces.getInt(2 * n); Direction d = dirs[faces.getInt(2 * n + 1)];
            int x = ex + i / (N * N) - RANGE - 1, y = ey + i / N % N - RANGE - 1, z = ez + i % N - RANGE - 1;
            double r = 0.17; boolean deep = true; Mat first = null; BlockState s = null;
            for (int k = 1; k <= THICK; k++) {
                int bx = x + d.getStepX() * k, by1 = y + d.getStepY() * k, bz = z + d.getStepZ() * k;
                s = v.at(bx, by1, bz);
                if (s == null) break;
                if (!seals(s)) {
                    deep = false;
                    int rx = bx - ex, ry = by1 - ey, rz = bz - ez;
                    boolean own = Math.abs(rx) <= RANGE && Math.abs(ry) <= RANGE && Math.abs(rz) <= RANGE && seen.get(idx(rx, ry, rz)) && v.roofed(bx, by1, bz);
                    if (own) break;
                    if (v.roofed(bx, by1, bz)) next += 1 / r;
                    else { out += 1 / r; if (first == Mat.GLASS) sunny++; }
                    break;
                }
                Mat m = mat(s);
                if (first == null) first = m;
                r += resist(s, m);
            }
            if (first == null) continue;
            if (deep) { ground += 1 / Math.min(r, 0.17 + 0.5 / first.k + 0.5); buried++; }
            mass += first.mass; by[first.ordinal()]++;
            if (first == Mat.GLASS) glass++;
        }
        double bodies = 0;
        if (max == CELLS) for (var e : l.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,
                new net.minecraft.world.phys.AABB(ex - 12, ey - 6, ez - 12, ex + 13, ey + 7, ez + 13))) {
            BlockPos b = e.blockPosition();
            double c = MobHeat.core(e);
            if (!(c > 20)) continue;
            if (seen.get(idx(b.getX() - ex, b.getY() - ey, b.getZ() - ez))) bodies += Math.min(4, MobHeat.size(e)) * Math.min(1.2, (c - 20) / 17);
        }
        double enc = 1 / (1 + Math.pow(holes / 6.0, 1.5));
        Room.Shell sh = new Room.Shell(tail, Math.max(1, nf), out, ground, next, mass, holes, holes == 0 ? 0 : hy1 - hy0 + 1,
                fire, vap, water, glass, sunny, bodies, nf == 0 ? 0 : buried / (double) nf);
        long[] air = new long[tail];
        for (int n = 0; n < tail; n++) { int i = q[n]; air[n] = BlockPos.asLong(ex + i / (N * N) - RANGE - 1, ey + i / N % N - RANGE - 1, ez + i % N - RANGE - 1); }
        long[] gates = doors.toLongArray();
        return new Place(true, enc, tail, holes, full, rad, sh, air, names(by, nf), gap, gates, open(l, gates));
    }

    private static boolean gate(BlockState s) { return s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS); }

    /** Does this open door lead outside (the open sky, a porch, the eaves) rather than into another room? */
    private static boolean leadsOut(View v, java.util.BitSet seen, int door, int ex, int ey, int ez) {
        int[] q = new int[200]; int head = 0, tail = 0, holes = 0;
        java.util.BitSet been = new java.util.BitSet();
        q[tail++] = door; been.set(door);
        while (head < tail) {
            int i = q[head++], rx = i / (N * N) - RANGE - 1, ry = i / N % N - RANGE - 1, rz = i % N - RANGE - 1;
            for (Direction d : Direction.values()) {
                int ax = rx + d.getStepX(), ay = ry + d.getStepY(), az = rz + d.getStepZ();
                if (Math.abs(ax) > RANGE || Math.abs(ay) > RANGE || Math.abs(az) > RANGE) continue;
                int a = idx(ax, ay, az);
                if (seen.get(a) || been.get(a)) continue;
                BlockState s = v.at(ex + ax, ey + ay, ez + az);
                if (s == null || seals(s) || gate(s)) continue;
                been.set(a);
                if (!v.roofed(ex + ax, ey + ay, ez + az)) holes++;
                else if (tail < q.length) q[tail++] = a;
            }
        }
        return holes > 0.1 * tail;
    }

    /**
     * From a spot open to the sky: the nearest roofed air beside it if all four sides have a roof or a wall within 3
     * blocks (a hole in the roof), null in the open, a yard or an alley.
     */
    private static int[] inside(View v, int x, int y, int z) {
        int[] best = null; int bd = 9;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            boolean shut = false;
            for (int k = 1; k <= 3 && !shut; k++) {
                int ax = x + d.getStepX() * k, az = z + d.getStepZ() * k;
                BlockState s = v.at(ax, y, az);
                if (s == null) return null;
                if (seals(s)) shut = true;
                else if (v.roofed(ax, y, az)) { shut = true; if (k < bd) { bd = k; best = new int[]{ax, az}; } }
            }
            if (!shut) return null;
        }
        return best;
    }

    /** W and g/s a source gives the room. An open fire under its own chimney sends 80 % of the heat and the damp up. */
    private static double[] give(View v, BlockState s, double w, int x, int y, int z) {
        double g = vapour(s, w);
        if (openFire(s)) for (int k = 1; k <= 24; k++) {
            BlockState u = v.at(x, y + k, z);
            if (u == null || seals(u)) break;
            if (!v.roofed(x, y + k, z)) return new double[]{0.2 * w, 0.05 * g};
        }
        return new double[]{w, g};
    }

    private static String names(int[] by, int n) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < 3; k++) {
            int m = 0;
            for (int i = 1; i < by.length; i++) if (by[i] > by[m]) m = i;
            if (by[m] == 0 || k > 0 && by[m] < 0.05 * n) break;
            b.append(b.isEmpty() ? "" : ", ").append(Mat.values()[m].name).append(String.format(" %.0f%%", 100.0 * by[m] / n));
            by[m] = 0;
        }
        return b.toString();
    }

    // Rooms remember their air, walls, damp and fires
    private static final class Memory {
        Room.Now now; long day; int tick, look; boolean was, full;
        it.unimi.dsi.fastutil.longs.LongOpenHashSet cells = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        Room.Shell shell; double out, rh, wind, sun;
        int hole = Integer.MIN_VALUE;
        long at; long[] doors = {}; int open;

        void pass(int t, long d) {
            // world time runs with the model; with the clock stopped, real time
            double dt = Math.max(Math.max(0, t - tick) / 20.0, Math.min(24000, d - day) * 3.6);
            if (shell != null && dt > 0) now = Room.step(hole == Integer.MIN_VALUE ? shell : shell.ajar(Room.ajar((tick - (double) hole) / 20, (t - (double) hole) / 20, dt)), now, out, rh, wind, sun, dt).now();
            tick = t; day = d;
        }
    }
    private static final java.util.Set<Memory> DOORS = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private static int open(ServerLevel l, long[] doors) {
        int n = 0; BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (long d : doors) {
            LevelChunk c = l.getChunkSource().getChunkNow(BlockPos.getX(d) >> 4, BlockPos.getZ(d) >> 4);
            if (c == null) return -1;
            BlockState s = c.getBlockState(mp.set(d));
            n = 31 * n + (!gate(s) ? 2 : s.getValue(BlockStateProperties.OPEN) ? 1 : 0);
        }
        return n & 0x7fffffff;
    }

    /** A door opened or shut: the room goes on from this very moment with the new opening. */
    static void tick(ServerLevel l) {
        if (DOORS.isEmpty() || dim != l.dimension()) return;
        for (Memory m : new java.util.ArrayList<>(DOORS)) {
            if (ROOMS.get(m.at) != m) { DOORS.remove(m); continue; }
            int o = open(l, m.doors);
            if (o < 0 || o == m.open) continue;
            m.open = o; MOBS.clear();
            Place h = look(l, BlockPos.of(m.at).getCenter());
            if (h.shell != null) air(l, h, m.out, m.rh, m.wind, m.sun);
        }
    }
    private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Memory> ROOMS = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private static net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dim;
    public static void forget() { Noise.clear(); Sense.clear(); ROOMS.clear(); MOBS.clear(); DOORS.clear(); }

    private static Memory recall(Place h, int tick, long day) {
        Map<Memory, Integer> in = new java.util.IdentityHashMap<>();
        for (long c : h.air) { Memory m = ROOMS.get(c); if (m != null) in.merge(m, 1, Integer::sum); }
        if (in.isEmpty()) return null;
        for (Memory m : in.keySet()) m.pass(tick, day);
        if (in.size() == 1) {
            Memory m = in.keySet().iterator().next();
            if (m.full || h.full || m.cells.contains(h.air[0])) return m;
            Memory c = new Memory();
            c.now = m.now; c.day = m.day; c.tick = m.tick; c.was = m.was; c.shell = m.shell; c.look = m.look; c.hole = m.hole;
            return c;
        }
        double n = 0, t = 0, w = 0, x = 0, f = 0, v = 0; Memory r = new Memory(); r.day = Long.MIN_VALUE; r.tick = Integer.MIN_VALUE; r.hole = Integer.MAX_VALUE;
        for (var e : in.entrySet()) {
            Memory m = e.getKey(); double k = e.getValue(), share = Math.min(1, k / Math.max(1, m.cells.size()));
            n += k; t += k * m.now.t(); w += k * m.now.wall(); x += k * m.now.x(); f += share * m.now.fire(); v += share * m.now.vapour();
            r.day = Math.max(r.day, m.day); r.tick = Math.max(r.tick, m.tick); r.was |= m.was; r.hole = Math.min(r.hole, m.hole);
        }
        r.now = new Room.Now(t / n, w / n, x / n, f, v);
        return r;
    }

    static Room.Air air(ServerLevel l, Place h, double out, double rh, double wind, double sun) {
        if (h.shell == null) return null;
        int tick = l.getServer().getTickCount(); long day = l.getDayTime();
        if (dim != l.dimension() || ROOMS.size() > 400000) { ROOMS.clear(); DOORS.clear(); dim = l.dimension(); }
        Memory m = recall(h, tick, day);
        if (m == null && !h.room()) return null;
        // a mob's short search sees only part of a big room: it reads what is known instead of changing it
        if (m != null && h.full && h.cells < 0.6 * m.cells.size() && tick - m.look < 400 && tick >= m.look)
            return Room.step(h.shell, m.now, out, rh, wind, sun, 0);
        Room.Air a = Room.step(h.shell, m == null ? null : m.now, out, rh, wind, sun, 0);
        if (m == null) m = new Memory();
        m.now = a.now(); m.day = day; m.tick = tick; m.full = h.full;
        m.shell = h.shell; m.out = out; m.rh = rh; m.wind = wind; m.sun = sun;
        if (!(h.shell.hole() > 0)) m.hole = Integer.MAX_VALUE; else if (m.hole == Integer.MAX_VALUE) m.hole = tick;
        m.at = h.air[0]; m.doors = h.doors; m.open = h.open; m.look = tick;
        if (h.doors.length > 0) DOORS.add(m); else DOORS.remove(m);
        m.was = h.room() || m.was && Math.abs(a.t() - out) > 0.5;
        if (m.cells.size() != h.air.length || !m.cells.contains(h.air[h.air.length - 1]) || ROOMS.get(h.air[0]) != m) {
            m.cells = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(h.air);
            for (long c : h.air) ROOMS.put(c, m);
        }
        return m.was ? a : null;
    }

    /** How far the fires here have come up, 0..1: a stove just lit does not glow yet. */
    static double glow(Place h, Room.Air a) { return a == null || h.shell == null || h.shell.fire() <= 0 ? 1 : Room.clamp(0.15 + 0.85 * a.now().fire() / h.shell.fire()); }

    public static double sun(ServerLevel l, double cover) {
        return Math.max(0, Math.sin(Math.floorMod(l.getDayTime(), 24000L) / 24000.0 * 2 * Math.PI)) * (1 - Room.clamp(cover));
    }

    private static int idx(int x, int y, int z) { return ((x + RANGE + 1) * N + y + RANGE + 1) * N + z + RANGE + 1; }

    private static boolean clear(View v, Vec3 e, double dx, double dy, double dz, double d, int tx, int ty, int tz) {
        int n = (int) Math.ceil(d * 4);
        for (int i = 1; i < n; i++) {
            double t = i / (double) n;
            int x = (int) Math.floor(e.x + dx * t), y = (int) Math.floor(e.y + dy * t), z = (int) Math.floor(e.z + dz * t);
            if (x == tx && y == ty && z == tz) return true;
            if (x == (int) Math.floor(e.x) && y == (int) Math.floor(e.y) && z == (int) Math.floor(e.z)) continue;
            BlockState s = v.at(x, y, z);
            if (s != null && seals(s)) return false;
        }
        return true;
    }

    static String text(Place h) { return text(h, h.rad); }
    /** felt: K of the direct heat, as whoever is told feels it. */
    static String text(Place h, double felt) {
        String near = h.rad < 0.05 ? "" : String.format(", fire in sight +%.1f K", felt);
        if (!h.roofed) return "no roof" + near;
        Room.Shell s = h.shell;
        return String.format("%s, %d%s m3, walls %s (loses %.0f W/K), %s, fires %.1f kW%s%s", h.room() ? "room" : "porch", h.cells, h.full ? "+" : "", h.walls,
                s.uaOut() + s.uaGround() + s.uaNext(), h.holes == 0 ? "closed" : h.holes + " m2 open", s.fire() / 1000, s.water() > 0 ? String.format(", %.0f m2 water", s.water()) : "", near);
    }

    /**
     * What a weather station standing at p reads: {temperature, dew point, humidity, share of the wind}, and in what
     * place; air changes per hour and fire strength 0-1 of the room.
     */
    public record Reading(float t, float dew, float rh, float wind, boolean roofed, boolean indoors, String text, double ach, double fire) {}

    public static Reading station(ServerLevel l, BlockPos p, float t, float rh, float dew, float wind, float cover) {
        Place h = above(l, p);
        Room.Air a = !Float.isFinite(t) || !Float.isFinite(rh) ? null
                : air(l, h, t, rh, Float.isFinite(wind) ? wind : 0, sun(l, Float.isFinite(cover) ? cover : 0.5));
        double near = glare(h.rad * glow(h, a) + (Float.isFinite(t) ? MobHeat.close(l, null, new net.minecraft.world.phys.AABB(p), a == null ? t : a.t(), a == null && Float.isFinite(wind) ? wind : 0) : 0));
        if (a == null) {
            float t2 = (float) (t + near), r2 = near > 0.05 ? (float) (100 * Room.es(dew) / Room.es(t2)) : rh;
            return new Reading(t2, dew, r2, h.roofed ? (float) (1 - h.enc) : 1, h.roofed, false, h.roofed || h.rad >= 0.05 ? text(h, glare(h.rad)) : "", 0, 0);
        }
        double t2 = a.t() + near;
        return new Reading((float) t2, (float) a.dew(), (float) Math.min(100, 100 * Room.es(a.dew()) / Room.es(t2)), (float) (h.room() ? draught(h) : 1 - h.enc), !h.gap, h.room(),
                text(h, glare(h.rad)) + String.format(", %.1f air changes/h", a.ach()), a.ach(),
                h.shell == null || h.shell.fire() <= 0 ? 0 : Room.clamp(a.now().fire() / h.shell.fire()));
    }

    /**
     * What the louvres let through of the direct heat around (K felt): a few degrees at most, however many fires burn
     * there.
     */
    static double glare(double k) { return 6 * (1 - Math.exp(-0.15 * Math.max(0, k) / 6)); }

    static double draught(Place h) { return h.enc > 0.9 ? 0 : 0.4 * (1 - h.enc); }
}
