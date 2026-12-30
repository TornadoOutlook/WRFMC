package dev.mcweather.strike;

import dev.mcweather.link.FloodMap;
import dev.mcweather.wind.CrackedGlass;
import dev.mcweather.wind.WindDamage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * What a ground strike does to what it hits, by its peak current. Trees: a strip of bark blown off down the trunk,
 * the crown thinned, from ~45 kA on ever more often the top shattered. Buildings: blocks blown out of the roof (few
 * for the usual 30 kA, a hole for 100+; harder materials lose less), windows around cracked. Open ground: a scorched
 * patch, a small crater for strong ones; sand melts to glass.
 */
public final class StrikeDamage {
    private StrikeDamage() {}

    /** Settings screen: strikes may change blocks. */
    public static volatile boolean enabled = true;
    private static final int SET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final RandomSource R = RandomSource.create();

    /** What happened, for the map ("" = nothing to see). */
    static String apply(ServerLevel l, BlockPos at, float kA, float rainMmH, boolean creature, boolean mayBurn) {
        if (!enabled) return "";
        BlockState hit = l.getBlockState(at);
        if (hit.getBlock() instanceof LightningRodBlock || l.getBlockState(at.above()).getBlock() instanceof LightningRodBlock
                || hit.getFluidState().is(FluidTags.WATER)) return "";
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)          // the work reaches ~16 blocks around
            if (l.getChunkSource().getChunkNow((at.getX() >> 4) + x, (at.getZ() >> 4) + z) == null) return "";
        double ia = Math.abs(kA) * (creature ? 0.4 : 1), eff = Strikes.metal(hit) ? 0.3 * ia : ia;
        Set<Long> cols = new HashSet<>();
        String did = null; boolean fuel = hit.ignitedByLava();
        if (hit.is(BlockTags.LEAVES) || hit.is(BlockTags.LOGS)) did = tree(l, at, eff, cols);
        if (did == null) did = ground(l, at, hit, eff, cols);
        windows(l, at, eff);
        WindDamage.settle(l);
        for (long c : cols) FloodMap.rebase(l, BlockPos.getX(c), BlockPos.getZ(c));
        if (mayBurn && R.nextDouble() < fireChance(ia, kA > 0, rainMmH, fuel) && fire(l, at, 1 + (int) (ia / 80))) did = did.isEmpty() ? "fire" : did + ", fire";
        l.sendParticles(ParticleTypes.LARGE_SMOKE, at.getX() + 0.5, at.getY() + 1.2, at.getZ() + 0.5, 6 + (int) Math.min(30, ia / 4), 0.5, 0.4, 0.5, 0.02);
        return did;
    }

    /**
     * A median strike on a tree: 6 % in the dry, 2.4 % in light rain, 0.6 % in a downpour. Positive strokes burn
     * longer.
     */
    static double fireChance(double ia, boolean positive, float rain, boolean fuel) {
        double p = 0.03 * Math.pow(ia / 30, 0.7) * (positive ? 2 : 1) * (fuel ? 2 : 0.6);
        return Math.min(0.25, p * (rain < 0.5f ? 1 : rain < 5 ? 0.4 : 0.1));
    }

    /** What the strike can blow out, in units of block cost: 0.4 at 10 kA, 1.5 at 30, 7 at 100, 18 at 200. */
    static double budget(double ia) { return 1.5 * Math.pow(ia / 30, 1.3); }
    static double cost(BlockState s) { return 0.6 + 0.35 * s.getBlock().getExplosionResistance(); }

    // Trees
    private static String tree(ServerLevel l, BlockPos at, double ia, Set<Long> cols) {
        BlockPos log = nearestLog(l, at);
        if (log == null) return null;
        Set<BlockPos> all = new HashSet<>(); ArrayDeque<BlockPos> q = new ArrayDeque<>(); all.add(log); q.add(log);
        while (!q.isEmpty() && all.size() < 700) {
            BlockPos p = q.poll();
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) for (int c = -1; c <= 1; c++) {
                BlockPos n = p.offset(a, b, c); if (all.contains(n)) continue;
                BlockState s = l.getBlockState(n);
                if (WindDamage.treeLog(s)) { if (Math.abs(n.getX() - log.getX()) <= 8 && Math.abs(n.getZ() - log.getZ()) <= 8) { all.add(n); q.add(n); } }
                else if (Math.abs(a) + Math.abs(b) + Math.abs(c) == 1 && !WindDamage.isNatural(s)) return null;
            }
        }
        // the channel's way: from the struck limb down the wood
        List<BlockPos> path = new ArrayList<>(); Set<BlockPos> been = new HashSet<>();
        for (BlockPos p = log; p != null && been.add(p); ) {
            path.add(p); BlockPos best = null;
            for (int b = -1; b <= 0 && best == null; b++) for (int a = -1; a <= 1; a++) for (int c = -1; c <= 1; c++) {
                BlockPos n = p.offset(a, b, c);
                if (!all.contains(n) || been.contains(n)) continue;
                if (best == null || Math.abs(a) + Math.abs(c) < Math.abs(best.getX() - p.getX()) + Math.abs(best.getZ() - p.getZ())) best = n;
            }
            p = best;
        }
        int foot = path.get(path.size() - 1).getY(), height = log.getY() - foot + 1;
        int leaves = crown(l, at, ia);
        double pBreak = Math.max(0, Math.min(0.95, (ia - 45) / 120));
        boolean broken = height >= 4 && R.nextDouble() < pBreak;
        int above = Integer.MAX_VALUE;
        if (broken) {
            above = foot + Math.max(1, (int) Math.round(height * (0.85 - 0.7 * Math.min(1, ia / 200) * (0.5 + 0.5 * R.nextDouble()))));
            BlockState w = l.getBlockState(log); int n = 0;
            List<BlockPos> top = new ArrayList<>();
            for (BlockPos p : all) if (p.getY() > above) top.add(p);
            top.sort(Comparator.comparingInt((BlockPos p) -> -p.getY()));
            for (BlockPos p : top) {
                BlockState s = l.getBlockState(p); WindDamage.take(l, p, s); cols.add(BlockPos.asLong(p.getX(), 0, p.getZ()));
                if (n < 14 && R.nextFloat() < 0.4f && splinter(l, log.getX(), foot, log.getZ(), s, cols)) n++;
            }
            l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, w), log.getX() + 0.5, above + 1, log.getZ() + 0.5, 80, 1.2, 1.5, 1.2, 0.2);
        }
        double share = Math.max(0.12, Math.min(1, (ia - 5) / 60));
        int len = (int) Math.ceil(path.size() * share), bare = 0;
        for (int i = 0; i < len && i < path.size() - 1; i++) {
            BlockPos p = path.get(i); if (p.getY() > above) { len++; continue; }
            if (R.nextFloat() < 0.88f && strip(l, p)) bare++;
        }
        if (bare > 0) l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, l.getBlockState(path.get(path.size() - 1))), log.getX() + 0.5, foot + height * 0.6, log.getZ() + 0.5, 40, 0.6, height * 0.3, 0.6, 0.15);
        l.playSound(null, at, SoundEvents.WOOD_BREAK, SoundSource.WEATHER, broken ? 5f : 2.5f, broken ? 0.5f : 0.7f);
        if (ia > 60) scorch(l, path.get(path.size() - 1).below(), ia * 0.5, cols);
        return broken ? "top shattered" : bare > 0 ? "bark blown off" : leaves > 0 ? "leaves torn off" : "";
    }

    private static BlockPos nearestLog(ServerLevel l, BlockPos at) {
        if (WindDamage.treeLog(l.getBlockState(at))) return at;
        Set<BlockPos> seen = new HashSet<>(); List<BlockPos> ring = List.of(at); seen.add(at);
        for (int d = 0; d < 7; d++) {
            List<BlockPos> next = new ArrayList<>();
            for (BlockPos p : ring) for (Direction dir : Direction.values()) {
                BlockPos n = p.relative(dir); if (!seen.add(n)) continue;
                BlockState s = l.getBlockState(n);
                if (WindDamage.treeLog(s)) return n;
                if (s.is(BlockTags.LEAVES)) next.add(n);
            }
            ring = next;
        }
        return null;
    }

    private static int crown(ServerLevel l, BlockPos at, double ia) {
        double r = Math.min(4.5, 1.2 + ia / 50); int n = 0, k = (int) Math.ceil(r);
        for (int x = -k; x <= k; x++) for (int y = -k - 1; y <= 1; y++) for (int z = -k; z <= k; z++) {
            double d = Math.sqrt(x * x + y * y * 0.6 + z * z);
            if (d > r || R.nextDouble() > 1.15 - d / r) continue;
            BlockPos p = at.offset(x, y, z); BlockState s = l.getBlockState(p);
            if (s.is(BlockTags.LEAVES)) { WindDamage.take(l, p, s); n++; }
        }
        return n;
    }

    private static boolean strip(ServerLevel l, BlockPos p) {
        BlockState s = l.getBlockState(p); Block b = WindDamage.stripped(s.getBlock());
        if (b == null) return false;
        BlockState n = b.defaultBlockState();
        if (n.hasProperty(RotatedPillarBlock.AXIS) && s.hasProperty(RotatedPillarBlock.AXIS)) n = n.setValue(RotatedPillarBlock.AXIS, s.getValue(RotatedPillarBlock.AXIS));
        l.setBlock(p, n, SET);
        return true;
    }

    /** A piece of the trunk thrown to the ground nearby. */
    private static boolean splinter(ServerLevel l, int x, int y, int z, BlockState s, Set<Long> cols) {
        double a = R.nextDouble() * Math.PI * 2, d = 2 + 5 * R.nextDouble();
        int px = x + (int) Math.round(Math.cos(a) * d), pz = z + (int) Math.round(Math.sin(a) * d);
        if (s.hasProperty(RotatedPillarBlock.AXIS)) s = s.setValue(RotatedPillarBlock.AXIS, R.nextBoolean() ? Direction.Axis.X : Direction.Axis.Z);
        if (!WindDamage.strew(l, new BlockPos(px, y, pz), s)) return false;
        cols.add(BlockPos.asLong(px, 0, pz));
        return true;
    }

    // Buildings and open ground
    private static String ground(ServerLevel l, BlockPos at, BlockState hit, double ia, Set<Long> cols) {
        if (hit.is(BlockTags.SAND)) return melt(l, at, ia, cols);
        boolean wild = WindDamage.isNatural(hit) || hit.is(BlockTags.ICE);
        double left = budget(ia) * (wild ? 0.5 : 1);
        if (!wild && left < cost(hit) && R.nextDouble() < left / cost(hit)) left = cost(hit);
        BlockParticleOption dust = new BlockParticleOption(ParticleTypes.BLOCK, hit);
        record Next(BlockPos p, double d) {}
        PriorityQueue<Next> q = new PriorityQueue<>(Comparator.comparingDouble(Next::d)); Set<BlockPos> seen = new HashSet<>();
        q.add(new Next(at, 0)); seen.add(at); int gone = 0, looked = 0;
        while (!q.isEmpty() && gone < 40 && looked++ < 400) {
            BlockPos p = q.poll().p; BlockState s = l.getBlockState(p);
            boolean air = s.isAir(), spare = s.hasBlockEntity() || s.getBlock().defaultDestroyTime() < 0 || !s.getFluidState().isEmpty() || Strikes.metal(s);
            if (!air && !spare) {
                double c = cost(s);
                if (c > left) { if (gone > 0 || c > 20) continue; break; }
                left -= c; gone++;
                boolean ice = s.is(Blocks.ICE);
                WindDamage.take(l, p, s); cols.add(BlockPos.asLong(p.getX(), 0, p.getZ()));
                if (ice) l.setBlock(p, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                else if (!wild && R.nextInt(3) == 0) Block.popResource(l, p, new net.minecraft.world.item.ItemStack(s.getBlock()));
            }
            for (Direction d : Direction.values()) {
                BlockPos n = p.relative(d);
                if (seen.add(n) && n.distSqr(at) < 49) q.add(new Next(n, Math.sqrt(n.distSqr(at)) * (0.7 + 0.6 * R.nextDouble())));
            }
        }
        if (gone > 0) {
            l.sendParticles(dust, at.getX() + 0.5, at.getY() + 0.8, at.getZ() + 0.5, 20 + 6 * gone, 0.8, 0.6, 0.8, 0.2);
            l.playSound(null, at, hit.getSoundType().getBreakSound(), SoundSource.WEATHER, 3f, 0.6f);
        }
        if (!wild) return gone > 0 ? gone + (gone == 1 ? " block" : " blocks") + " blown out" : "";
        int burnt = scorch(l, at, ia, cols);
        return gone > 0 ? "small crater" : burnt > 0 ? "ground scorched" : "";
    }

    /** Turf burnt to bare earth, plants gone, snow melted, in a ragged patch 1 to 5 blocks wide. */
    private static int scorch(ServerLevel l, BlockPos at, double ia, Set<Long> cols) {
        double r = Math.min(4.5, 0.8 + ia / 45); int k = (int) Math.ceil(r), n = 0;
        for (int x = -k; x <= k; x++) for (int z = -k; z <= k; z++) {
            double d = Math.sqrt(x * x + z * z); if (d > r || d > 0 && R.nextDouble() < 0.9 * d / r) continue;
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(at.getX() + x, at.getY() + 3, at.getZ() + z);
            for (int i = 0; i < 9; i++, p.move(Direction.DOWN)) {
                BlockState s = l.getBlockState(p);
                if (s.isAir()) continue;
                if (!s.getFluidState().isEmpty()) break;
                if (s.is(Blocks.SNOW) || s.canBeReplaced() || s.is(BlockTags.FLOWERS)) { WindDamage.take(l, p.immutable(), s); cols.add(BlockPos.asLong(p.getX(), 0, p.getZ())); n++; continue; }
                if (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM) || s.is(Blocks.MOSS_BLOCK)) {
                    l.setBlock(p, (R.nextInt(3) == 0 ? Blocks.DIRT : Blocks.COARSE_DIRT).defaultBlockState(), SET); n++;
                }
                break;
            }
        }
        return n;
    }

    /** Fulgurite: a branching root of glass down into the sand. */
    private static String melt(ServerLevel l, BlockPos at, double ia, Set<Long> cols) {
        int n = 0, len = (int) Math.min(7, 1 + Math.floor(ia / 35 + 0.5 * R.nextDouble())); BlockPos p = at;
        for (int i = 0; i < len; i++) {
            if (!l.getBlockState(p).is(BlockTags.SAND)) break;
            l.setBlock(p, Blocks.GLASS.defaultBlockState(), SET); n++;
            BlockPos side = p.relative(Direction.Plane.HORIZONTAL.getRandomDirection(R));
            if (R.nextFloat() < Math.min(0.6, ia / 200) && l.getBlockState(side).is(BlockTags.SAND)) l.setBlock(side, Blocks.GLASS.defaultBlockState(), SET);
            p = p.below();
        }
        return n > 0 ? "sand melted to glass" : "";
    }

    /** The bang: windows close by crack, those right beside a strong strike break. */
    private static void windows(ServerLevel l, BlockPos at, double ia) {
        double r = Math.min(10, 1.5 + ia / 20); int k = (int) r, done = 0; boolean heard = false;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int x = -k; x <= k; x++) for (int y = -k; y <= k; y++) for (int z = -k; z <= k; z++) {
            double d = Math.sqrt(x * x + y * y + z * z); if (d > r) continue;
            BlockState s = l.getBlockState(p.set(at.getX() + x, at.getY() + y, at.getZ() + z));
            if (!WindDamage.isGlass(s) || done >= 60 || R.nextDouble() > Math.min(0.9, ia / 80) * (1 - d / r)) continue;
            BlockPos q = p.immutable(); done++;
            if (CrackedGlass.isCracked(s) || ia > 90 && d < r * 0.4) WindDamage.take(l, q, s); else CrackedGlass.crack(l, q, false);
            if (!heard) { heard = true; l.playSound(null, q, SoundEvents.GLASS_BREAK, SoundSource.WEATHER, 2f, 0.8f); }
        }
    }

    private static boolean fire(ServerLevel l, BlockPos at, int n) {
        if (!l.canSpreadFireAround(at)) return false;
        List<BlockPos> spots = new ArrayList<>();
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) for (int y = 2; y >= -3; y--) {
            BlockPos p = at.offset(x, y, z);
            if (l.getBlockState(p).isAir() && BaseFireBlock.getState(l, p).canSurvive(l, p)) spots.add(p);
        }
        spots.sort(Comparator.comparingDouble(p -> p.distSqr(at)));
        int lit = 0;
        for (BlockPos p : spots) { if (lit >= n) break; l.setBlockAndUpdate(p, BaseFireBlock.getState(l, p)); lit++; }
        return lit > 0;
    }
}
