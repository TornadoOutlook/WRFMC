package dev.mcweather.body;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.mcweather.link.WeatherState;
import dev.mcweather.wind.Cover;
import dev.mcweather.wind.Lee;
import dev.mcweather.wind.WindDamage;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentSyncPredicate;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.levelgen.Heightmap;

import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Server side of {@link Body}: reads the weather, shelter and armour around each player once a second, steps the
 * body, hurts, and syncs the state to the player's own client.
 */
public final class BodyHeat {
    private BodyHeat() {}

    static Identifier id(String p) { return Identifier.fromNamespaceAndPath("arwenweather", p); }

    static final Codec<Body.State> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.FLOAT.fieldOf("core").forGetter(Body.State::core),
            Codec.FLOAT.fieldOf("thirst").forGetter(Body.State::thirst),
            Codec.FLOAT.fieldOf("wet").forGetter(Body.State::wet),
            Codec.FLOAT.fieldOf("env").forGetter(Body.State::env),
            Codec.FLOAT.fieldOf("trend").forGetter(Body.State::trend),
            Codec.FLOAT.fieldOf("felt").forGetter(Body.State::felt)).apply(i, Body.State::new));
    static final StreamCodec<RegistryFriendlyByteBuf, Body.State> STREAM = StreamCodec.composite(
            ByteBufCodecs.FLOAT, Body.State::core, ByteBufCodecs.FLOAT, Body.State::thirst,
            ByteBufCodecs.FLOAT, Body.State::wet, ByteBufCodecs.FLOAT, Body.State::env,
            ByteBufCodecs.FLOAT, Body.State::trend, ByteBufCodecs.FLOAT, Body.State::felt, Body.State::new);

    /** Synced to the player's own client only; reset on death (no copyOnDeath). */
    public static final AttachmentType<Body.State> STATE = AttachmentRegistry.create(id("body"), b -> b
            .persistent(CODEC).initializer(() -> Body.State.FRESH)
            .syncWith(STREAM, AttachmentSyncPredicate.targetOnly()));

    public static final ResourceKey<DamageType> HYPOTHERMIA = ResourceKey.create(Registries.DAMAGE_TYPE, id("hypothermia")),
            HEATSTROKE = ResourceKey.create(Registries.DAMAGE_TYPE, id("heatstroke")),
            DEHYDRATION = ResourceKey.create(Registries.DAMAGE_TYPE, id("dehydration"));

    /** Client -> server: a sip from the water block at pos (empty hand, use key). */
    public record Sip(BlockPos pos) implements CustomPacketPayload {
        public static final Type<Sip> TYPE = new Type<>(id("sip"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Sip> CODEC = StreamCodec.composite(BlockPos.STREAM_CODEC, Sip::pos, Sip::new);
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    /** /arwen body test override: air C, wind m/s, rh %; rate x speeds the body clock. */
    record Ovr(float air, float wind, float rh) {}
    static final Map<UUID, Ovr> OVR = new HashMap<>();
    static float rate = 1;
    private static final Map<UUID, Integer> HURT = new HashMap<>(), SIP = new HashMap<>();
    private static int tick;

    /** Last environment per player, for /arwen body. */
    static final Map<UUID, String> LAST = new HashMap<>();
    /** Per player: last position and the smoothed own velocity (m/s, 1 block = 1 m at body scale), x y z. */
    private static final Map<UUID, double[]> MOVE = new HashMap<>();

    /**
     * Own motion through the air, sampled every tick and smoothed over ~1 s: sprinting, falling, boats, carts,
     * elytra.
     */
    private static void track(ServerPlayer p) {
        double[] m = MOVE.computeIfAbsent(p.getUUID(), k -> new double[]{p.getX(), p.getY(), p.getZ(), 0, 0, 0});
        double dx = p.getX() - m[0], dy = p.getY() - m[1], dz = p.getZ() - m[2];
        m[0] = p.getX(); m[1] = p.getY(); m[2] = p.getZ();
        if (dx * dx + dy * dy + dz * dz > 25) { m[3] = m[4] = m[5] = 0; return; }    // > 100 m/s: teleport, respawn, dimension change
        final double a = 0.1;
        m[3] += a * (20 * dx - m[3]); m[4] += a * (20 * dy - m[4]); m[5] += a * (20 * dz - m[5]);
    }

    public static void init() {
        java.util.Objects.requireNonNull(MobHeat.STATE);
        PayloadTypeRegistry.playC2S().register(Sip.TYPE, Sip.CODEC);
        Noise.init();
        ServerPlayNetworking.registerGlobalReceiver(Sip.TYPE, (p, ctx) -> sip(ctx.player(), p.pos()));
    }

    /** FoodDataMixin: natural regeneration is off while hypothermic or overheated. */
    public static boolean noRegen(ServerPlayer p) {
        return !exempt(p) && Body.noRegen(p.getAttachedOrCreate(STATE).core());
    }

    private static boolean exempt(ServerPlayer p) { return p.isCreative() || p.isSpectator() || !p.isAlive(); }

    public static void tick(MinecraftServer s) {
        tick++;
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            if (exempt(p)) continue;
            track(p);
            Body.State st = p.getAttachedOrCreate(STATE);
            if (st.core() < Body.COLD_SHOW) {
                int want = (int) Math.min(139, (Body.COLD_SHOW - st.core()) / (Body.COLD_SHOW - Body.COLD_HURT) * 139);
                if (p.getTicksFrozen() < want) p.setTicksFrozen(want);
            }
            if ((tick + p.getId()) % 20 != 0) continue;
            step(p, st);
        }
        if (tick % 1200 == 0) { HURT.keySet().retainAll(s.getPlayerList().getPlayers().stream().map(ServerPlayer::getUUID).toList());
            MOVE.keySet().retainAll(s.getPlayerList().getPlayers().stream().map(ServerPlayer::getUUID).toList()); }
        Noise.tick(s, tick);
        MobHeat.tick(s, tick);
        Hearth.tick(s.overworld());
    }

    private static void step(ServerPlayer p, Body.State st) {
        ServerLevel lvl = p.level();
        double dt = rate;
        Body.Env e = env(p, lvl);
        if (e == null) LAST.remove(p.getUUID());
        Body.State n = e == null ? Body.thirstOnly(st, dt, p.isSprinting()) : Body.step(st, e, dt);
        if (lvl.getDifficulty() == Difficulty.PEACEFUL) n = new Body.State(n.core(), Body.THIRST_MAX, n.wet(), n.env(), n.trend(), n.felt());
        p.setAttached(STATE, n);
        if (e != null && lvl.getDifficulty() != Difficulty.PEACEFUL) p.causeFoodExhaustion(Body.exhaustion(n, e) * (float) dt);

        int c = HURT.merge(p.getUUID(), 1, Integer::sum);
        if (c >= Body.HURT_EVERY) {
            HURT.put(p.getUUID(), 0);
            float cold = Body.coldHurt(n.core()), heat = Body.heatHurt(n.core()), dry = Body.thirstHurt(n.thirst());
            if (cold > 0) p.hurtServer(lvl, src(lvl, HYPOTHERMIA), cold);
            else if (heat > 0) p.hurtServer(lvl, src(lvl, HEATSTROKE), heat);
            if (dry > 0 && p.isAlive()) p.hurtServer(lvl, src(lvl, DEHYDRATION), dry);
        }
        if (n.core() < 34f) p.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 40, 0, true, false, true));
        if (n.core() > 39.5f) p.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 40, 0, true, false, true));
        if (n.thirst() <= 3f) p.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 40, 0, true, false, true));
    }

    static DamageSource src(ServerLevel l, ResourceKey<DamageType> k) {
        return new DamageSource(l.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(k));
    }

    private static final EquipmentSlot[] SLOTS = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    private static final double[] W = {0.15, 0.4, 0.3, 0.15};

    private static final Map<UUID, Float> CHILL = new HashMap<>();

    /** Everything the body is exposed to, or null when there is no weather here (hold the temperature). */
    static Body.Env env(ServerPlayer p, ServerLevel lvl) {
        double lo = 0, hi = 0;
        for (int i = 0; i < 4; i++) {
            ItemStack st = p.getItemBySlot(SLOTS[i]);
            if (st.isEmpty()) continue;
            boolean leather = st.is(ItemTags.FREEZE_IMMUNE_WEARABLES);
            lo += Body.armLow(W[i], leather); hi += Body.armHigh(W[i], leather);
        }
        return env(p, lvl, OVR.get(p.getUUID()), MOVE.get(p.getUUID()), lo, hi, p.isSprinting(), true);
    }

    /**
     * Same for any living thing: lo/hi move the comfort band's edges down (K); mv = own motion (players), o = test
     * override.
     */
    static Body.Env env(net.minecraft.world.entity.LivingEntity p, ServerLevel lvl, Ovr o, double[] mv, double lo, double hi, boolean sprint, boolean log) {
        double x = p.getX(), z = p.getZ();
        float air, rh, wx = 0, wz = 0, gust = 0, rain = 0, snow = 0, cover = 1;
        if (o != null) { air = o.air; rh = o.rh; wx = o.wind; }
        else {
            if (lvl.dimension() != Level.OVERWORLD) return null;
            WeatherState.Snapshot snap = WeatherState.latest;
            WeatherState.Grid g = snap == null ? null : snap.at(x, z);
            if (g == null) return null;
            var here = dev.mcweather.micro.Micro.at(g, lvl, x, z);         // this very hollow, slope or wood, not the 200 m cell
            air = here.t;
            if (!Float.isFinite(air)) return null;
            float el = Float.isFinite(here.h) ? here.h : here.elev;
            if (Float.isFinite(el)) {                                   // ground -> player height, -6.5 K/km
                double dzm = (p.getY() - snap.seaY()) * snap.k() - el;
                air -= (float) Math.max(-15, Math.min(15, 0.0065 * dzm));
            }
            rh = here.rh; if (!Float.isFinite(rh)) rh = 60;
            wx = here.wx; wz = here.wz; gust = here.gust;
            if (!Float.isFinite(wx) || !Float.isFinite(wz)) { wx = 0; wz = 0; }
            if (!Float.isFinite(gust)) gust = 0;
            rain = Math.max(0, here.rain); snow = Math.max(0, here.snow);
            if (!Float.isFinite(rain)) rain = 0;
            if (!Float.isFinite(snow)) snow = 0;
            cover = g.sample("cover", x, z); if (!Float.isFinite(cover)) cover = 0.5f;
        }
        BlockPos eye = BlockPos.containing(p.getEyePosition());
        int sky = lvl.getBrightness(LightLayer.SKY, eye);
        boolean see = lvl.canSeeSky(eye);
        Hearth.Place h = log ? Hearth.look(lvl, p.getEyePosition()) : Hearth.mob(lvl, p.getEyePosition(), tick);
        Body.Shelter sh;
        double open;
        if (h.room() && sky < 4 && eye.getY() < lvl.getHeight(Heightmap.Types.WORLD_SURFACE, eye.getX(), eye.getZ()) - 8) { sh = Body.Shelter.CAVE; open = 0; }
        else if (h.room()) { sh = Body.Shelter.ROOM; open = Hearth.draught(h); }
        else { sh = Body.Shelter.OUT; open = h.roofed() ? 1 - h.enc() : see ? 1 : 0.5; }
        double v = Math.hypot(wx, wz), wind = 0, cov = 1;
        Room.Air in = Hearth.air(lvl, h, air, rh, v, Hearth.sun(lvl, cover));
        if (in != null && sh == Body.Shelter.OUT) { air = (float) in.t(); rh = (float) in.rh(); }
        boolean sky1 = see && (!h.roofed() || h.gap());
        if (open > 0 && v > 0) {
            double lee = o != null ? 1 : Lee.factor(WindDamage.heights(lvl), x, z, wx, wz);
            if (sh == Body.Shelter.OUT) cov = Cover.share(lvl, x, p.getEyeY(), z, wx, wz);
            wind = (0.6 * v + 0.4 * Math.max(v, gust)) * Cover.with(lee, Math.min(open, cov));
        }
        // slipstream: the air the body feels is the weather's wind minus its own motion, sheltered or not
        double own = 0;
        if (mv != null && !p.isInWater()) {
            own = Math.sqrt(mv[3] * mv[3] + mv[4] * mv[4] + mv[5] * mv[5]);
            if (own > 0.5) {
                double ax = v > 0 ? wx / v * wind : 0, az = v > 0 ? wz / v * wind : 0;
                wind = Math.min(80, Math.sqrt((ax - mv[3]) * (ax - mv[3]) + (az - mv[5]) * (az - mv[5]) + mv[4] * mv[4]));
            }
        }
        double work = !log || p.isPassenger() || p.isFallFlying() || p.isInWater() ? 0 : sprint && own > 1 ? Body.RUN : own > 1 && p.onGround() ? Body.WALK : 0;
        double sun = sky1 ? Hearth.sun(lvl, cover) : 0;
        double pr = sky1 ? rain + snow : 0, sf = rain + snow > 0 ? snow / (rain + snow) : 0;
        if (!sky1 && !h.roofed() && sh == Body.Shelter.OUT && sky > 7 && rain + snow > 0) {
            // under a tree: little of a light rain gets through, a downpour drips through and a gale blows it in from
            // the side
            double thr = 0.05 + 0.35 * Math.min(1, rain / 40) + 0.45 * Math.max(0, Math.min(1, (v * cov - 6) / 18));
            pr = rain * thr + snow * 0.3 * thr;
        }
        double near = p.isInWater() ? 0 : MobHeat.close(lvl, p, p.getBoundingBox(), in == null ? air : in.t(), wind);
        boolean water = p.isInWater(), powder = p.isInPowderSnow || p.wasInPowderSnow;
        if (log) CHILL.put(p.getUUID(), sh != Body.Shelter.OUT || water || powder ? 0f : Math.min(0, dev.mcweather.station.FeelsLike.of(air, Float.NaN, (float) wind) - air));
        if (log) LAST.put(p.getUUID(), String.format("air %.1f C, rh %.0f%%, wind %.1f m/s%s (own motion %.1f m/s, effort +%.0f K), sun %.2f, precip %.2f mm/h, %s%s, %s, armour -%.1f K/-%.1f K",
                air, rh, wind, cov < 0.75 ? String.format(" (weak shelter, %.0f%% gets here)", 100 * Math.min(open, cov)) : "", own, work, sun, pr, sh, water ? ", in water" : powder ? ", in powder snow" : "", (in == null ? "" : String.format("room air %.1f C rh %.0f%% (%.1f air changes/h), ", in.t(), in.rh(), in.ach())) + Hearth.text(h) + (near < 0.05 ? "" : String.format(", bodies close by +%.1f K", near)), lo, hi));
        return new Body.Env(air, rh, wind, sun, pr, sf, sh, water, lo, hi, sprint, powder, in == null ? air : in.t(), in == null ? rh : in.rh(), h.rad() * Hearth.glow(h, in) + near, work);
    }

    public static void drink(ServerPlayer p, float pts) {
        Body.State s = p.getAttachedOrCreate(STATE);
        p.setAttached(STATE, new Body.State(s.core(), Math.min(Body.THIRST_MAX, s.thirst() + pts), s.wet(), s.env(), s.trend(), s.felt()));
    }

    /** A drink or a soup finished (LivingEntity.completeUsingItem). */
    public static void consumed(ServerPlayer p, ItemStack it) {
        if (it.isEmpty()) return;
        float pts = it.is(Items.POTION) ? 6 : it.is(Items.MILK_BUCKET) ? 5
                : it.is(Items.MUSHROOM_STEW) || it.is(Items.RABBIT_STEW) || it.is(Items.BEETROOT_SOUP) || it.is(Items.SUSPICIOUS_STEW) ? 3
                : it.is(Items.MELON_SLICE) || it.is(Items.HONEY_BOTTLE) ? 1 : 0;
        if (pts > 0) drink(p, pts);
    }

    private static void sip(ServerPlayer p, BlockPos pos) {
        if (exempt(p) || !p.getMainHandItem().isEmpty()) return;
        int now = p.level().getServer().getTickCount();
        Integer last = SIP.get(p.getUUID());
        if (last != null && now - last < 15) return;
        if (p.getEyePosition().distanceToSqr(pos.getCenter()) > 36) return;
        if (!p.level().getFluidState(pos).is(FluidTags.WATER)) return;
        SIP.put(p.getUUID(), now);
        drink(p, 1);
        p.level().playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.GENERIC_DRINK, SoundSource.PLAYERS, 0.5f, 1f);
    }

    /** /arwen body ... */
    public static String info(ServerPlayer p) { return dev.mcweather.Units.text(about(p)); }
    private static String about(ServerPlayer p) {
        Body.State s = p.getAttachedOrCreate(STATE);
        Ovr o = OVR.get(p.getUUID());
        if (exempt(p)) {
            Body.Env e = env(p, p.level(), o, null, 0, 0, false, true);
            String off = (p.isCreative() ? "creative" : p.isSpectator() ? "spectator" : "dead") + ": body heat and thirst are off";
            return e == null ? off + " | no weather here"
                    : String.format("%s | would feel %.1f C | %s%s", off, Body.step(Body.State.FRESH, e, 0).felt() + CHILL.getOrDefault(p.getUUID(), 0f), LAST.get(p.getUUID()), o != null ? " | TEST OVERRIDE" : "");
        }
        return String.format("core %.2f C (%+.2f K/min), thirst %.1f/20, wet %.2f, felt %.1f C, body env %.1f C | %s%s%s",
                s.core(), s.trend(), s.thirst(), s.wet(), s.felt() + CHILL.getOrDefault(p.getUUID(), 0f), s.env(), LAST.getOrDefault(p.getUUID(), "no weather here"),
                o != null ? " | TEST OVERRIDE" : "", rate != 1 ? String.format(" | rate x%.0f", rate) : "");
    }
    public static void override(ServerPlayer p, float air, float wind, float rh) { OVR.put(p.getUUID(), new Ovr(air, wind, rh)); }
    public static void forget() { OVR.clear(); rate = 1; HURT.clear(); MOVE.clear(); LAST.clear(); CHILL.clear(); SIP.clear(); }
    public static void clearOverride(ServerPlayer p) { OVR.remove(p.getUUID()); }
    public static void setRate(float r) { rate = r; }
    public static void set(ServerPlayer p, Float core, Float thirst) {
        Body.State s = p.getAttachedOrCreate(STATE);
        p.setAttached(STATE, new Body.State(core != null ? core : s.core(), thirst != null ? thirst : s.thirst(), s.wet(), s.env(), s.trend(), s.felt()));
    }

    private static String room(CommandSourceStack src, float out, float rh, float wind) { return dev.mcweather.Units.text(place(src, out, rh, wind)); }
    private static String place(CommandSourceStack src, float out, float rh, float wind) {
        var pos = src.getEntity() != null ? src.getEntity().getEyePosition() : src.getPosition();
        ServerLevel l = src.getLevel();
        Hearth.Place h = Hearth.look(l, pos);
        String m = Hearth.text(h);
        double near = MobHeat.close(l, src.getEntity(), net.minecraft.world.phys.AABB.ofSize(pos.add(0, -0.7, 0), 0.6, 1.8, 0.6), 0, 0);
        if (near >= 0.05) m += String.format(", bodies close by up to +%.1f K", near);
        boolean ask = !Float.isNaN(out);
        if (!h.room()) {
            WeatherState.Grid w = l.dimension() == Level.OVERWORLD && WeatherState.latest != null ? WeatherState.latest.at(pos.x, pos.z) : null;
            float ux = w == null ? 1 : w.sample("wx", pos.x, pos.z), uz = w == null ? 0 : w.sample("wz", pos.x, pos.z);
            m += String.format(", %.0f%% of the wind gets here", 100 * Math.min(h.roofed() ? 1 - h.enc() : 1, Cover.share(l, pos.x, pos.y, pos.z, ux, uz)));
        }
        double cover = 1;
        if (!ask && l.dimension() == Level.OVERWORLD && WeatherState.latest != null) {
            WeatherState.Grid g = WeatherState.latest.at(pos.x, pos.z);
            if (g != null) { var here = dev.mcweather.micro.Micro.at(g, l, pos.x, pos.z); out = here.t; rh = here.rh;
                wind = here.speed(); cover = here.cover; }
        }
        if (h.shell() == null || ask && !h.room() || !Float.isFinite(out) || !Float.isFinite(rh) || !Float.isFinite(wind)) return m;
        double sun = ask ? 0 : Hearth.sun(l, Double.isFinite(cover) ? cover : 0.5);
        Room.Air end = Room.settled(h.shell(), out, rh, wind, sun), a = ask ? end : Hearth.air(l, h, out, rh, wind, sun);
        if (a == null) return m;
        if (!ask && (Math.abs(end.t() - a.t()) > 0.3 || Math.abs(end.rh() - a.rh()) > 3)) m += String.format(" | changing: heading for %.1f C %.0f%%", end.t(), end.rh());
        return m + String.format(" | outside %.1f C %.0f%%, in here %.1f C %.0f%%, dew point %.1f C, walls %.1f C, %.1f air changes/h", out, rh, a.t(), a.rh(), a.dew(), a.wall(), a.ach());
    }

    private static int say(CommandSourceStack c, ServerPlayer p) {
        c.sendSuccess(() -> Component.literal(info(p)), false);
        return 1;
    }

    /** A temperature typed in the unit of the settings, as C. */
    private static float temp(com.mojang.brigadier.context.CommandContext<CommandSourceStack> c, String n, float lo, float hi) {
        return Math.max(lo, Math.min(hi, dev.mcweather.Units.in(FloatArgumentType.getFloat(c, n))));
    }

    /** /arwen body: info for everyone; test overrides for operators. */
    public static LiteralArgumentBuilder<CommandSourceStack> command() {
        java.util.function.Predicate<CommandSourceStack> op = Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);
        return Commands.literal("body")
                .executes(c -> say(c.getSource(), c.getSource().getPlayerOrException()))
                .then(Commands.literal("set").requires(op)
                        .then(Commands.argument("temp", FloatArgumentType.floatArg(-80, 140))
                        .then(Commands.argument("wind", FloatArgumentType.floatArg(0, 80))
                        .executes(c -> { override(c.getSource().getPlayerOrException(), temp(c, "temp", -60, 60), FloatArgumentType.getFloat(c, "wind"), 50);
                            return say(c.getSource(), c.getSource().getPlayerOrException()); })
                        .then(Commands.argument("rh", FloatArgumentType.floatArg(0, 100))
                        .executes(c -> { override(c.getSource().getPlayerOrException(), temp(c, "temp", -60, 60), FloatArgumentType.getFloat(c, "wind"), FloatArgumentType.getFloat(c, "rh"));
                            return say(c.getSource(), c.getSource().getPlayerOrException()); })))))
                .then(Commands.literal("clear").requires(op).executes(c -> {
                    clearOverride(c.getSource().getPlayerOrException()); rate = 1; return say(c.getSource(), c.getSource().getPlayerOrException()); }))
                .then(Commands.literal("speed").requires(op).then(Commands.argument("x", FloatArgumentType.floatArg(1, 120))
                        .executes(c -> { rate = FloatArgumentType.getFloat(c, "x"); return say(c.getSource(), c.getSource().getPlayerOrException()); })))
                .then(Commands.literal("core").requires(op).then(Commands.argument("temp", FloatArgumentType.floatArg(24, 112))
                        .executes(c -> { set(c.getSource().getPlayerOrException(), (Float) temp(c, "temp", 24, 44), null); return say(c.getSource(), c.getSource().getPlayerOrException()); })))
                .then(Commands.literal("room").executes(c -> {
                    var src = c.getSource();
                    String m = room(src, Float.NaN, 60, 3);
                    src.sendSuccess(() -> Component.literal(m), false); return 1; })
                        .then(Commands.argument("outside", FloatArgumentType.floatArg(-80, 140)).executes(c -> {
                    var src = c.getSource();
                    String m = room(src, temp(c, "outside", -60, 60), 60, 3);
                    src.sendSuccess(() -> Component.literal(m), false); return 1; })))
                .then(Commands.literal("noise").executes(c -> { String m = Noise.text(c.getSource().getLevel(), BlockPos.containing(c.getSource().getPosition())); c.getSource().sendSuccess(() -> Component.literal(m), false); return 1; }))
                .then(Commands.literal("mob").executes(c -> { String m = MobHeat.info(c.getSource().getPlayerOrException()); c.getSource().sendSuccess(() -> Component.literal(m), false); return 1; }))
                .then(Commands.literal("mobs").requires(op)
                        .then(Commands.literal("on").executes(c -> { MobHeat.on = true; c.getSource().sendSuccess(() -> Component.literal("animals feel heat and cold"), true); return 1; }))
                        .then(Commands.literal("off").executes(c -> { MobHeat.on = false; c.getSource().sendSuccess(() -> Component.literal("animals ignore heat and cold"), true); return 1; })))
                .then(Commands.literal("thirst").requires(op).then(Commands.argument("n", FloatArgumentType.floatArg(0, 20))
                        .executes(c -> { set(c.getSource().getPlayerOrException(), null, (Float) FloatArgumentType.getFloat(c, "n")); return say(c.getSource(), c.getSource().getPlayerOrException()); })));
    }
}
