package dev.mcweather.hail;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.Hail;
import dev.mcweather.link.WeatherState;
import dev.mcweather.wind.WindField;
import com.mojang.serialization.Codec;
import dev.mcweather.link.HailMap;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.world.level.chunk.LevelChunk;
import java.util.List;
import net.fabricmc.fabric.api.tag.convention.v2.ConventionalBlockTags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.TallFlowerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * What big hail does. Stones hit the player out of the sky, from upwind when the wind drives them (roofs and walls on
 * that side shelter): each hit's energy is half m (Vt^2 + U^2), so the same hail in a 30 m/s gale hits twice as hard
 * and four times as often. Wherever it falls it breaks glass, shreds grass, flowers and crops, and in giant hail
 * strips leaves, as a stone's energy passes what each can take: HailMap keeps the dose of damaging stones per kind of
 * block, and every chunk catches up with it whenever it is loaded (an attachment holds the dose already applied), as
 * the wind damage does.
 */
public final class HailDamage {
    private HailDamage() {}

    /** Settings screen: hail may break blocks (the player is always hit). */
    public static volatile boolean enabled = true;

    public static final ResourceKey<DamageType> HAIL =
            ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, "hail"));

    private static final double BODY_TOP = 0.25, BODY_SIDE = 0.7;
    private static final double MIN_HP = 0.35;                        // what a stone must take to count (calm air: from 1.7 cm)
    // J to break (calm air: glass from 3.1 cm, plants 1.7, crops 1.4, leaves 4.1)
    private static final double GLASS = 4, PLANT = 0.35, CROP = 0.15, LEAF = 12;
    private static final double LEAF_PASS = 0.6;                       // energy a stone keeps through a leaf block
    private static final RandomSource R = RandomSource.create();
    private static int tick;
    private static final boolean DEV = System.getProperty("arwen.devShots") != null;
    public static volatile int broken, cracked;
    private static final double[] KINDS = {GLASS, PLANT, CROP, LEAF};
    private static final AttachmentType<List<Float>> APPLIED =
            AttachmentRegistry.createPersistent(Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, "hail_applied"), Codec.FLOAT.listOf());
    private static final long BUDGET = 2_000_000L;                     // ns per tick
    private static final int LOOK = 64;                                // chunks checked per tick
    private static final float MIN_STEP = 0.02f;
    private static int cursor;

    public static void init() {}

    /**
     * Damaging stones per block face per model second for each kind (glass, plant, crop, leaf), and the wind {x, z}.
     */
    public static float[] rates(WeatherState.Snapshot snap, double x, double z, Hail.At h) {
        float[] o = new float[6];
        double[] u = wind(snap, x, z);
        double um = Math.hypot(u[0], u[1]), vt = Hail.vt(h.mm());
        o[4] = (float) u[0]; o[5] = (float) u[1];
        if (energy(h.mm(), um) <= CROP) return o;
        double f = Hail.numberFlux(h) * (1 + um / vt);
        for (int k = 0; k < 4; k++) {
            if (k == 3 && h.mm() < 35) continue;
            o[k] = (float) (f * shareAbove(h.mm(), um, KINDS[k]));
        }
        return o;
    }

    public static void tick(MinecraftServer s) {
        ServerLevel ow = s.overworld();
        if (enabled && !HailMap.noDose()) chunks(ow);
        if (++tick % 10 != 0) return;
        WeatherState.Snapshot snap = WeatherState.latest;
        if (snap == null && !Hail.overridden()) return;
        for (ServerPlayer p : ow.players()) {
            Hail.At h = Hail.at(snap, p.getX(), p.getZ());
            if (h.any() && !p.isSpectator()) hitPlayer(ow, p, h, snap, 0.5);
        }
    }

    /** Loaded chunks around the players, nearest first, catch up with the hail dose (as WindDamage). */
    private static void chunks(ServerLevel l) {
        List<ServerPlayer> pl = l.players();
        if (pl.isEmpty()) return;
        int view = Math.min(32, l.getServer().getPlayerList().getViewDistance()), side = 2 * view + 1, total = side * side;
        long end = System.nanoTime() + BUDGET;
        for (int i = 0; i < LOOK; i++) {
            int q = cursor++;
            if (cursor >= total * pl.size()) cursor = 0;
            ServerPlayer p = pl.get(q / total % pl.size());
            int[] o = spiral(q % total);
            LevelChunk c = l.getChunkSource().getChunkNow(p.chunkPosition().x + o[0], p.chunkPosition().z + o[1]);
            if (c == null) continue;
            if (chunk(l, c) && System.nanoTime() > end) return;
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

    /**
     * Share of the leaves gone at the top of the crowns after a dose of leaf-breaking stones per face: hail shreds
     * and thins a crown, it does not peel it off layer by layer.
     */
    static float leafShare(float dose) { return (float) (0.5 * (1 - Math.exp(-0.06 * dose))); }

    /** One chunk: every column's first block in the stones' way takes the hits of the dose not yet applied here. */
    private static boolean chunk(ServerLevel l, LevelChunk c) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        float[] d = HailMap.dose(x0 + 8, z0 + 8);
        if (d == null) return false;
        List<Float> had = c.getAttached(APPLIED);
        float[] de = new float[4];
        boolean worth = false;
        for (int k = 0; k < 4; k++) {
            float h = had != null && had.size() > k ? had.get(k) : 0f;
            de[k] = h > 2 * d[k] + MIN_STEP ? d[k] : d[k] - h;
            if (k < 3 && de[k] >= MIN_STEP) worth = true;
        }
        float had3 = d[3] - de[3], share = leafShare(d[3]);
        boolean leaves = share - leafShare(had3) >= 0.02f;
        worth |= leaves;
        if (!worth) return false;
        for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++)
            if (l.getChunkSource().getChunkNow(c.getPos().x + a, c.getPos().z + b) == null) return false;
        float dMax = d[6];
        Vec3 dir = from(Hail.vt(Math.max(5, dMax * 0.6)), new double[]{d[4], d[5]});
        double hz = Math.hypot(dir.x, dir.z), reach = hz > 1e-3 ? Math.min(24, 14 / hz) : 24;   // at most 14 blocks sideways
        for (int i = 0; i < 256; i++) {
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            int top = l.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            Vec3 ground = new Vec3(x + 0.5, top + 0.05, z + 0.5);
            BlockHitResult hr = l.clip(new ClipContext(ground.add(dir.scale(reach)), ground.add(dir.scale(-1.0)), ClipContext.Block.OUTLINE,
                    ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty()));
            if (hr.getType() != HitResult.Type.BLOCK) continue;
            BlockPos at = hr.getBlockPos();
            if (at.getX() >> 4 != c.getPos().x || at.getZ() >> 4 != c.getPos().z) continue;   // a neighbour's block: its own turn
            BlockState st = l.getBlockState(at);
            int k = kind(st);
            if (k < 0 || k == 3 || de[k] <= 0) continue;
            int n = poisson(de[k]);
            if (n > 0) breakIt(l, at, st, dMax, n);
        }
        if (leaves) broken += dev.mcweather.wind.WindDamage.hailLeaves(l, c, share);
        c.setAttached(APPLIED, List.of(d[0], d[1], d[2], leaves ? d[3] : had3));
        c.markUnsaved();
        return true;
    }

    /** Wind (m/s) the stones are carried with here, {x, z}; the gusts drive them. */
    private static double[] wind(WeatherState.Snapshot snap, double x, double z) {
        float[] w = WindField.at(snap, x, z);
        if (w == null) return new double[]{0, 0};
        double m = Math.hypot(w[0], w[1]);
        double f = m > 0.1 ? w[2] / m : 1;
        return new double[]{w[0] * f, w[1] * f};
    }

    /** Energy (J) of one stone of d mm in wind speed u. */
    static double energy(double dMm, double u) {
        double vt = Hail.vt(dMm);
        return 0.5 * Hail.mass(dMm) * (vt * vt + u * u);
    }

    /** Health points a stone of e joules takes: 2 cm half a point, 3 cm one heart, 4.4 cm three hearts, 7 cm kills. */
    static double hp(double e) { return 0.8 * Math.pow(e, 0.75); }

    /**
     * Half hearts a minute from the many small stones of pea to grape sized hail, none of which counts alone: about
     * 1-3 for peas, 8 for 1.5 cm in calm air, twice that in a 20 m/s wind. Fades out where the single stones take
     * over (hp).
     */
    static double sting(double mm, double rate, double u) {
        if (mm < 5) return 0;
        return 8 * Math.min(1, mm / 15) * Math.max(0, Math.min(1, (25 - mm) / 8)) * Math.max(0.3, Math.min(1, rate / 2)) * (1 + Math.min(u, 30) / 20);
    }

    /** Share of the stones whose energy passes e (sizes drawn by Hail.draw, energy rises with size). */
    static double shareAbove(double dMax, double u, double e) {
        if (energy(dMax, u) <= e) return 0;
        if (energy(Hail.draw(dMax, 0), u) > e) return 1;
        double lo = 0, hi = 1;
        for (int i = 0; i < 14; i++) {
            double mid = 0.5 * (lo + hi);
            if (energy(Hail.draw(dMax, mid), u) > e) hi = mid; else lo = mid;
        }
        return 1 - hi;
    }

    private static int poisson(double lambda) {
        if (lambda <= 0) return 0;
        if (lambda > 30) return (int) Math.max(0, Math.round(lambda + Math.sqrt(lambda) * R.nextGaussian()));
        double l = Math.exp(-lambda), p = 1;
        int k = 0;
        do { k++; p *= R.nextDouble(); } while (p > l);
        return k - 1;
    }

    /** The direction the stones come from (unit, pointing up and upwind). */
    private static Vec3 from(double vt, double[] u) {
        return new Vec3(-u[0], vt, -u[1]).normalize();
    }

    /** Leaf blocks a stone coming in to at along from passes; -1: something solid is in its way. */
    private static int leavesOn(ServerLevel l, Vec3 at, Vec3 from, net.minecraft.world.entity.Entity e) {
        Vec3 end = at.add(from.scale(40)), a = at;
        for (int n = 0; n < 6; n++) {
            BlockHitResult hr = l.clip(new ClipContext(a, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, e));
            if (hr.getType() == HitResult.Type.MISS) return n;
            if (!(l.getBlockState(hr.getBlockPos()).getBlock() instanceof LeavesBlock)) return -1;
            a = hr.getLocation();                                       // on past this leaf block
            for (int k = 0; k < 8 && BlockPos.containing(a).equals(hr.getBlockPos()) || k == 0; k++) a = a.add(from.scale(0.25));
            if (a.subtract(at).dot(from) >= 40) return n + 1;
        }
        return -1;
    }

    private static void hitPlayer(ServerLevel l, ServerPlayer p, Hail.At h, WeatherState.Snapshot snap, double dt) {
        if (p.isCreative()) return;
        double[] u = wind(snap, p.getX(), p.getZ());
        double um = Math.hypot(u[0], u[1]), vt = Hail.vt(h.mm());
        int n = hp(energy(h.mm(), um)) < MIN_HP ? 0 : poisson(Hail.numberFlux(h) * (BODY_TOP + BODY_SIDE * um / vt) * dt);
        double sting = sting(h.mm(), h.rate(), um) * dt / 60;
        boolean stung = R.nextDouble() < sting;
        if (n == 0 && !stung) return;
        int leaves = leavesOn(l, p.getEyePosition(), from(vt, u), p);
        if (leaves < 0) return;
        double left = Math.pow(LEAF_PASS, leaves);
        double sum = stung && R.nextDouble() < left ? 1 : 0;
        for (int i = 0; i < n; i++) {
            double d = Hail.draw(h.mm(), R.nextDouble());
            double hp = hp(energy(d, um) * left);
            if (hp >= MIN_HP) sum += Math.min(24, hp);
        }
        if (sum <= 0) return;
        DamageSource ds = new DamageSource(l.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(HAIL));
        if (DEV) ArwenWeather.LOG.info("hail hit: n {} sum {} wind {} health {}", n, String.format("%.1f", sum), String.format("%.1f", um), p.getHealth());
        p.hurtServer(l, ds, (float) Math.min(40, sum));
    }

    /** What hail can do to this block (index into KINDS); -1: nothing. */
    private static int kind(BlockState st) {
        if (st.is(ConventionalBlockTags.GLASS_BLOCKS_TINTED)) return -1;
        if (st.is(ConventionalBlockTags.GLASS_BLOCKS) || st.is(ConventionalBlockTags.GLASS_PANES)) return 0;
        if (st.getBlock() instanceof CropBlock) return 2;
        if (st.is(Blocks.SHORT_GRASS) || st.is(Blocks.TALL_GRASS) || st.is(Blocks.FERN) || st.is(Blocks.LARGE_FERN)
                || st.is(BlockTags.SMALL_FLOWERS) || st.getBlock() instanceof TallFlowerBlock) return 1;
        if (st.getBlock() instanceof LeavesBlock && !st.getValue(LeavesBlock.PERSISTENT)) return 3;
        return -1;
    }

    /**
     * n hits: crops lose two growth stages a hit under small hail; clean glass cracks on a single hit (two or more,
     * or a hit on cracked glass, break it); everything else breaks.
     */
    private static void breakIt(ServerLevel l, BlockPos at, BlockState st, float dMax, int n) {
        if (n == 1 && dev.mcweather.wind.CrackedGlass.crackable(st)) {
            if (dev.mcweather.wind.CrackedGlass.crack(l, at)) { cracked++; return; }
        }
        if (st.getBlock() instanceof CropBlock c && dMax < 40) {
            int age = c.getAge(st), left = age - 2 * n;
            if (left >= 0 && age > 0) { l.setBlock(at, c.getStateForAge(left), 3); broken++; return; }
        }
        l.destroyBlock(at, false);
        broken++;
    }
}
