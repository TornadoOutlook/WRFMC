package dev.mcweather.link;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import dev.mcweather.wind.Lee;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Server side of the model weather: vanilla's rain cycle is held clear while the model drives the world, the ground's
 * snow follows the snow map (SnowMap: depth, fresh powder, drifts in the lee of ridges), also in chunks loaded long
 * after it fell, and lightning strikes where the model has heavy convective rain.
 */
public final class WorldWeather {
    private WorldWeather() {}

    private static final int MAX_RADIUS = 32;          // chunks; the server's view distance, capped here
    private static final int BUDGET = 1024;            // random column visits per tick, all players together
    private static final int SETTLE_PER_TICK = 4;      // chunks brought fully up to date per tick
    private static final RandomSource RNG = RandomSource.create();
    private static int tick;
    private static boolean holding, hooked;
    /** Chunks whose snow and ice have been brought up to the model since they loaded. */
    private static final Set<Long> SETTLED = new HashSet<>();

    private static long key(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    public static void resettle() { SETTLED.clear(); GEO.clear(); PENDING.clear(); }

    public static void tick(MinecraftServer s, boolean connected) {
        long t0 = DEV ? System.nanoTime() : 0; tick0(s, connected);
        if (DEV) { long d = System.nanoTime() - t0; devNs += d; devMax = Math.max(devMax, d); }
    }
    private static long devNs, devMax;

    private static void tick0(MinecraftServer s, boolean connected) {
        ServerLevel ow = s.overworld();
        WeatherState.Snapshot snap = connected ? WeatherState.latest : null;
        tick++;
        if (!hooked) {
            hooked = true;
            ServerChunkEvents.CHUNK_UNLOAD.register((lvl, ch) -> {
                long k = key(ch.getPos().x, ch.getPos().z);
                SETTLED.remove(k); GEO.remove(k); PENDING.remove(k);
            });
        }
        SnowMap.tick(s);
        HailMap.tick(s);
        boolean hailing = !HailMap.isEmpty();
        if (snap == null) {
            if (holding) { holding = false; ow.setWeatherParameters(6000, 0, false, false); }
            if (SnowMap.isEmpty() && !hailing) return;
        } else if (!holding || tick % 100 == 0) { holding = true; ow.setWeatherParameters(1200, 0, false, false); }
        double speed = snap != null && Double.isFinite(WeatherState.achieved) && WeatherState.achieved >= 0 ? WeatherState.achieved : 1.0;
        int rad = Math.max(2, Math.min(MAX_RADIUS, s.getPlayerList().getViewDistance()));
        int players = 0;
        for (ServerPlayer p : ow.players()) if (!p.isSpectator()) players++;
        // ~5 columns/s per chunk (one visit per column every ~50 s), thinned when the area is large
        double pv = Math.min(0.25, BUDGET / Math.max(1.0, players * (2.0 * rad + 1) * (2.0 * rad + 1)));
        int settle = SETTLE_PER_TICK;
        Lee.Heights hts = driftHeights(ow);
        for (ServerPlayer p : ow.players()) {
            if (p.isSpectator()) continue;
            int pcx = p.blockPosition().getX() >> 4, pcz = p.blockPosition().getZ() >> 4;
            // rings outward from the player: nearest chunks are settled first
            for (int r = 0; r <= rad; r++)
                for (int cz = pcz - r; cz <= pcz + r; cz++) {
                    int step = (cz == pcz - r || cz == pcz + r) ? 1 : Math.max(1, 2 * r);
                    for (int cx = pcx - r; cx <= pcx + r; cx += step) {
                        if (!dev.mcweather.Keys.there(ow, cx, cz)) continue;
                        long k = key(cx, cz);
                        if (settle > 0 && !SETTLED.contains(k)) {
                            double mx = (cx << 4) + 8, mz = (cz << 4) + 8;
                            boolean covered = (snap != null && snap.at(mx, mz) != null) || nearMap(mx, mz) || hailing && HailMap.near(mx, mz);
                            if (!covered) continue;
                            for (int i = 0; i < 256; i++) {
                                surface(ow, snap, hts, (cx << 4) + (i & 15), (cz << 4) + (i >> 4), speed, true);
                                hail(ow, snap, (cx << 4) + (i & 15), (cz << 4) + (i >> 4), true);
                            }
                            SETTLED.add(k); settle--; devSettled++;
                            continue;
                        }
                        if (RNG.nextDouble() >= pv) continue;
                        int vx = (cx << 4) + RNG.nextInt(16), vz = (cz << 4) + RNG.nextInt(16);
                        surface(ow, snap, hts, vx, vz, speed, false);
                        hail(ow, snap, vx, vz, false);
                    }
                }
            if (hailing && HailMap.near(p.getX(), p.getZ()))
                for (int i = 0; i < HAIL_VISITS; i++) {
                    double a = RNG.nextDouble() * Math.PI * 2, r = HAIL_REACH * Math.sqrt(RNG.nextDouble());
                    int vx = (int) Math.floor(p.getX() + r * Math.cos(a)), vz = (int) Math.floor(p.getZ() + r * Math.sin(a));
                    if (dev.mcweather.Keys.there(ow, vx >> 4, vz >> 4)) hail(ow, snap, vx, vz, false);
                }
            if (snap != null && tick % 20 == 0) lightning(ow, snap, p);
        }
        if (tick % 5 == 0) recheck(ow, hts);
        if (DEV && tick % 100 == 0 && devSettled > 0) {
            dev.mcweather.ArwenWeather.LOG.info("snow settle: {} chunks, {} columns changed, {} pending, {} shapes, {} redone, {} ms in 100 ticks, longest {}", devSettled, devChanged, PENDING.size(), GEO.size(), devShapes, devNs / 1000000, devMax / 1000000);
            devShapes = 0; devNs = devMax = 0;
            devSettled = 0; devChanged = 0;
        }
        if (SETTLED.size() > 200000) SETTLED.clear();
        if (GEO.size() > 20000 || tick % 6000 == 0) GEO.clear();
    }

    private static boolean nearMap(double x, double z) {
        int c = SnowMap.cellSize();
        return SnowMap.at(x, z) != null || SnowMap.at(x + c, z) != null || SnowMap.at(x - c, z) != null
                || SnowMap.at(x, z + c) != null || SnowMap.at(x, z - c) != null;
    }

    // Drifts
    static final int SECTORS = SnowMap.SECTORS, NATURAL_LAYERS = 40;
    /** At most H_MAX wind directions' drifts per column, those with a supply above H_MIN blocks^2. */
    static final int H_MAX = 4;
    static final float H_MIN = 0.05f;
    private static final float[] H_EQ = new float[H_MAX], H_OB = new float[H_MAX], H_LIP = new float[H_MAX], H_SUP = new float[H_MAX];
    /** Drift shape per chunk and drift direction sector (Drift.shape), worked out on first use. */
    private static final Map<Long, Drift.Chunk[]> GEO = new HashMap<>();
    private static final Set<Long> PENDING = new java.util.LinkedHashSet<>();

    private static Drift.Chunk shape(Lee.Heights h, int cx, int cz, int sec) {
        long k = key(cx, cz);
        Drift.Chunk[] bySec = GEO.computeIfAbsent(k, q -> new Drift.Chunk[SECTORS]);
        Drift.Chunk c = bySec[sec];
        if (c == null) {
            double a = sec * 2 * Math.PI / SECTORS;
            c = bySec[sec] = Drift.shape(h, cx << 4, cz << 4, Math.cos(a), Math.sin(a));
            c.tried = tick;
            if (!c.complete || !c.far) PENDING.add(k);
        }
        return c;
    }

    /** Snow-free ground for the drift shape: the heightmap without leaves, and without logs either. */
    static Lee.Heights driftHeights(ServerLevel l) {
        return new Lee.Heights() {
            net.minecraft.world.level.chunk.LevelChunk last; int lx = Integer.MIN_VALUE, lz;
            final BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            public int at(int x, int z) {
                int cx = x >> 4, cz = z >> 4;
                if (cx != lx || cz != lz) { last = l.getChunkSource().getChunkNow(cx, cz); lx = cx; lz = cz; }
                if (last == null) return Lee.UNKNOWN;
                int y = last.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15), y0 = y;
                if (last.getBlockState(p.set(x, y, z)).is(net.minecraft.tags.BlockTags.LOGS) && !crowned(x, y, z)) return y;
                while (y > y0 - 40 && last.getBlockState(p.set(x, y - 1, z)).is(net.minecraft.tags.BlockTags.LOGS)) {
                    y--;
                    for (BlockState b; y > y0 - 40 && (!(b = last.getBlockState(p.set(x, y - 1, z))).blocksMotion() || b.is(net.minecraft.tags.BlockTags.LEAVES)); ) y--;
                }
                return y;
            }
            private boolean crowned(int x, int y, int z) {
                if (leaf(x, y + 1, z)) return true;
                return (x & 15) > 0 && leaf(x - 1, y, z) || (x & 15) < 15 && leaf(x + 1, y, z) || (z & 15) > 0 && leaf(x, y, z - 1) || (z & 15) < 15 && leaf(x, y, z + 1);
            }
            private boolean leaf(int x, int y, int z) { return last.getBlockState(p.set(x, y, z)).is(net.minecraft.tags.BlockTags.LEAVES); }
        };
    }

    /**
     * The ones at the edge of what is loaded only cost a look. Nearest to a player first, a few milliseconds a time.
     */
    private static void recheck(ServerLevel ow, Lee.Heights h) {
        if (PENDING.isEmpty()) return;
        List<long[]> ready = new ArrayList<>();
        for (var it = PENDING.iterator(); it.hasNext(); ) {
            long k = it.next(); int cx = (int) (k >> 32), cz = (int) k;
            Drift.Chunk[] bySec = GEO.get(k);
            if (!dev.mcweather.Keys.there(ow, cx, cz)) { it.remove(); continue; }
            if (bySec == null) { it.remove(); SETTLED.remove(k); continue; }
            boolean open = false, now = false;
            for (int s = 0; s < SECTORS && !now; s++) {
                Drift.Chunk c = bySec[s]; if (c == null || c.complete && c.far) continue;
                open = true; now = tick >= c.tried && ground(ow, cx, cz, s, c.complete);
            }
            if (!open) { it.remove(); continue; }
            if (!now) continue;
            long d = Long.MAX_VALUE;
            for (ServerPlayer p : ow.players()) { long dx = (p.blockPosition().getX() >> 4) - cx, dz = (p.blockPosition().getZ() >> 4) - cz; d = Math.min(d, dx * dx + dz * dz); }
            ready.add(new long[]{d, k});
        }
        ready.sort(java.util.Comparator.comparingLong(q -> q[0]));
        long t0 = System.nanoTime();
        for (long[] q : ready) {
            if (System.nanoTime() - t0 > 6_000_000L) break;
            long k = q[1]; int cx = (int) (k >> 32), cz = (int) k; Drift.Chunk[] bySec = GEO.get(k); boolean done = true;
            for (int s = 0; s < SECTORS; s++) {
                Drift.Chunk o = bySec[s]; if (o == null || o.complete && o.far) continue;
                if (tick < o.tried || !ground(ow, cx, cz, s, o.complete)) { done = false; continue; }
                double a = s * 2 * Math.PI / SECTORS;
                Drift.Chunk c = Drift.shape(h, cx << 4, cz << 4, Math.cos(a), Math.sin(a));
                bySec[s] = c; devShapes++;
                if (Drift.differ(o, c)) SETTLED.remove(k);
                if (!c.complete || !c.far) { done = false; c.tried = tick + 200; if (c.complete && !o.complete) c.tried = tick; }
            }
            if (done) PENDING.remove(k);
        }
    }
    private static int devShapes;

    /**
     * Whether the ground a chunk's shape needs is loaded: for its drifts, or with those done (near) for the wide
     * shelter.
     */
    private static boolean ground(ServerLevel ow, int cx, int cz, int sec, boolean near) {
        double a = sec * 2 * Math.PI / SECTORS, ux = Math.cos(a), uz = Math.sin(a), x = (cx << 4) + 8, z = (cz << 4) + 8;
        int to = (near ? Lee.MAX_BLOCKS : Drift.REACH) + 12, from = -12 - (near ? Lee.MAX_BLOCKS : Drift.AHEAD);
        for (int s = to; s >= from; s -= 8) for (int p = -12; p <= 12; p += 12)
            if (!dev.mcweather.Keys.there(ow, (int) Math.floor(x - ux * s - uz * p) >> 4, (int) Math.floor(z - uz * s + ux * p) >> 4)) return false;
        return true;
    }

    // The snow column
    /**
     * Snow on a column: layer snow (8 layers stacked per block, so the heightmap and the wind ignore it) and powder
     * snow, from the block above the ground upwards.
     */
    private static boolean snowy(BlockState s) { return s.is(Blocks.SNOW) || s.is(Blocks.POWDER_SNOW); }

    private static final Block HAIL = dev.mcweather.ArwenWeather.HAIL_LAYER, HAIL_S = dev.mcweather.ArwenWeather.HAIL_SUNKEN,
            SNOW_S = dev.mcweather.ArwenWeather.SNOW_SUNKEN;
    private static boolean ours(BlockState b) { return snowy(b) || b.is(HAIL) || b.is(HAIL_S) || b.is(SNOW_S); }

    /** What lies on a column: snow and hail layers, the blocks they take, whether hail is on top. */
    private record Col(int snow, int hail, int blocks, boolean powder, boolean hailTop) {}

    private static Col read(ServerLevel ow, BlockPos top) {
        int sn = 0, hl = 0, n = 0; boolean pw = false, ht = false;
        for (int i = 0; i < 9; i++) {
            BlockState b = ow.getBlockState(top.above(i));
            if (!ours(b)) break;
            n = i + 1;
            if (b.is(Blocks.POWDER_SNOW)) { sn += 8; pw = true; ht = false; continue; }
            int l = b.getValue(SnowLayerBlock.LAYERS);
            ht = b.is(HAIL) || b.is(HAIL_S);
            if (ht) hl += l; else sn += l;
        }
        return new Col(sn, hl, n, pw, ht);
    }

    /**
     * One run of n layers from height a (layers above the first block's floor, negative on a slab) into want[]; first
     * free block `cell`. Returns the next free block, or -1 when the run would start more than a block down.
     */
    private static int run(BlockState[] want, int cell, int a, int n, boolean hail, boolean path) {
        cell = Math.max(cell, Math.floorDiv(a + 7, 8));
        int d = cell * 8 - a;
        if (d > 8) return -1;
        while (n > 0 && cell < want.length) {
            int l = Math.min(8, n);
            want[cell++] = (d == 0 && !path ? (hail ? HAIL : Blocks.SNOW).defaultBlockState()
                    : (hail ? HAIL_S : SNOW_S).defaultBlockState().setValue(dev.mcweather.hail.SunkenLayerBlock.DROP, d)).setValue(SnowLayerBlock.LAYERS, l);
            n -= l;
        }
        return cell;
    }

    /** Where both are too thin to show as two on a slab, the upper one is drawn for both. */
    private static void lay(ServerLevel ow, BlockPos top, Col c, int snow, int hail, int low, boolean hailTop) {
        BlockState[] want = new BlockState[12];
        boolean path = low == 1;                                              // everything 1 px lower
        int a0 = low == 4 ? -4 : 0, lowN = hailTop ? snow : hail, topN = hailTop ? hail : snow, cell = 0;
        if (c.powder && hailTop && snow == c.snow) {
            int full = snow / 8;
            for (int i = 0; i < full && i < want.length; i++) want[i] = ow.getBlockState(top.above(i));
            cell = full; lowN = snow;
            if (snow % 8 > 0 && cell < want.length) want[cell++] = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, snow % 8);
        } else if (lowN > 0) cell = run(want, 0, a0, lowN, !hailTop, path);
        if (topN > 0 && run(want, cell, a0 + lowN, topN, hailTop, path) < 0) {
            java.util.Arrays.fill(want, null);
            run(want, 0, a0, lowN + topN, hailTop, path);
        }
        int n = 0;
        while (n < want.length && want[n] != null) n++;
        for (int i = 0; i < n; i++) {
            BlockState cur = ow.getBlockState(top.above(i));
            boolean free = cur.isAir() || cur.is(Blocks.LEAF_LITTER) || snow > 0 && cur.canBeReplaced() && cur.getFluidState().isEmpty()
                    && !(cur.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock);
            if (!ours(cur) && !free) { if (i == 0) return; n = i; break; }
        }
        for (int i = 0; i < n; i++) {
            BlockPos at = top.above(i);
            BlockState cur = ow.getBlockState(at);
            if (cur == want[i]) continue;
            if (!want[i].is(Blocks.POWDER_SNOW)) Block.pushEntitiesUp(cur, want[i], ow, at);
            ow.setBlock(at, want[i], Block.UPDATE_CLIENTS);
        }
        for (int i = c.blocks - 1; i >= n; i--)
            if (ours(ow.getBlockState(top.above(i)))) ow.setBlock(top.above(i), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
    }

    private static boolean hailOnTop(WeatherState.Snapshot snap, double x, double z, Col c) {
        if (Hail.at(snap, x, z).any()) return true;
        WeatherState.Grid g = snap == null ? null : snap.at(x, z);
        if (g != null && g.sample("snow", x, z) > 0.05f) return false;
        return c.hail == 0 && c.snow == 0 || c.hailTop;
    }

    /** May layers start here (nothing on it yet)? */
    private static boolean base(ServerLevel ow, BlockPos top, int low, boolean hail) {
        BlockState cur = ow.getBlockState(top);
        if (hail) { if (!(cur.isAir() || cur.is(Blocks.LEAF_LITTER))) return false; }
        else if (!(cur.isAir() || cur.is(Blocks.LEAF_LITTER) || cur.canBeReplaced() && cur.getFluidState().isEmpty()
                && !(cur.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock))) return false;
        return low != 0 || Blocks.SNOW.defaultBlockState().canSurvive(ow, top);
    }

    /** Lay out `n` layers on the column starting at `base` (powder: the upper full blocks as powder snow). */
    private static final int SINK = 2;
    private static void build(ServerLevel ow, BlockPos base, int have, int haveBlocks, int n, boolean powder) {
        BlockState[] want = new BlockState[Math.max(haveBlocks, (n + 7) / 8 + 1)];
        int full = n / 8, rem = n % 8, k = 0;
        if (powder && full >= 1) {
            for (int i = 0; i < full; i++)                                   // SINK blocks deep: what lies below is pressed firm
                want[k++] = i < full - SINK ? Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 8) : Blocks.POWDER_SNOW.defaultBlockState();
            if (rem > 0) want[k++] = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, rem);
        } else {
            for (int i = 0; i < full; i++) want[k++] = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 8);
            if (rem > 0) want[k++] = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, rem);
        }
        // bottom up for new snow (each layer needs a full one under it), top down for removal
        for (int i = 0; i < want.length; i++) {
            if (want[i] == null) continue;
            BlockPos at = base.above(i);
            BlockState cur = ow.getBlockState(at);
            if (cur == want[i]) continue;
            if (cur.is(dev.mcweather.ArwenWeather.HAIL_LAYER)
                    || !snowy(cur) && !(cur.isAir() || cur.canBeReplaced() && cur.getFluidState().isEmpty())) return;
            if (want[i].is(Blocks.SNOW) && !(i > 0 && want[i - 1] != null && want[i - 1].is(Blocks.POWDER_SNOW))) Block.pushEntitiesUp(cur, want[i], ow, at);
            ow.setBlock(at, want[i], Block.UPDATE_CLIENTS);
        }
        for (int i = want.length - 1; i >= 0; i--) {
            if (want[i] != null) continue;
            BlockPos at = base.above(i);
            if (snowy(ow.getBlockState(at))) ow.setBlock(at, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }

    /** Layers of snow with its drifts where nothing stands above. open: drifts lie here too. */
    private static int full(SnowMap.At m, Lee.Heights hts, int x, int z, float str, float loose, boolean open) {
        float lee = 1, eqNow = 0, tp = 0;
        int q = ((z & 15) << 4) | (x & 15);
        if (str > 0) {
            Drift.Chunk c = shape(hts, x >> 4, z >> 4, SnowMap.sector(m.dx(), m.dz()));
            lee = Drift.leeAt(c, q);
            if (open) { eqNow = c.eq[q]; tp = c.top[q]; }
        }
        int nh = 0;
        float[] sup = m.s();
        if (open && sup != null) {
            boolean[] used = new boolean[SECTORS];
            while (nh < H_MAX) {
                int best = -1;
                for (int k = 0; k < SECTORS; k++) if (!used[k] && sup[k] > H_MIN && (best < 0 || sup[k] > sup[best])) best = k;
                if (best < 0) break;
                used[best] = true;
                Drift.Chunk c = shape(hts, x >> 4, z >> 4, best);
                H_EQ[nh] = c.eq[q]; H_OB[nh] = c.obst[q]; H_LIP[nh] = c.lip[q]; H_SUP[nh] = sup[best];
                nh++;
            }
        }
        return Drift.layers(m.depth(), loose, str, lee, eqNow, tp, nh, H_EQ, H_OB, H_LIP, H_SUP);
    }

    // Under trees
    private static final int RAY = 8;
    private static final int[] RX = {1, 1, 0, -1, -1, -1, 0, 1}, RZ = {0, 1, 1, 1, 0, -1, -1, -1};

    /**
     * The first block above the ground below a crown (leaves, branches, plants and snow are passed), null: water, or
     * none within 48.
     */
    private static BlockPos floor(ServerLevel ow, BlockPos top) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(top.getX(), top.getY() - 1, top.getZ());
        for (int i = 0; i < 48 && p.getY() > ow.getMinY(); i++, p.move(0, -1, 0)) {
            BlockState b = ow.getBlockState(p);
            if (!b.getFluidState().isEmpty()) return null;
            if (!passes(b)) return p.above().immutable();
        }
        return null;
    }
    private static boolean passes(BlockState b) { return !b.blocksMotion() || b.is(net.minecraft.tags.BlockTags.LEAVES) || b.is(net.minecraft.tags.BlockTags.LOGS) || ours(b); }

    /**
     * Blocks from here to the open sky in a direction: RAY + 1 when the trees go on, -1 when a wall or a bank is in
     * the way.
     */
    private static int toSky(ServerLevel ow, BlockPos g, double dx, double dz) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int k = 1; k <= RAY; k++) {
            p.set((int) Math.floor(g.getX() + 0.5 + dx * k), g.getY() + 1, (int) Math.floor(g.getZ() + 0.5 + dz * k));
            if (!dev.mcweather.Keys.there(ow, p.getX() >> 4, p.getZ() >> 4)) return RAY + 1;
            if (!passes(ow.getBlockState(p))) return -1;
            if (ow.getHeight(Heightmap.Types.MOTION_BLOCKING, p.getX(), p.getZ()) <= g.getY() + 2) return k;
        }
        return RAY + 1;
    }

    /**
     * Share of the open ground's snow (and drifts) that lies under a crown: some sifts through, more near its edge,
     * and the wind blows it in from the open side; little right at a trunk. 0 where walls stand all round (a roof of
     * leaves).
     */
    private static double share(ServerLevel ow, BlockPos g, float str, double ux, double uz) {
        double near = 99; boolean any = false;
        for (int i = 0; i < 8; i++) {
            int k = toSky(ow, g, RX[i], RZ[i]); if (k < 0) continue;
            any = true; if (k <= RAY) near = Math.min(near, k * ((i & 1) == 1 ? 1.41 : 1));
        }
        if (!any) return 0;
        double f = 0.3 + 0.5 * Math.exp(-(near - 1) / 1.5), v = Math.hypot(ux, uz);
        if (str > 0 && v > 0) { int k = toSky(ow, g, -ux / v, -uz / v); if (k > 0 && k <= RAY) f += (1 - f) * Math.min(1, 1.5 * str) * Math.exp(-(k - 1) / 5.0); }
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) if (dev.mcweather.Keys.there(ow, g.relative(d)) && ow.getBlockState(g.relative(d)).is(net.minecraft.tags.BlockTags.LOGS)) return 0.6 * f;
        return f;
    }

    /** The ground under a tree, as surface() does the open one. */
    private static void under(ServerLevel ow, Lee.Heights hts, BlockPos top, SnowMap.At m, float t2, double tf, boolean settle) {
        BlockPos g = floor(ow, top); if (g == null || g.getY() >= top.getY()) return;
        Col col = read(ow, g); int have = col.snow, want = 0;
        if (col.hail > 0 || have > NATURAL_LAYERS || dev.mcweather.hail.SunkenLayerBlock.low(ow.getBlockState(g.below())) != 0) return;
        if (m == null) { if (!(t2 > 1.0f) || have == 0) return; }
        else {
            if (have == 0 && !base(ow, g, 0, false)) return;
            float str = Drift.strength(Math.hypot(m.dx(), m.dz()), m.t2()), loose = Drift.loose(m.depth(), m.fresh(), m.t2());
            int n = full(m, hts, g.getX(), g.getZ(), str, loose, true);
            want = n == 0 ? 0 : (int) Math.round(n * share(ow, g, str, m.dx(), m.dz()));
            if (m.depth() < 6 && !(t2 > 1.0f) && want < have) want = have;
        }
        if (want == have || !settle && RNG.nextDouble() >= Math.min(1.0, 0.5 + tf)) return;
        int n = settle ? want : have + Integer.signum(want - have); build(ow, g, have, col.blocks, n, n >= 8);
        if (settle) devChanged++;
    }

    /**
     * The ground below eaves, a balcony or an overhanging rock: snow blows in and drifts there as beside it, less
     * without wind and further in. Only where the open sky is one or two blocks away, so rooms and deep porches stay
     * clear.
     */
    private static void eaves(ServerLevel ow, Lee.Heights hts, BlockPos top, SnowMap.At m, float t2, double tf, boolean settle) {
        int x = top.getX(), z = top.getZ(), low = Integer.MAX_VALUE;
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) for (int k = 1; k <= 2; k++) {
            int a = x + d.getStepX() * k, b = z + d.getStepZ() * k; if (!dev.mcweather.Keys.there(ow, a >> 4, b >> 4)) return;
            low = Math.min(low, ow.getHeight(Heightmap.Types.MOTION_BLOCKING, a, b));
        }
        if (low > top.getY() - 2 || top.getY() - low > 24) return;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(x, top.getY() - 2, z); int gap = 0; BlockPos g = null;
        for (; p.getY() >= low - 2; p.move(0, -1, 0)) {
            BlockState b = ow.getBlockState(p); if (!b.getFluidState().isEmpty()) return;
            if (!b.blocksMotion() || ours(b)) { gap++; continue; }
            if (gap > 0) { g = p.above().immutable(); break; }
        }
        if (g == null) return;
        // the open column beside it, on the same ground: up the wind if there is one
        double best = 0; int ox = 0, oz = 0, far = 9; double v = m == null ? 0 : Math.hypot(m.dx(), m.dz());
        for (int k = 1; k <= 2; k++) for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            int a = x + d.getStepX() * k, b = z + d.getStepZ() * k, y = ow.getHeight(Heightmap.Types.MOTION_BLOCKING, a, b);
            if (y > g.getY() + 1 || y < g.getY() - 2) continue;
            boolean free = true; for (int q = 1; q < k; q++) free &= !ow.getBlockState(new BlockPos(x + d.getStepX() * q, g.getY() + 1, z + d.getStepZ() * q)).blocksMotion();
            if (!free) continue;
            double w = 3 - k + (v > 0 ? 0.5 - 0.5 * (m.dx() * d.getStepX() + m.dz() * d.getStepZ()) / v : 0);
            if (w > best) { best = w; ox = a; oz = b; far = k; }
        }
        if (far > 2) return;
        Col col = read(ow, g); int have = col.snow, want = 0;
        if (col.hail > 0 || have > NATURAL_LAYERS || dev.mcweather.hail.SunkenLayerBlock.low(ow.getBlockState(g.below())) != 0) return;
        if (m == null) { if (!(t2 > 1.0f) || have == 0) return; }
        else {
            if (have == 0 && !base(ow, g, 0, false)) return;
            float str = Drift.strength(v, m.t2()), blown = 0; if (m.s() != null) for (float q : m.s()) blown += q;
            double w = Math.min(1, Math.max(3 * str, blown / 5));
            want = (int) Math.round(full(m, hts, ox, oz, str, Drift.loose(m.depth(), m.fresh(), m.t2()), true) * (far == 1 ? 0.35 + 0.6 * w : 0.1 + 0.6 * w));
            want = Math.min(want, 8 * gap - 1);
            if (m.depth() < 6 && !(t2 > 1.0f) && want < have) want = have;
        }
        if (want == have || !settle && RNG.nextDouble() >= Math.min(1.0, 0.5 + tf)) return;
        int n = settle ? want : have + Integer.signum(want - have); build(ow, g, have, col.blocks, n, n >= 8);
        if (settle) devChanged++;
    }

    /**
     * One surface column: snow follows the snow map (depth, fresh powder, drifts), lakes freeze and thaw with the
     * skin temperature.
     */
    private static void surface(ServerLevel ow, WeatherState.Snapshot snap, Lee.Heights hts, int x, int z, double speed, boolean settle) {
        double cx = x + 0.5, cz = z + 0.5;
        WeatherState.Grid g = snap == null ? null : snap.at(cx, cz);
        BlockPos top = ow.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, new BlockPos(x, 0, z));
        double tf = speed / 24.0;
        dev.mcweather.micro.MicroSky.Local here = null;
        if (g != null) {
            here = dev.mcweather.micro.Micro.at(g, cx, cz);
            float t2 = here.t, tsk = here.tsk;
            BlockPos gb = top.below();
            if (Float.isFinite(tsk) && Float.isFinite(t2) && ice(ow, gb, ow.getBlockState(gb), tsk, t2, settle ? 1e9 : tf)) return;
        }
        Col col = read(ow, top);
        int have = col.snow, blocks = col.blocks;
        boolean havePowder = col.powder; int low = dev.mcweather.hail.SunkenLayerBlock.low(ow.getBlockState(top.below()));
        if (have > NATURAL_LAYERS) return;
        SnowMap.At m = dev.mcweather.micro.Micro.snowAt(cx, cz, here != null ? here.t : Float.NaN);
        float t2 = m != null ? m.t2() : here != null ? here.t : Float.NaN;
        if (ow.getBlockState(top.below()).is(net.minecraft.tags.BlockTags.LEAVES)) under(ow, hts, top, m, t2, tf, settle);
        else eaves(ow, hts, top, m, t2, tf, settle);
        int want;
        boolean powder = false;
        if (m == null) {
            // the map has no snow here: melt what the world has only where it is warm
            if (!(t2 > 1.0f) || have == 0) return;
            want = 0;
        } else {
            float str = Drift.strength(Math.hypot(m.dx(), m.dz()), m.t2());
            float loose = Drift.loose(m.depth(), m.fresh(), m.t2());
            // under a tree canopy the snow lies on the leaves: no drift up there, and a trunk is no wall top
            want = full(m, hts, x, z, str, loose, !ow.getBlockState(top.below()).is(net.minecraft.tags.BlockTags.LEAVES));
            powder = want >= 8;
            if (m.depth() < 6 && !(t2 > 1.0f) && want < have) want = have;    // thin model snow: the world's own snow stays in the cold
        }
        if (want == have && powder == havePowder) return;
        if (blocks == 0 && !base(ow, top, low, false)) return;
        boolean plain = low == 0 && col.hail == 0;                               // snow alone on a full block
        if (!plain && !havePowder) { if (want == have) return; powder = false; }
        int next = want;
        if (!settle) {
            if (RNG.nextDouble() >= Math.min(1.0, 0.5 + tf)) return;
            next = have + Integer.signum(want - have);
            if (next == have) next = want;
        }
        if (plain) build(ow, top, have, blocks, next, powder && next >= 8);
        else {
            boolean on = hailOnTop(snap, cx, cz, col);
            if (low == 4 && on && col.snow == 0 && col.hail > 0) {
                if (want < 4) return;
                next = 4;
            }
            lay(ow, top, col, Math.max(0, next), col.hail, low, on);
        }
        if (settle) devChanged++;
    }
    static int devChanged, devSettled;

    // Hail on the ground
    private static final int HAIL_VISITS = 64, HAIL_REACH = 48;

    /**
     * One column's hail cover towards the hail map: straight there on settle, else one layer per visit. Hail lies on
     * the top of the column (on leaves too), on slabs and on snow; snow falls on it in turn.
     */
    private static void hail(ServerLevel ow, WeatherState.Snapshot snap, int x, int z, boolean settle) {
        BlockPos top = ow.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, new BlockPos(x, 0, z));
        int want = HailMap.isEmpty() ? 0 : HailMap.layers(x + 0.5, z + 0.5, x, z);
        BlockState first = ow.getBlockState(top);
        if (want == 0 && !ours(first)) return;
        Col c = read(ow, top);
        if (want == c.hail || c.snow > NATURAL_LAYERS) return;
        int low = dev.mcweather.hail.SunkenLayerBlock.low(ow.getBlockState(top.below()));
        if (c.blocks == 0 && !base(ow, top, low, true)) return;
        boolean on = hailOnTop(snap, x + 0.5, z + 0.5, c);
        if (low == 4 && c.hail == 0 && c.snow > 0 && !on) return;
        int next = Math.max(0, settle ? want : c.hail + Integer.signum(want - c.hail));
        lay(ow, top, c, c.snow, next, low, on);
    }
    static final boolean DEV = Boolean.getBoolean("arwen.devShots");

    /**
     * An ice block that stands on dry ground with a current beside it that runs lower than its top. (The ice of a
     * lake lies in the ground: a flood runs over it.)
     */
    static boolean inCurrent(ServerLevel ow, BlockPos at) {
        BlockState under = ow.getBlockState(at.below()); if (!under.getFluidState().isEmpty() || !under.blocksMotion()) return false;
        for (int d = 0; d < 4; d++) {
            var f = dev.mcweather.river.Rivers.flowAt(at.getX() + 0.5 + (d == 0 ? 1 : d == 1 ? -1 : 0), at.getZ() + 0.5 + (d == 2 ? 1 : d == 3 ? -1 : 0));
            if (f != null && f.speed() > 0.2 && f.surface() > at.getY() && f.surface() - f.depth() < at.getY() + 0.6) return true;
        }
        return false;
    }

    private static boolean ice(ServerLevel ow, BlockPos at, BlockState s, float tsk, float t2, double tf) {
        if (s.is(Blocks.WATER) && s.getFluidState().isSource()) {
            if (!(tsk < -2.0f && t2 < 0.0f) || FloodMap.isFlood(at.getX(), at.getY(), at.getZ())) return false;
            double p = Math.min(1.0, (-2.0 - tsk) / 6.0) * tf;
            if (RNG.nextDouble() < p) ow.setBlockAndUpdate(at, Blocks.ICE.defaultBlockState());
            return true;
        }
        if (s.is(Blocks.ICE)) {
            if (!(tsk > 1.0f)) return false;
            double p = Math.min(1.0, (tsk - 1.0) / 4.0) * tf;
            if (RNG.nextDouble() < p) ow.setBlockAndUpdate(at, Blocks.WATER.defaultBlockState());
            return true;
        }
        return false;
    }

    private static final double CG_FRACTION = 0.15 * 0.6;

    /**
     * Cloud-to-ground strikes within 160 blocks, once a second. The rate comes from the model's lightning threat
     * (`ltg`, flashes per km2 per model minute); without it heavy rain (> 20 mm/h) stands in for the core.
     */
    private static void lightning(ServerLevel ow, WeatherState.Snapshot snap, ServerPlayer p) {
        final int n = 16;
        double rb = 160, areaKm2 = Math.PI * Math.pow(rb * WorldScale.h / 1000.0, 2);
        double speed = Double.isFinite(WeatherState.achieved) && WeatherState.achieved >= 0 ? WeatherState.achieved : 1.0;
        int strikes = 0;
        for (int i = 0; i < n && strikes < 1; i++) {
            double a = RNG.nextDouble() * Math.PI * 2, r = rb * Math.sqrt(RNG.nextDouble());
            int x = (int) Math.floor(p.getX() + r * Math.cos(a)), z = (int) Math.floor(p.getZ() + r * Math.sin(a));
            WeatherState.Grid g = snap.at(x, z);
            if (g == null) continue;
            float l = g.sample("ltg", x, z);
            double prob;
            if (Float.isFinite(l)) {
                if (!(l > 0)) continue;
                prob = l * CG_FRACTION * (areaKm2 / n) * speed / 60.0;
            } else {
                float rr = g.sample("rain", x, z) + Math.max(0f, g.sample("snow", x, z));
                if (!(rr > 20f)) continue;
                prob = 0.06 * Math.min(1.0, (rr - 20.0) / 30.0) / 4.0;
            }
            if (RNG.nextDouble() >= Math.min(1.0, prob)) continue;
            if (!dev.mcweather.Keys.there(ow, x >> 4, z >> 4)) continue;
            dev.mcweather.strike.Strikes.strike(ow, x, z, Math.max(0f, g.sample("rain", x, z)));
            strikes++;
        }
    }
}
