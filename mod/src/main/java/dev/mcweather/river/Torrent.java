package dev.mcweather.river;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.FloodMap;
import dev.mcweather.wind.WindDamage;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.*;
import net.minecraft.server.level.*;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.damagesource.*;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.*;

/**
 * What flood water does. The measure is depth x speed (m2/s, one block a metre), as in flood hazard practice: from
 * about 0.5 people lose their footing, past 1 nobody stands and light buildings start to go, past 4 houses of any
 * kind may fail. The first wave carries the trunks and stones of the whole valley: it counts for up to 1.8 times as
 * much (Rivers.Flow.hazard).
 */
public final class Torrent {
    private Torrent() {}

    public static final ResourceKey<DamageType> FLOOD = ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, "flood"));
    static final double SLIP = 0.3, FALL = 0.7, HURT = 1.0, UPROOT = 2.2, DEBRIS = 1.2;
    private static final int PER_TICK = 16, LOOK = 220;
    private static final Random RND = new Random();
    public static volatile int washed, felled;
    private static int tick;

    // The push
    /** What the current adds to an entity's movement this tick, or null. Either side. */
    public static Vec3 push(Entity e) {
        Rivers.Flow f = Rivers.flowAt(e.getX(), e.getZ());
        if (f == null || !e.isInWater() || e.getY() > f.surface() + 0.3) return null;
        double v = f.top(), dv = Math.max(f.hazard(), Math.min(f.depth(), 1) * v); if (v < 0.3) return null;
        // on its feet a body holds out against a weak current, afloat it goes with it
        double grip = e.onGround() ? Math.max(0, Math.min(1, (dv - SLIP) / (FALL - SLIP))) : 1;
        if (e.getBbWidth() < 0.5) grip = Math.max(grip, Math.min(1, dv / SLIP));
        double k = (0.3 + 0.25 * f.front()) * grip * Math.min(1, 0.3 + (f.surface() - e.getY()) / Math.max(0.5, e.getBbHeight()));
        Vec3 m = e.getDeltaMovement(); double dx = (f.sx() * 0.045 * Rivers.SPEED - m.x) * k, dz = (f.sz() * 0.045 * Rivers.SPEED - m.z) * k, dy = 0;
        if (dv > HURT && e instanceof LivingEntity) {
            double s = Math.sin(e.tickCount * 0.21 + e.getId() * 1.7) + 0.4 * Math.sin(e.tickCount * 0.53 + e.getId());
            dy = s > 0 ? -0.055 * Math.min(1, (dv - HURT) / 2.5) : 0.01;
        }
        return new Vec3(dx, dy, dz);
    }

    static void tick(ServerLevel l, Rivers.View v) {
        tick++;
        if (tick % 10 == 0) AFLOAT.removeIf(a -> { if (tick < a.end) return a.it.isRemoved(); if (a.it.getItem().getCount() <= 4) a.it.discard(); return true; });   // a bigger stack: somebody's own wood has joined it
        if (v == null || Rivers.wetChunks().isEmpty()) return;
        Set<Entity> done = new HashSet<>();
        for (ServerPlayer p : l.players()) for (Entity e : l.getEntities((Entity) null, p.getBoundingBox().inflate(112, 64, 112), q -> q.isInWater() && !q.isSpectator())) {
            if (!done.add(e)) continue;
            if (!(e instanceof Player)) { Vec3 c = push(e); if (c != null) { e.setDeltaMovement(e.getDeltaMovement().add(c)); e.hurtMarked |= e instanceof LivingEntity && c.horizontalDistanceSqr() > 1e-3; } }
            if (e instanceof LivingEntity b && (tick + e.getId()) % 10 == 0) hurt(l, b);
        }
        if (FloodMap.wreck) wash(l, v);
    }

    /** Stones, trunks and rubble in the water, walls and rocks a body is thrown against. Every 10 ticks. */
    private static void hurt(ServerLevel l, LivingEntity e) {
        Rivers.Flow f = Rivers.flowAt(e.getX(), e.getZ()); if (f == null || e.isInvulnerable() || e.getY() > f.surface()) return;
        double dv = f.hazard(), v = f.speed(); if (dv < HURT) return;
        if (e instanceof Player p && (p.isCreative() || p.isSpectator())) return;
        boolean fish = e.canBreatheUnderwater();
        double amt = 0;
        if (RND.nextDouble() < Math.min(0.85, 0.15 + 0.14 * dv)) amt = 1.2 + Math.min(5.5, 0.5 * dv);
        if (e.horizontalCollision && v > 2.5) amt += Math.min(6, (v - 1.5) * 1.2);
        if (fish) amt *= 0.25;
        if (!fish && dv > 2 && e.isUnderWater()) e.setAirSupply(e.getAirSupply() - 15);
        if (amt > 0) e.hurtServer(l, new DamageSource(l.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(FLOOD)), (float) amt);
    }

    // What it takes away
    private static final Map<Block, Float> HOLD = new IdentityHashMap<>();
    /** Depth x speed a block stands up to; 0: the flood leaves it (natural ground, trees, metal, obsidian). */
    static float holds(BlockState s) {
        Float f = HOLD.get(s.getBlock()); if (f != null) return f;
        float h = 0, m = WindDamage.mat(s.getBlock());
        if (s.isAir() || s.getBlock() instanceof LiquidBlock || s.getBlock().defaultDestroyTime() < 0) h = 0;
        else if (WindDamage.isGlass(s)) h = 1.0f;
        else if (s.getBlock() instanceof DoorBlock) h = s.is(BlockTags.WOODEN_DOORS) ? 1.0f : 3f;
        else if (m > 0) h = m >= 1.25f ? 5.5f : m >= 1.1f ? 4.2f : m >= 1 ? 1.8f : 0.8f;
        else if (s.is(BlockTags.FENCES) || s.is(BlockTags.FENCE_GATES) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.BEDS)) h = 1.0f;
        else if (s.is(BlockTags.WALLS)) h = 4f;
        else if (s.is(Blocks.PUMPKIN) || s.is(Blocks.MELON) || s.is(Blocks.CARVED_PUMPKIN) || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(BlockTags.CAMPFIRES) || s.is(Blocks.SCAFFOLDING) || s.is(BlockTags.CANDLES) || s.getBlock() instanceof FlowerPotBlock) h = 0.6f;
        else if (!WindDamage.isNatural(s) && s.is(BlockTags.MINEABLE_WITH_AXE)) h = 1.6f;
        HOLD.put(s.getBlock(), h); return h;
    }
    /** Its own share of strength per place, 0.65..1.5. */
    private static double luck(int x, int y, int z) { int h = (x >> 1) * 374761393 + (y >> 1) * 668265263 + (z >> 1) * 1274126177; h = (h ^ h >>> 13) * 1274126177; return 0.65 * Math.pow(2.3, ((h ^ h >>> 16) & 0xffff) / 65535.0); }

    /** A plant, torch, rail or the like where the water wants to go: torn off. Server thread. */
    public static boolean light(ServerLevel l, BlockPos p, BlockState s) {
        if (!s.getFluidState().isEmpty() || !s.getCollisionShape(l, p).isEmpty() || s.getBlock().defaultDestroyTime() < 0 || s.is(Blocks.STRUCTURE_VOID)) return false;
        if (!FloodMap.wreck && s.hasBlockEntity()) return false;
        return l.destroyBlock(p, RND.nextInt(12) == 0);
    }

    private static void wash(ServerLevel l, Rivers.View v) {
        int[] w = v.fierce(); if (w.length == 0) return;
        int gone = 0, tried = 0; BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int e = 0; e < Math.min(LOOK, w.length) && gone < PER_TICK; e++) {
            int o = w[RND.nextInt(w.length)], c = v.cell(o); double q = v.deep()[c] * Math.hypot(v.vx()[c], v.vz()[c]);
            int x = v.x0() + o % Rivers.SPAN + RND.nextInt(Rivers.B), z = v.z0() + o / Rivers.SPAN + RND.nextInt(Rivers.B), g = v.base()[o], top = v.top()[o] == Rivers.NONE ? g : (v.top()[o] + 7) / 8;
            if (g == Rivers.NONE || l.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
            // the column itself, or the one beside it that the current runs against
            if (RND.nextInt(3) > 0) { if (Math.abs(v.vx()[c]) * RND.nextDouble() > Math.abs(v.vz()[c]) * RND.nextDouble()) x += v.vx()[c] > 0 ? 1 + RND.nextInt(2) : -1 - RND.nextInt(2); else z += v.vz()[c] > 0 ? 1 + RND.nextInt(2) : -1 - RND.nextInt(2); }
            else { x += RND.nextInt(3) - 1; z += RND.nextInt(3) - 1; }
            if (l.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
            int from = Integer.MIN_VALUE;
            int skin = Math.max(top, g + 1);
            for (int y = Math.max(g - 1, top - 8); y < skin + 3; y++) {
                BlockState s = l.getBlockState(p.set(x, y, z)); if (s.isAir() || !s.getFluidState().isEmpty() && s.getBlock() instanceof LiquidBlock) continue;
                // a fallen tree in or on the water swims off whole; green leaves stay on as long as their tree stands
                if (s.is(BlockTags.LEAVES) || s.is(BlockTags.OVERWORLD_NATURAL_LOGS) && s.hasProperty(RotatedPillarBlock.AXIS) && s.getValue(RotatedPillarBlock.AXIS).isHorizontal()) {
                    if (tried < 4 && q > DEBRIS * luck(x, 0, z)) {
                        tried++; List<BlockPos> was = WindDamage.sweep(l, p.immutable());
                        if (!was.isEmpty()) { gone += 4; adrift(l, was, s.is(BlockTags.LOGS) ? s : null, v.vx()[c], v.vz()[c]); break; }
                    }
                    continue;
                }
                if (y >= skin) continue;
                if (s.is(BlockTags.LOGS)) {
                    if (q < DEBRIS * 0.65) continue;
                    BlockPos at = p.immutable();
                    if (house(l, at)) { if (q > 3.5 * luck(x, 0, z)) { from = y; break; } continue; }
                    if (!s.is(BlockTags.OVERWORLD_NATURAL_LOGS)) continue;
                    BlockPos foot = at; while (l.getBlockState(foot.below()).is(BlockTags.LOGS)) foot = foot.below();
                    int thick = 0; for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) if ((a != 0 || b != 0) && l.getBlockState(foot.offset(a, 0, b)).is(BlockTags.LOGS)) thick++;
                    if (tried < 4 && q > UPROOT * (thick > 1 ? 1.8 : 1) * luck(x, 0, z)) {
                        tried++;
                        List<BlockPos> was = WindDamage.fell(l, foot);
                        if (was != null) { felled++; gone += 4; adrift(l, was, s, v.vx()[c], v.vz()[c]); break; }
                    }
                    // stumps are washed out
                    if (q > DEBRIS * luck(x, y, z) && !l.getBlockState(at.above()).is(BlockTags.LOGS) && at.getY() - foot.getY() < 3) {
                        WindDamage.take(l, at, s); FloodMap.rebase(l, x, z); gone++;
                    }
                    continue;
                }
                float h = holds(s); if (h > 0 && q > h * luck(x, y, z)) { from = y; break; }
            }
            if (from == Integer.MIN_VALUE) continue;
            column(l, x, from, z, v.vx()[c], v.vz()[c]); gone++;
        }
    }

    private record Afloat(ItemEntity it, int end) {}
    private static final List<Afloat> AFLOAT = new ArrayList<>();
    private static final int MOST = 60;
    /** (Things out of chests are not among them.) */
    private static void afloat(ServerLevel l, ItemEntity it) {
        if (AFLOAT.size() >= MOST) return;
        if (l.addFreshEntity(it)) AFLOAT.add(new Afloat(it, tick + (RND.nextInt(5) > 0 ? 80 + RND.nextInt(120) : 600 + RND.nextInt(600))));
    }

    /** The tree is gone from its place: the water closes over it, some of its wood swims along. */
    private static void adrift(ServerLevel l, List<BlockPos> was, BlockState log, float vx, float vz) {
        BlockPos low = was.get(0); for (BlockPos p : was) if (p.getY() < low.getY()) low = p;
        Set<Long> cols = new HashSet<>(); for (BlockPos p : was) if (p.getY() < low.getY() + 3 && cols.add(BlockPos.asLong(p.getX(), 0, p.getZ()))) FloodMap.rebase(l, p.getX(), p.getZ());
        if (log != null) for (int i = 0; i < 2; i++) {
            ItemEntity it = new ItemEntity(l, low.getX() + 0.5, low.getY() + 1.2 + i, low.getZ() + 0.5, new ItemStack(log.getBlock().asItem())); it.setDeltaMovement(vx * 0.04, 0.1, vz * 0.04); afloat(l, it);
        }
    }

    /** A log that is part of a building: something built touches it. */
    private static boolean house(ServerLevel l, BlockPos p) {
        for (BlockPos q : BlockPos.betweenClosed(p.offset(-1, 0, -1), p.offset(1, 2, 1))) if (WindDamage.mat(l.getBlockState(q).getBlock()) > 0) return true;
        return false;
    }

    private static void drop(ServerLevel l, BlockPos p, float vx, float vz) {
        BlockState s = l.getBlockState(p); if (!part(l, p, s)) return;
        Set<BlockPos> seen = new HashSet<>(); ArrayDeque<BlockPos> q = new ArrayDeque<>(); seen.add(p); q.add(p);
        while (!q.isEmpty()) {
            BlockPos c = q.poll(); if (seen.size() > 260) return;
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) for (int d = -1; d <= 1; d++) {
                BlockPos o = c.offset(a, b, d); if (seen.contains(o)) continue;
                if (l.getChunkSource().getChunkNow(o.getX() >> 4, o.getZ() >> 4) == null) return;
                BlockState t = l.getBlockState(o);
                if (part(l, o, t)) { seen.add(o); q.add(o); }
                else if (a == 0 && d == 0 && b == -1 && t.blocksMotion() && !t.is(BlockTags.LEAVES)) return;
            }
        }
        Set<Long> cols = new HashSet<>();
        for (BlockPos c : seen) {
            BlockState t = l.getBlockState(c); cols.add(BlockPos.asLong(c.getX(), 0, c.getZ()));
            if (t.hasBlockEntity()) l.destroyBlock(c, true); else WindDamage.take(l, c, t);
        }
        washed += seen.size(); for (long c : cols) FloodMap.rebase(l, BlockPos.getX(c), BlockPos.getZ(c));
    }
    private static boolean part(ServerLevel l, BlockPos p, BlockState s) { return !s.isAir() && (holds(s) > 0 || s.is(BlockTags.LOGS)); }

    /** The wall is undermined: what stands on it comes down with it, up to the roof. Some of it drifts off. */
    private static void column(ServerLevel l, int x, int y0, int z, float vx, float vz) {
        int hi = Math.min(y0 + 24, l.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)), n = 0; BlockState first = null;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int lo = y0; for (int e = 0; e < 3 && holds(l.getBlockState(p.set(x, lo - 1, z))) > 0; e++) lo--;
        for (int y = hi; y >= lo; y--) {
            BlockState s = l.getBlockState(p.set(x, y, z)); boolean log = s.is(BlockTags.LOGS);
            if (s.isAir() || holds(s) <= 0 && !log && !s.getCollisionShape(l, p).isEmpty() || !s.getFluidState().isEmpty() && s.getBlock() instanceof LiquidBlock) continue;
            BlockPos q = p.immutable(); if (first == null) first = s;
            if (s.hasBlockEntity()) l.destroyBlock(q, true);
            else {
                WindDamage.take(l, q, s);
                if (RND.nextInt(5) == 0 && s.getBlock().asItem() != net.minecraft.world.item.Items.AIR) {
                    ItemEntity it = new ItemEntity(l, x + 0.5, y + 0.3, z + 0.5, new ItemStack(s.getBlock().asItem())); it.setDeltaMovement(vx * 0.04, 0.1, vz * 0.04); afloat(l, it);
                }
            }
            n++;
        }
        if (first == null) return;
        washed += n; FloodMap.rebase(l, x, z);
        for (int y = lo - 1; y <= hi + 1; y++) for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) if (a != 0 || b != 0) drop(l, new BlockPos(x + a, y, z + b), vx, vz);
        l.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, first), x + 0.5, y0 + 0.5, z + 0.5, 20, 0.4, 0.6, 0.4, 0.1);
        if (RND.nextInt(3) == 0) l.playSound(null, x + 0.5, y0, z + 0.5, first.getSoundType().getBreakSound(), SoundSource.WEATHER, 3f, 0.6f);
    }
}
