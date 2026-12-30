package dev.mcweather.strike;

import dev.mcweather.link.WorldScale;
import dev.mcweather.mixin.LightningBoltInvoker;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloud-to-ground strikes: where they land (tall things and metal attract them, but anything can be hit), how strong
 * they are (peak current, kA), who they hurt (direct hit, step voltage near the channel, much further through water),
 * and a packet that tells every client about the strike for the map's lightning tab.
 */
public final class Strikes {
    private Strikes() {}

    private static final RandomSource RNG = RandomSource.create();
    public static final ResourceKey<DamageType> LIGHTNING = ResourceKey.create(Registries.DAMAGE_TYPE, id("lightning"));

    private static Identifier id(String p) { return Identifier.fromNamespaceAndPath("arwenweather", p); }

    /** Server -> client: one cloud-to-ground strike. kA < 0 is a negative stroke (the usual kind), > 0 positive. */
    public record Strike(double x, double y, double z, float kA, String target, String hits) implements CustomPacketPayload {
        public static final Type<Strike> TYPE = new Type<>(id("strike"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Strike> CODEC = StreamCodec.of(
                (b, s) -> { b.writeDouble(s.x); b.writeDouble(s.y); b.writeDouble(s.z); b.writeFloat(s.kA); b.writeUtf(s.target); b.writeUtf(s.hits); },
                b -> new Strike(b.readDouble(), b.readDouble(), b.readDouble(), b.readFloat(), b.readUtf(), b.readUtf()));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    public static void init() {
        PayloadTypeRegistry.playS2C().register(Strike.TYPE, Strike.CODEC);
    }

    // Metal

    private static final Map<Block, Boolean> METAL_BLOCK = new HashMap<>();
    private static final String[] METALS = {"iron", "copper", "gold", "netherite", "chain", "rail", "anvil", "cauldron",
            "hopper", "lantern", "bell", "lightning_rod", "grate", "bars"};

    private static boolean metalName(String p) {
        if (p.contains("_ore") || p.contains("raw_") || p.contains("nugget")) return false;
        for (String m : METALS) if (p.contains(m)) return true;
        return false;
    }

    static boolean metal(BlockState s) {
        return METAL_BLOCK.computeIfAbsent(s.getBlock(), b -> metalName(BuiltInRegistries.BLOCK.getKey(b).getPath()));
    }

    private static final EquipmentSlot[] GEAR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET,
            EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};

    /** Metal armour or a metal tool in hand. */
    static boolean wearsMetal(LivingEntity e) {
        for (EquipmentSlot s : GEAR) {
            ItemStack st = e.getItemBySlot(s);
            if (st.isEmpty()) continue;
            String p = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (p.contains("chainmail") || metalName(p) || p.equals("trident") || p.equals("mace") || p.equals("shears")) return true;
        }
        return false;
    }

    // Strike

    private record Cand(double eff, double x, double y, double z, String what, LivingEntity who) {}

    /** Peak current in kA: 90 % negative strokes (median 30 kA), 10 % positive (median 45 kA, wider spread). */
    static float current() {
        boolean pos = RNG.nextDouble() < 0.1;
        double med = pos ? 45 : 30, sig = pos ? 0.8 : 0.6, cap = pos ? 300 : 250;
        double a = Math.min(cap, Math.max(3, med * Math.exp(sig * RNG.nextGaussian())));
        return (float) (pos ? a : -a);
    }

    /** Strike near (x, z). */
    public static void strike(ServerLevel ow, int x0, int z0, float rainMmH) { strike(ow, x0, z0, rainMmH, current(), false); }

    /** kA: its peak current. exact: right there, whatever stands around (/arwen strike). */
    public static String strike(ServerLevel ow, int x0, int z0, float rainMmH, float kA, boolean exact) {
        Strike s = hit(ow, x0, z0, rainMmH, kA, exact, false, false);
        if (s == null) return "not loaded";
        for (ServerPlayer p : ow.players()) ServerPlayNetworking.send(p, s);
        return s.target;
    }

    static Strike hit(ServerLevel ow, int x0, int z0, float rainMmH, float kA, boolean exact, boolean far, boolean late) {
        if (!late) dev.mcweather.body.Noise.struck(x0, z0);
        double ia = Math.abs(kA), h = WorldScale.h, k = WorldScale.k;
        double reach = 10 * Math.pow(ia, 0.65) * 0.5;
        int R = (int) Math.max(12, Math.min(48, Math.round(reach / h)));

        double metalB = Math.max(10, 3 * k), temp = Math.max(3, k);
        Cand pick;
        BlockPos top0 = ow.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, new BlockPos(x0, 0, z0));
        if (!exact && RNG.nextDouble() < 0.8) {
            List<Cand> all = new ArrayList<>();
            BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
            for (int dx = -R; dx <= R; dx++)
                for (int dz = -R; dz <= R; dz++) {
                    double d = Math.sqrt(dx * dx + dz * dz);
                    if (d > R) continue;
                    int x = x0 + dx, z = z0 + dz;
                    if (!dev.mcweather.Keys.there(ow, x >> 4, z >> 4)) continue;
                    int ty = ow.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                    double bonus = 0;
                    String what = null;
                    for (int j = 1; j <= 3; j++) {
                        BlockState s = ow.getBlockState(m.set(x, ty - j, z));
                        if (s.getBlock() instanceof LightningRodBlock) { bonus = Math.max(30, 8 * k); what = "lightning rod"; break; }
                        if (bonus < metalB && metal(s)) { bonus = metalB; what = "metal: " + s.getBlock().getName().getString(); }
                    }
                    all.add(new Cand(ty * k - 0.25 * d * h + bonus, x + 0.5, ty, z + 0.5, what, null));
                }
            if (!late) for (LivingEntity e : ow.getEntitiesOfClass(LivingEntity.class, new AABB(x0 - R, ow.getMinY(), z0 - R, x0 + R + 1, ow.getMaxY(), z0 + R + 1),
                    e -> e.isAlive() && !e.isSpectator() && !(e instanceof Player p && p.isCreative()))) {
                double d = Math.hypot(e.getX() - x0 - 0.5, e.getZ() - z0 - 0.5);
                if (d > R) continue;
                // only above the ground around it counts: a cow under a tree is not the tallest thing there
                int ty = ow.getHeight(Heightmap.Types.MOTION_BLOCKING, e.getBlockX(), e.getBlockZ());
                if (e.getY() < ty - 0.5) continue;
                double bonus = wearsMetal(e) ? metalB * 1.2 : 0;
                all.add(new Cand(e.getBoundingBox().maxY * k - 0.25 * d * h + bonus + 0.1, e.getX(), e.getY(), e.getZ(), null, e));
            }
            if (all.isEmpty()) return null;
            all.sort((a, b) -> Double.compare(b.eff, a.eff));
            List<Cand> top = new ArrayList<>();
            for (Cand c : all) {
                boolean ok = true;
                for (Cand t : top) if ((c.x - t.x) * (c.x - t.x) + (c.z - t.z) * (c.z - t.z) < 9 && c.who == null && t.who == null) { ok = false; break; }
                if (ok) top.add(c);
                if (top.size() >= 6) break;
            }
            double sum = 0, best = top.get(0).eff;
            double[] w = new double[top.size()];
            for (int i = 0; i < w.length; i++) sum += w[i] = Math.exp((top.get(i).eff - best) / temp);
            double u = RNG.nextDouble() * sum;
            int i = 0;
            while (i < w.length - 1 && (u -= w[i]) > 0) i++;
            pick = top.get(i);
        } else {
            if (!dev.mcweather.Keys.there(ow, x0 >> 4, z0 >> 4)) return null;
            pick = new Cand(0, x0 + 0.5, top0.getY(), z0 + 0.5, null, null);
        }

        BlockPos at = BlockPos.containing(pick.x, pick.y - 1e-6, pick.z);   // the block the channel lands on
        BlockState hitState = ow.getBlockState(at);
        String target;
        if (pick.who != null) target = (pick.who instanceof Player p ? "player " + p.getName().getString() : "mob " + pick.who.getName().getString());
        else if (pick.what != null) target = pick.what;
        else if (hitState.getFluidState().is(FluidTags.WATER)) target = "water";
        else if (hitState.is(BlockTags.LEAVES) || hitState.is(BlockTags.LOGS)) target = "tree";
        else target = hitState.getBlock().getName().getString();
        if (pick.who == null) {
            int mean = mean(ow, at.getX(), at.getZ(), 24, at.getY() + 1);
            int rise = at.getY() + 1 - mean;
            if (rise >= 4) target += String.format(" (peak, +%d over area)", rise);
        }

        LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(ow, EntitySpawnReason.EVENT);
        if (bolt == null) return null;
        bolt.snapTo(new Vec3(pick.x, pick.y, pick.z));
        bolt.setVisualOnly(true);
        if (!far) ow.addFreshEntity(bolt);

        // what a real bolt does to blocks
        if (!late && hitState.getBlock() instanceof LightningRodBlock rod) rod.onLightningStrike(hitState, ow, at);
        LightningBoltInvoker.arwen$clearCopper(ow, at);
        String did = StrikeDamage.apply(ow, at, kA, rainMmH, pick.who != null, !late);
        if (!did.isEmpty()) target += ", " + did;

        return new Strike(pick.x, pick.y, pick.z, kA, target, late ? "" : hurt(ow, bolt, pick, kA));
    }

    /** Mean ground height in a ring around (x, z), for the "peak" label. */
    private static int mean(ServerLevel ow, int x, int z, int r, int dflt) {
        int s = 0, n = 0;
        for (int i = 0; i < 12; i++) {
            double a = i * Math.PI / 6;
            int xx = x + (int) Math.round(r * Math.cos(a)), zz = z + (int) Math.round(r * Math.sin(a));
            if (!dev.mcweather.Keys.there(ow, xx >> 4, zz >> 4)) continue;
            s += ow.getHeight(Heightmap.Types.MOTION_BLOCKING, xx, zz); n++;
        }
        return n == 0 ? dflt : s / n;
    }

    private static DamageSource src(ServerLevel l, Vec3 at) {
        return new DamageSource(l.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(LIGHTNING), at);
    }

    /** Within 4 blocks of the strike is there water the current can spread through? */
    private static boolean waterNear(ServerLevel ow, double x, double y, double z) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dx = -4; dx <= 4; dx += 2)
            for (int dz = -4; dz <= 4; dz += 2)
                for (int dy = -2; dy <= 1; dy++)
                    if (ow.getFluidState(m.set(x + dx, y + dy, z + dz)).is(FluidTags.WATER)) return true;
        return false;
    }

    /** Damage in half-hearts (players have 20). Direct hit: 8 + 0.45 kA (+-40 %), sets on fire. */
    private static String hurt(ServerLevel ow, LightningBolt bolt, Cand pick, float kA) {
        double ia = Math.abs(kA);
        Vec3 c = new Vec3(pick.x, pick.y, pick.z);
        boolean wet = waterNear(ow, pick.x, pick.y, pick.z);
        double reach = wet ? 32 : 12;
        StringBuilder sb = new StringBuilder();
        DamageSource ds = src(ow, c);
        for (LivingEntity e : ow.getEntitiesOfClass(LivingEntity.class, new AABB(c, c).inflate(reach, reach, reach), LivingEntity::isAlive)) {
            if (e.isSpectator() || e instanceof Player p && p.isCreative()) continue;
            double dh = Math.hypot(e.getX() - c.x, e.getZ() - c.z);
            double dv = e.getY() - c.y;
            double d = Math.sqrt(dh * dh + Math.max(0, Math.abs(dv) - 1) * Math.max(0, Math.abs(dv) - 1));
            boolean direct = e == pick.who || (dh < 1.2 && dv > -2.5 && dv < 3);
            double dmg;
            if (direct) dmg = 8 + 0.45 * ia * (0.6 + 0.8 * RNG.nextDouble());
            else {
                dmg = d < 12 ? 0.6 * ia * Math.exp(-d / 2.5) : 0;
                if (wet && e.isInWater()) dmg = Math.max(dmg, 0.8 * ia * Math.exp(-d / 8));
            }
            if (dmg < 0.5) continue;
            float hp = e.getHealth();
            if (direct) {
                if (!(e instanceof Player)) {
                    e.thunderHit(ow, bolt);
                    if (!e.isAlive() || e.isRemoved() || e instanceof Creeper) { sb.append(sb.isEmpty() ? "" : "; ").append("struck ").append(e.getName().getString()); continue; }
                }
                e.igniteForSeconds(8);
            }
            e.invulnerableTime = 0;
            e.hurtServer(ow, ds, (float) dmg);
            // thrown back by the blast
            Vec3 away = new Vec3(e.getX() - c.x, 0, e.getZ() - c.z);
            double ln = away.length();
            if (ln > 1e-3) {
                double s = Math.min(1.2, 0.08 * Math.sqrt(ia) * Math.exp(-d / 3));
                e.push(away.x / ln * s, 0.25 * s, away.z / ln * s);
                e.hurtMarked = true;
            }
            if (e.isAlive() && dmg > 3) {
                e.addEffect(new MobEffectInstance(MobEffects.NAUSEA, 100, 0));
                if (direct || d < 4) e.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 100, 1));
            }
            String n = e.getName().getString();
            sb.append(sb.isEmpty() ? "" : "; ");
            if (!e.isAlive()) sb.append("killed ").append(n);
            else sb.append("hurt ").append(n).append(String.format(" %.0f", Math.max(0, hp - e.getHealth())));
            if (sb.length() > 600) { sb.append("; ..."); break; }
        }
        return sb.toString();
    }
}
