package dev.mcweather.body;

import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * Heat and cold for animals and mobs: the player's body model ({@link Body}) with a comfort band per species. Fur and
 * wool move the cold edge down, hot-climate animals the hot edge up; small bodies cool and warm faster.
 */
public final class MobHeat {
    private MobHeat() {}

    public static volatile boolean on = true;

    public static final AttachmentType<Body.State> STATE = AttachmentRegistry.create(BodyHeat.id("mob_body"), b -> b
            .persistent(BodyHeat.CODEC).initializer(() -> Body.State.FRESH));

    static final double IMMUNE = 999;
    /**
     * Comfort band per species: cold = K the cold edge (12 C felt) moves down, heat = K the hot edge (33 C) moves up.
     */
    record Hardy(double cold, double heat) {}
    static final Hardy ANIMAL = new Hardy(12, 2), MONSTER = new Hardy(20, 8), SHORN = new Hardy(8, 3);
    static final Map<String, Hardy> SPECIES = new HashMap<>();
    static {
        Object[][] t = {
                // thick fur / wool: hardy in the cold, suffer early in the heat
                {"polar_bear", 70, -8}, {"goat", 45, 0}, {"wolf", 40, 0}, {"llama", 40, 4}, {"trader_llama", 40, 4},
                {"fox", 35, 2}, {"sheep", 32, -2}, {"rabbit", 28, 4}, {"panda", 22, 0},
                {"cow", 25, 2}, {"mooshroom", 25, 2}, {"horse", 25, 4}, {"donkey", 22, 6}, {"mule", 22, 6},
                {"sniffer", 18, 2}, {"happy_ghast", 20, 10},
                // farm and small animals
                {"pig", 8, -1}, {"chicken", 14, 2}, {"cat", 14, 6}, {"bat", 10, 4}, {"bee", 6, 6}, {"frog", 10, 6},
                // warm-climate animals
                {"camel", 12, 16}, {"armadillo", 4, 14}, {"ocelot", 6, 10}, {"parrot", 4, 8}, {"turtle", 4, 8},
                {"villager", 10, 0}, {"wandering_trader", 12, 4}, {"pillager", 18, 4}, {"vindicator", 18, 4},
                {"evoker", 18, 4}, {"illusioner", 18, 4}, {"witch", 16, 4}, {"ravager", 25, 6},
                {"creeper", 15, 6}, {"spider", 18, 8}, {"cave_spider", 15, 6}, {"enderman", 20, 10}, {"slime", 20, 4},
                {"silverfish", 20, 8}, {"endermite", 20, 8},
                {"snow_golem", IMMUNE, -28},
                // nether creatures that freeze easily
                {"strider", 0, IMMUNE}, {"magma_cube", 0, IMMUNE},
        };
        for (Object[] r : t) SPECIES.put((String) r[0], new Hardy(((Number) r[1]).doubleValue(), ((Number) r[2]).doubleValue()));
    }
    static final java.util.Set<String> SKIP = java.util.Set.of("iron_golem", "copper_golem", "shulker", "ender_dragon",
            "wither", "warden", "vex", "allay", "breeze", "creaking", "ghast", "blaze");

    /** Cold-blooded, or no body heat worth feeling. */
    private static final java.util.Set<String> COOL = java.util.Set.of("snow_golem", "slime", "frog", "tadpole", "turtle", "creeper", "bee");

    /** Temperature inside this body (C) if it gives off warmth: players, warm-blooded animals and people; else NaN. */
    static double core(LivingEntity e) {
        if (!e.isAlive() || e.isSpectator()) return Double.NaN;
        if (e instanceof Player) { Body.State s = e.getAttached(BodyHeat.STATE); return s == null ? Body.CORE : s.core(); }
        if (e instanceof ArmorStand || e.getType().is(EntityTypeTags.UNDEAD) || e.getType().is(EntityTypeTags.AQUATIC)
                || e.getType().is(EntityTypeTags.ARTHROPOD) || SKIP.contains(name(e)) || COOL.contains(name(e))) return Double.NaN;
        Body.State s = e.getAttached(STATE);
        return s == null ? Body.CORE : s.core();
    }

    /** Size in players. */
    static double size(LivingEntity e) { return e.getBbWidth() * e.getBbWidth() * e.getBbHeight() / 0.648; }

    private static final double TOUCH = 1.8, REACH = 0.5;               // K beside a player in freezing air; blocks

    /**
     * Warmth felt from bodies right beside this box (K): by their skin area, by how much warmer than the air they
     * are, and gone within half a block. Wind carries most of it off. self: whose box it is, or null.
     */
    static double close(ServerLevel l, Entity self, net.minecraft.world.phys.AABB box, double air, double wind) {
        double k = 0;
        for (LivingEntity e : l.getEntitiesOfClass(LivingEntity.class, box.inflate(REACH), q -> q != self)) {
            double c = core(e);
            if (!(c > air)) continue;
            var b = e.getBoundingBox();
            double dx = Math.max(0, Math.max(b.minX - box.maxX, box.minX - b.maxX)), dy = Math.max(0, Math.max(b.minY - box.maxY, box.minY - b.maxY)),
                    dz = Math.max(0, Math.max(b.minZ - box.maxZ, box.minZ - b.maxZ)), d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d >= REACH) continue;
            Vec3 from = box.getCenter(), to = b.getCenter();
            if (l.clip(new net.minecraft.world.level.ClipContext(from, to, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                    net.minecraft.world.level.ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty())).getType() != net.minecraft.world.phys.HitResult.Type.MISS) continue;
            k += TOUCH * Math.min(2.2, Math.pow(size(e), 2 / 3.0)) * Math.min(1.3, (c - air) / Body.CORE) * (1 - d / REACH) / (1 + d * d / 0.16);
        }
        return Math.min(8, k) / (1 + 0.08 * Math.max(0, wind));
    }

    static String name(Entity e) { return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(); }

    /** The band for this mob, or null when weather does not touch it. */
    static Hardy hardy(LivingEntity e) {
        if (e instanceof Player || e instanceof ArmorStand || e.isInvulnerable()) return null;
        String n = name(e);
        if (SKIP.contains(n) || e.getType().is(EntityTypeTags.UNDEAD) || e.getType().is(EntityTypeTags.AQUATIC)) return null;
        Hardy h = SPECIES.get(n);
        if (h == null) h = e instanceof Enemy ? MONSTER : ANIMAL;
        if (e instanceof Sheep s && s.isSheared()) h = SHORN;
        double c = h.cold, w = h.heat;
        if (e.getType().is(EntityTypeTags.FREEZE_IMMUNE_ENTITY_TYPES)) c = IMMUNE;
        if (e.fireImmune()) w = IMMUNE;
        return c == h.cold && w == h.heat ? h : new Hardy(c, w);
    }

    /** Small bodies change temperature faster: player-sized = 1, a chicken ~1.8, a cow ~0.8. */
    static double pace(LivingEntity e) {
        double v = Math.max(0.01, e.getBbWidth() * e.getBbWidth() * e.getBbHeight());
        return Math.max(0.5, Math.min(2, Math.cbrt(0.648 / v)));
    }

    static void tick(MinecraftServer s, int tick) {
        if (!on) { Sense.clear(); return; }
        ServerLevel lvl = s.overworld();
        Sense.tick(lvl, tick);
        java.util.List<LivingEntity> due = new java.util.ArrayList<>();
        for (Entity en : lvl.getAllEntities()) if (en instanceof LivingEntity e && (tick + e.getId()) % 20 == 0) due.add(e);
        for (LivingEntity e : due) {
            if (!e.isAlive()) continue;
            Hardy h = hardy(e);
            if (h == null) continue;
            step(lvl, e, h);
        }
    }

    static void step(ServerLevel lvl, LivingEntity e, Hardy h) {
        Body.Env env = BodyHeat.env(e, lvl, null, null, Math.min(h.cold, 200), -Math.min(h.heat, 200), false, false);
        if (env == null) return;
        Body.State st = e.getAttachedOrCreate(STATE);
        Body.State n = Body.step(st, env, BodyHeat.rate * pace(e));
        if (h.cold >= IMMUNE && n.core() < Body.CORE || h.heat >= IMMUNE && n.core() > Body.CORE)
            n = new Body.State(Body.CORE, n.thirst(), n.wet(), n.env(), 0, n.felt());
        n = new Body.State(n.core(), Body.THIRST_MAX, n.wet(), n.env(), n.trend(), n.felt());
        e.setAttached(STATE, n);
        if (e instanceof net.minecraft.world.entity.npc.villager.Villager v) Sense.feel(lvl, v, env, n, Body.LOW - h.cold, Body.HIGH + h.heat);
        // the player's damage per 2 s, every second at half, scaled to the mob's health
        float scale = Math.max(0.25f, e.getMaxHealth() / 20f) * 0.5f;
        float cold = Body.coldHurt(n.core()), heat = Body.heatHurt(n.core());
        if (cold > 0) e.hurtServer(lvl, BodyHeat.src(lvl, BodyHeat.HYPOTHERMIA), cold * scale);
        else if (heat > 0) e.hurtServer(lvl, BodyHeat.src(lvl, BodyHeat.HEATSTROKE), heat * scale);
        if (n.core() < 34f) e.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 40, 0, true, false, false));
        if (n.core() > 39.5f) e.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 40, 0, true, false, false));
    }

    /** /arwen body mob: the mob the player looks at (within 24 blocks). */
    static String info(ServerPlayer p) {
        Vec3 eye = p.getEyePosition(), look = p.getViewVector(1);
        LivingEntity best = null; double bd = 0.97;
        for (Entity en : p.level().getEntities(p, p.getBoundingBox().inflate(24))) {
            if (!(en instanceof LivingEntity e)) continue;
            Vec3 d = e.getBoundingBox().getCenter().subtract(eye);
            double c = d.normalize().dot(look);
            if (c > bd) { bd = c; best = e; }
        }
        if (best == null) return "no mob in view";
        Hardy h = hardy(best);
        if (h == null) return name(best) + ": not affected by heat or cold";
        Body.State s = best.getAttachedOrCreate(STATE);
        return dev.mcweather.Units.text(String.format("%s: core %.2f C (%+.2f K/min), felt %.1f C, body env %.1f C, wet %.2f | comfortable %s to %s felt, pace x%.2f",
                name(best), s.core(), s.trend(), s.felt(), s.env(), s.wet(),
                h.cold >= IMMUNE ? "any" : String.format("%.0f C", Body.LOW - h.cold),
                h.heat >= IMMUNE ? "any" : String.format("%.0f C", Body.HIGH + h.heat), pace(best))) + Sense.text(best);
    }
}
