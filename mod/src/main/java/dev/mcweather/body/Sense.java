package dev.mcweather.body;

import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What villagers do about heat and cold ({@link MobHeat} knows how they feel): chilled, they go to the warmest room
 * near by and stay until they are warm; in hot sun or overheated they go into the shade; in cold weather they shut
 * the doors they find open. They walk by their own brain (its walk target), and danger, trading and sleep come first.
 * Server thread only.
 */
final class Sense {
    private Sense() {}

    private enum Why { WARM, COOL, DOOR }
    private static final class Aim {
        Why why; BlockPos at; int near, since, until; float speed; boolean there; double best = 1e9; int moved;
    }
    private static final Map<UUID, Aim> AIMS = new HashMap<>();
    private static final Map<UUID, Integer> WAIT = new HashMap<>();
    private static final Map<Long, Integer> CLAIMED = new HashMap<>();
    private static final Map<UUID, Map<Long, Integer>> LOST = new HashMap<>();
    private static final double CHILLED = 36.4, WARMED = 36.95, OVERHEATED = 37.5, COOLED = 37.15;
    private static final float COLD_OUT = 10, HOT_SUN = 30;
    private static int now, searched = -1;

    static void clear() { AIMS.clear(); WAIT.clear(); CLAIMED.clear(); LOST.clear(); }

    /** Something more important than the weather. */
    private static boolean busy(Villager v) {
        var b = v.getBrain();
        return !v.isAlive() || v.isSleeping() || v.isTrading() || v.isNoAi() || v.isPassenger() || b.isActive(Activity.PANIC) || b.isActive(Activity.RAID)
                || b.isActive(Activity.PRE_RAID) || b.isActive(Activity.HIDE);
    }

    /** Bed time, and a bed of its own: it goes there by itself. */
    private static boolean toBed(Villager v) { return v.getBrain().isActive(Activity.REST) && v.getBrain().hasMemoryValue(MemoryModuleType.HOME); }

    /** Once a second per villager, after its body. lo, hi: its comfort band (C felt). */
    static void feel(ServerLevel l, Villager v, Body.Env e, Body.State s, double lo, double hi) {
        UUID id = v.getUUID();
        if (busy(v)) { AIMS.remove(id); return; }
        boolean coldOut = outside(v, e) < COLD_OUT;
        if (coldOut) shut(l, v);
        Aim a = AIMS.get(id);
        boolean chilled = s.core() < CHILLED && s.env() < lo, sunny = e.sun() > 0.2 && s.felt() > HOT_SUN, over = s.core() > OVERHEATED && s.env() > hi - 3;
        if (a != null) {
            boolean done = now > a.until || switch (a.why) {
                case WARM -> s.core() > WARMED || toBed(v) && s.core() > 35;
                case COOL -> s.core() < COOLED && now - a.since > 800;
                case DOOR -> chilled || !open(l, a.at);
            };
            if (!done && a.there && a.why == Why.WARM && s.env() < lo && s.trend() < 0 && now - a.moved > 1200) { lose(v, a.at); done = true; }
            if (done) { if (a.why == Why.COOL && !over) WAIT.put(id, now + 1200); stop(v, a); }
            return;
        }
        if (now < WAIT.getOrDefault(id, 0) || searched == now) return;         // one search a tick for them all
        if (chilled && !toBed(v)) {
            searched = now; WAIT.put(id, now + 300);
            BlockPos p = warmest(l, v, e, Math.max(s.env(), lo - 8));
            if (p != null) go(v, Why.WARM, p, 1, s.core() < 35 ? 0.7f : 0.55f, 6000);
        } else if ((sunny || over) && !toBed(v)) {
            searched = now; WAIT.put(id, now + 200);
            BlockPos p = shade(l, v, e);
            if (p != null) go(v, Why.COOL, p, 0, s.core() > 39 ? 0.65f : 0.5f, 6000);
        } else if (coldOut && indoors(l, v, e) && (now / 20 + v.getId()) % 4 == 0) {
            BlockPos d = door(l, v);
            if (d != null) { CLAIMED.put(d.asLong(), now + 200); go(v, Why.DOOR, d, 1, 0.55f, 200); }
        }
    }

    private static void go(Villager v, Why why, BlockPos p, int near, float speed, int ticks) {
        Aim a = new Aim(); a.why = why; a.at = p.immutable(); a.near = near; a.speed = speed; a.since = a.moved = now; a.until = now + ticks;
        AIMS.put(v.getUUID(), a); v.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(a.at, speed, near));
    }
    private static void stop(Villager v, Aim a) {
        AIMS.remove(v.getUUID());
        v.getBrain().getMemory(MemoryModuleType.WALK_TARGET).filter(w -> w.getTarget().currentBlockPosition().equals(a.at)).ifPresent(w -> v.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET));
    }
    private static void lose(Villager v, BlockPos p) { LOST.computeIfAbsent(v.getUUID(), k -> new HashMap<>()).put(p.asLong(), now + 3600); }
    private static boolean lost(Villager v, BlockPos p) { var m = LOST.get(v.getUUID()); return m != null && m.getOrDefault(p.asLong(), 0) > now; }

    /** Every tick: work, gossip and strolls must not lead those away who are warming up or cooling down. */
    static void tick(ServerLevel l, int tick) {
        now = tick;
        if (tick % 1200 == 0) {
            CLAIMED.values().removeIf(t -> t < now); WAIT.values().removeIf(t -> t < now);
            LOST.values().forEach(m -> m.values().removeIf(t -> t < now)); LOST.values().removeIf(Map::isEmpty);
        }
        if (AIMS.isEmpty()) return;
        for (UUID id : new ArrayList<>(AIMS.keySet())) {
            Aim a = AIMS.get(id); Entity en = l.getEntity(id);
            if (!(en instanceof Villager v) || busy(v)) { AIMS.remove(id); continue; }
            double d = Math.sqrt(v.blockPosition().distSqr(a.at)); var b = v.getBrain();
            var w = b.getMemory(MemoryModuleType.WALK_TARGET);
            a.there = d <= a.near + 1.5;
            if (a.there) {
                if (a.why == Why.DOOR) continue;
                if (w.isPresent() && !w.get().getTarget().currentBlockPosition().equals(a.at)) b.eraseMemory(MemoryModuleType.WALK_TARGET);
                continue;
            }
            if (d < a.best - 0.5) { a.best = d; a.moved = now; }
            else if (now - a.moved > 400) { lose(v, a.at); stop(v, a); WAIT.put(id, now + 40); continue; }
            if (w.isEmpty() ? (now + v.getId()) % 20 == 0 : !w.get().getTarget().currentBlockPosition().equals(a.at))
                b.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(a.at, a.speed, a.near));
        }
    }

    /**
     * The warmest room within reach, a long way counting against it: where it stands, its bed, its work, the
     * village's beds. null: none warmer than `felt`.
     */
    private static BlockPos warmest(ServerLevel l, Villager v, Body.Env e, double felt) {
        var can = new LinkedHashSet<BlockPos>(); BlockPos me = v.blockPosition();
        can.add(me);
        for (var m : List.of(MemoryModuleType.HOME, MemoryModuleType.JOB_SITE))
            v.getBrain().getMemory(m).filter(g -> g.dimension() == l.dimension()).map(GlobalPos::pos).ifPresent(can::add);
        l.getPoiManager().getInRange(t -> t.is(PoiTypes.HOME), me, 48, PoiManager.Occupancy.ANY).map(r -> r.getPos())
                .sorted(Comparator.comparingDouble(p -> p.distSqr(me))).limit(6).forEach(can::add);
        BlockPos best = null; double top = felt + 2;
        for (BlockPos p : can) {
            double d = Math.sqrt(p.distSqr(me));
            if (d > 96 || !dev.mcweather.Keys.there(l, p) || lost(v, p)) continue;
            double t = inside(l, p, e) - 0.1 * d;
            if (t > top) { top = t; best = p; }
        }
        return best;
    }

    /** Warmth felt in the room over this block (C); -99: no room. */
    private static double inside(ServerLevel l, BlockPos p, Body.Env e) {
        var eye = p.getCenter().add(0, 1, 0);
        Hearth.Place h = Hearth.mob(l, eye, now);
        if (!h.room()) return -99;
        var s = dev.mcweather.link.WeatherState.latest; var g = s == null ? null : s.at(eye.x, eye.z);
        var w = g == null ? null : dev.mcweather.micro.Micro.at(g, l, eye.x, eye.z);
        boolean known = w != null && Float.isFinite(w.t) && Float.isFinite(w.rh) && Float.isFinite(w.speed());
        Room.Air a = known ? Hearth.air(l, h, w.t, w.rh, w.speed(), Hearth.sun(l, Float.isFinite(w.cover) ? w.cover : 0.5)) : Hearth.air(l, h, e.air(), e.rh(), 0, 0);
        return a == null ? -99 : a.t() + h.rad() * Hearth.glow(h, a);
    }

    private static BlockPos shade(ServerLevel l, Villager v, Body.Env e) {
        BlockPos me = v.blockPosition(), best = null; double top = 1e9; var r = v.getRandom();
        if (dark(l, me) && e.shelter() == Body.Shelter.OUT) return me;
        for (int i = 0; i < 90; i++) {
            int reach = i < 45 ? 8 : 24;
            BlockPos p = stand(l, me.offset(r.nextInt(2 * reach + 1) - reach, 0, r.nextInt(2 * reach + 1) - reach));
            if (p == null || !dark(l, p) || lost(v, p)) continue;
            double d = p.distSqr(me); if (d < top) { top = d; best = p; }
        }
        if (best != null) return best;
        for (var m : List.of(MemoryModuleType.HOME, MemoryModuleType.JOB_SITE)) {
            BlockPos p = v.getBrain().getMemory(m).filter(g -> g.dimension() == l.dimension()).map(GlobalPos::pos).orElse(null);
            if (p == null || !dev.mcweather.Keys.there(l, p) || p.distSqr(me) > 96 * 96 || lost(v, p)) continue;
            double t = inside(l, p, e); if (t > -90 && t < e.air() + 4) return p;
        }
        return null;
    }
    private static boolean dark(ServerLevel l, BlockPos p) { return !l.canSeeSky(p.above()); }

    /** Where one can stand in this column, up to 4 blocks above or below. */
    private static BlockPos stand(ServerLevel l, BlockPos c) {
        if (!dev.mcweather.Keys.there(l, c)) return null;
        for (int k = 0; k <= 8; k++) {
            BlockPos p = c.above(k % 2 == 0 ? k / 2 : -(k + 1) / 2), u = p.below();
            if (l.getBlockState(u).isFaceSturdy(l, u, net.minecraft.core.Direction.UP) && free(l, p) && free(l, p.above())) return p;
        }
        return null;
    }
    private static boolean free(ServerLevel l, BlockPos p) { BlockState s = l.getBlockState(p); return s.getCollisionShape(l, p).isEmpty() && s.getFluidState().isEmpty() && !s.is(net.minecraft.tags.BlockTags.FIRE); }

    // Doors
    /** Lower half of a wooden door standing open, not held by redstone. */
    private static boolean open(ServerLevel l, BlockPos p) {
        BlockState s = l.getBlockState(p);
        return DoorBlock.isWoodenDoor(s) && s.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER && s.getValue(DoorBlock.OPEN) && !s.getValue(DoorBlock.POWERED);
    }

    /** The other half of a double door, null: a single one. */
    private static BlockPos twin(ServerLevel l, BlockPos p) {
        BlockState s = l.getBlockState(p); if (!(s.getBlock() instanceof DoorBlock)) return null;
        var f = s.getValue(DoorBlock.FACING); boolean left = s.getValue(DoorBlock.HINGE) == net.minecraft.world.level.block.state.properties.DoorHingeSide.LEFT;
        BlockPos q = p.relative(left ? f.getClockWise() : f.getCounterClockWise()); if (!dev.mcweather.Keys.there(l, q)) return null;
        BlockState o = l.getBlockState(q);
        return o.getBlock() instanceof DoorBlock && o.getValue(DoorBlock.HALF) == s.getValue(DoorBlock.HALF) && o.getValue(DoorBlock.FACING) == f && o.getValue(DoorBlock.HINGE) != s.getValue(DoorBlock.HINGE) ? q : null;
    }

    /** Nobody where the shut door would stand, and nobody about to go through. */
    private static boolean free(ServerLevel l, BlockPos p, double player) {
        AABB box = new AABB(p).expandTowards(0, 1, 0), leaf = l.getBlockState(p).setValue(DoorBlock.OPEN, false).getShape(l, p).bounds().move(p).expandTowards(0, 1, 0);
        if (!l.getEntitiesOfClass(LivingEntity.class, leaf.inflate(0.1), y -> !y.isSpectator()).isEmpty()) return false;
        if (!l.getEntitiesOfClass(Player.class, box.inflate(player), y -> !y.isSpectator()).isEmpty()) return false;       // not in a player's face
        for (Villager o : l.getEntitiesOfClass(Villager.class, box.inflate(4))) if (through(o, p)) return false;
        return true;
    }

    /** Shut the open doors within arm's reach that nobody is walking through; of a double door both halves. */
    private static void shut(ServerLevel l, Villager v) {
        BlockPos me = v.blockPosition();
        for (BlockPos c : BlockPos.betweenClosed(me.offset(-2, -1, -2), me.offset(2, 1, 2))) {
            BlockPos p = c.immutable(); if (!(l.getBlockState(p).getBlock() instanceof DoorBlock) || l.getBlockState(p).getValue(DoorBlock.HALF) != DoubleBlockHalf.LOWER) continue;
            BlockPos q = twin(l, p);
            for (BlockPos d : q == null ? new BlockPos[]{p} : new BlockPos[]{p, q}) {
                boolean half = q != null && !open(l, d == p ? q : p);
                if (!open(l, d) || !free(l, d, half ? 0.3 : 0.9)) continue;
                BlockState s = l.getBlockState(d); ((DoorBlock) s.getBlock()).setOpen(v, l, s, d, false);
                v.getLookControl().setLookAt(d.getX() + 0.5, d.getY() + 1, d.getZ() + 0.5); v.swing(InteractionHand.MAIN_HAND);
                CLAIMED.remove(d.asLong());
            }
        }
    }
    /** Its way leads through this door within the next blocks. */
    private static boolean through(Villager v, BlockPos p) {
        Path w = v.getNavigation().getPath();
        if (w == null || w.isDone()) return false;
        Aim a = AIMS.get(v.getUUID());
        if (a != null && a.why == Why.DOOR && a.at.equals(p)) return false;
        for (int i = Math.max(0, w.getNextNodeIndex() - 1); i < Math.min(w.getNodeCount(), w.getNextNodeIndex() + 6); i++) if (w.getNodePos(i).equals(p)) return true;
        return false;
    }

    private static double outside(Villager v, Body.Env e) {
        var s = dev.mcweather.link.WeatherState.latest; var g = s == null ? null : s.at(v.getX(), v.getZ()); if (g == null) return e.air();
        float o = dev.mcweather.micro.Micro.at(g, v.getX(), v.getZ()).t; return Float.isFinite(o) ? o : e.air();
    }
    /** In a room, or under a roof that an open door keeps from being one. */
    private static boolean indoors(ServerLevel l, Villager v, Body.Env e) { return e.shelter() == Body.Shelter.ROOM || !l.canSeeSky(v.blockPosition().above()); }

    /** An open door of the room it is in, a few steps away. */
    private static BlockPos door(ServerLevel l, Villager v) {
        BlockPos me = v.blockPosition(), best = null; double top = 1e9;
        for (BlockPos q : BlockPos.betweenClosed(me.offset(-8, -2, -8), me.offset(8, 2, 8))) {
            double d = q.distSqr(me);
            if (d >= top || !open(l, q) || CLAIMED.getOrDefault(q.asLong(), 0) > now || lost(v, q)) continue;
            if (!l.getEntitiesOfClass(Player.class, new AABB(q).inflate(3), y -> !y.isSpectator()).isEmpty()) continue;
            top = d; best = q.immutable();
        }
        return best;
    }

    static String text(LivingEntity e) {
        Aim a = AIMS.get(e.getUUID()); if (a == null) return "";
        return " | " + switch (a.why) { case WARM -> a.there ? "warming up" : "going to warm up"; case COOL -> a.there ? "resting in the shade" : "going into the shade"; case DOOR -> "going to shut a door"; }
                + String.format(" at %d %d %d", a.at.getX(), a.at.getY(), a.at.getZ());
    }
}
