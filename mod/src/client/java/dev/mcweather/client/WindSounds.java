package dev.mcweather.client;

import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Wind you hear, from the model's 10 m wind at the camera. */
public final class WindSounds {
    private WindSounds() {}

    static final SoundEvent BASE = ev("wind.base"), HOWL = ev("wind.howl"), LEAVES = ev("wind.leaves"),
            GALE = ev("wind.gale"), EAR = ev("wind.ear"), ROAR = ev("wind.forest_roar"),
            IN_WIND = ev("wind.indoor"), CREAK = ev("wind.creak"), ROOF = ev("rain.roof"),
            ROOF_HEAVY = ev("rain.roof_heavy"), ROOF_DULL = ev("rain.roof_dull"), RAIN_OUT = ev("rain.outside"), HAIL_ROOF = ev("hail.roof"),
            HAIL_GLASS = ev("hail.glass");

    private static Loop base, howl, leaves, gale, ear, roar, inWind, creak, roof, roofHeavy, roofDull, rainOut, hailRoof, hailGlass;
    /** Share of the ground 8-48 blocks around that is under tree crowns (smoothed), and the slow gust for the roar. */
    private static float forest = 0f, roarGust = 1f;
    private static int restartCooldown, idle, scan;
    // exposure state (refreshed every second; smoothed)
    private static float exposure = 1f, heightF = 1f, shelter = 1f, leafAmt = 0f, open = 1f;
    private static float inSlow;
    private static float turb, gustEnv, gustTarget;
    private static int gustPhase;
    private static float riseK, fallK;
    private static final RandomSource RNG = RandomSource.create();
    /** For the debug overlay / logs: effective wind speed at the ear, m/s. */
    public static volatile float heard;
    static float openness() { return open; }
    static volatile float lee = 1f;

    private static SoundEvent ev(String name) {
        return SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("arwenweather", name));
    }

    static void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null || mc.gameRenderer == null) { stopAll(); return; }
        if (mc.isPaused()) return;
        boolean on = ClientWeather.active;
        idle = on ? 0 : idle + 1;
        if (idle > 100) { stopAll(); return; }

        float wx = ClientWeather.windX, wz = ClientWeather.windZ;
        float mean = (float) Math.sqrt(wx * wx + wz * wz);
        float g = ClientWeather.gust, gi = ClientWeather.gidx;
        float ratio = Float.isFinite(g) && mean > 0.5f ? clamp(g / mean, 1f, 3f) : 1.4f;
        float gix = Float.isFinite(gi) ? gi : 0.3f;

        if (scan-- <= 0) { scan = 20; scanSurroundings(mc); }
        stepGusts(ratio, gix);

        float f = Math.max(0.15f, 1f + turb + gustEnv);
        float open10 = mean * exposure * heightF;
        float s = open10 * shelter * f;
        float sl = open10 * f;
        heard = s;

        float mute = on ? open : 0f;
        if (mc.player.isUnderWater()) mute = 0f;
        mute *= 0.3f;
        // indoors the open-air layers give way to the muffled room variants below
        float ind = Indoor.amount;
        float muteEar = mute * (1f - ind);
        mute *= 1f - ind + ind * Math.min(0.4f, Indoor.air);

        // the rush is a bed, not the main event: it stays below the howls and the ear buffeting
        float vBase = (float) Math.pow(clamp((s - 1.2f) / 18f, 0f, 1f), 1.0) * 0.5f * mute;
        float hw = 0.5f * (1f - 0.5f * forest);
        float vHowl = (float) Math.pow(clamp((s - 10f) / 16f, 0f, 1f), 1.5) * 0.4f * hw * mute;
        float vGale = (float) Math.pow(clamp((s - 16f) / 16f, 0f, 1f), 1.4) * 0.55f * hw * mute;
        float pGale = clamp(0.85f + 0.02f * Math.max(0f, s - 14f) + 0.25f * gustEnv, 0.75f, 1.5f);
        float yaw = (float) Math.toRadians(mc.gameRenderer.getMainCamera().yRot());
        float fx = -(float) Math.sin(yaw), fz = (float) Math.cos(yaw);
        float rx = -fz, rz = fx;
        float ux = mean > 0.1f ? -wx / mean : 0f, uz = mean > 0.1f ? -wz / mean : 0f;
        float side = ux * rx + uz * rz, front = ux * fx + uz * fz;
        float earDir = 0.35f + 0.65f * Math.abs(side) + 0.15f * Math.max(0f, front) - 0.2f * Math.max(0f, -front);
        float eddy = clamp(0.55f + 1.2f * Math.max(0f, turb) + 0.8f * gustEnv, 0.4f, 1.4f);
        float vEar = (float) Math.min(1f, (float) Math.pow(clamp((s * shelter - 2.5f) / 12f, 0f, 1f), 1.0) * 1.0f * earDir * eddy) * muteEar;
        // leaves stir mostly in the puffs: louder during a gust, quiet in the lulls between them
        float puff = clamp(0.45f + 0.55f * (gustEnv + Math.max(0f, turb)) / Math.max(0.15f, 0.5f * (ratio - 1f)), 0.4f, 1f);
        float vLeaf = 0.7f * leafAmt * puff * (float) Math.pow(clamp((sl - 1.5f) / 12f, 0f, 1f), 0.9) * muteEar;
        float pBase = clamp(0.72f + 0.028f * s, 0.6f, 1.5f);
        float pHowl = clamp(0.8f + 0.03f * Math.max(0f, s - 8f), 0.7f, 1.7f);
        float pLeaf = clamp(0.97f + 0.006f * sl, 0.95f, 1.1f);
        roarGust += (f - roarGust) * 0.01f;
        float sr = mean * roarGust;
        float mRoar = on && !mc.player.isUnderWater() ? 0.3f * (float) Math.sqrt(Math.max(0f, open)) : 0f;
        float vRoar = forest * (float) Math.pow(clamp((sr - 6f) / 20f, 0f, 1f), 1.2) * 1.4f * mRoar * Indoor.low;
        float pRoar = clamp(0.9f + 0.008f * Math.max(0f, sr - 9f), 0.88f, 1.1f);

        // Indoor variants
        boolean dry = !mc.player.isUnderWater() && on;
        float inM = dry ? ind * Math.min(1f, 1.6f * Indoor.low) : 0f;
        float sIn = open10 * f;
        inSlow += (sIn - inSlow) * 0.03f;                          // ~1.7 s
        float vIn = (float) Math.pow(clamp((inSlow - 4f) / 22f, 0f, 1f), 1.2) * 0.30f * inM;
        float pIn = 1f;
        int kind = Indoor.roofKind;
        float creakK = kind == 0 ? 1f : kind == 1 ? 0.5f : kind == 2 ? 0.7f : 0.6f;
        float vCreak = (float) Math.pow(clamp((sIn - 13f) / 20f, 0f, 1f), 1.1) * 0.35f * creakK * inM;
        // drops on the roof: the patter only comes through something thin, a metre of planks leaves a faint low thud
        float matP = kind == 2 ? 1.25f : kind == 1 ? 0.85f : 1f;
        float show = clamp(ClientWeather.precipShow, 0f, 1f);
        // at or below freezing the model's "rain" is graupel and riming snow, drawn as snow: it does not drum
        float rr = ClientWeather.rainRate * clamp(ClientWeather.t2c / 1.5f, 0f, 1f);
        float rM = dry ? show * Indoor.patter : 0f;
        float vRoof = (float) Math.pow(clamp(rr / 4f, 0f, 1f), 0.6) * 0.5f * rM;
        float vRoofH = clamp((rr - 8f) / 30f, 0f, 1f) * 0.6f * rM;
        float vDull = dry ? (float) Math.pow(clamp(rr / 20f, 0f, 1f), 0.6) * 0.8f * show * Indoor.thud : 0f;
        // the rain outside, through the door, a window or down the hallway, from that side
        float vOut = dry ? (float) Math.pow(clamp(rr / 12f, 0f, 1f), 0.5) * 0.9f * show * ind * Indoor.air : 0f;
        float vHail = 0f, vHailG = 0f;
        try {
            var h = dev.mcweather.link.Hail.at(ClientWeather.snap(), mc.player.getX(), mc.player.getZ());
            if (h != null && h.any()) {
                float hf = (float) Math.pow(clamp((float) dev.mcweather.link.Hail.numberFlux(h) / 60f, 0f, 1f), 0.5);
                vHail = dry ? hf * 0.8f * Indoor.patter : 0f;
                if (dry) vDull = Math.min(1f, vDull + hf * Indoor.thud);
                // stones clinking on the window panes around: indoors and out (standing by a glass wall), cave-muted
                vHailG = hf * 0.75f * Indoor.glass * (dry ? 1f : 0f);
            }
        } catch (RuntimeException ignored) {}

        if (restartCooldown > 0) restartCooldown--;
        base = keep(mc, base, BASE, vBase, pBase);
        howl = keep(mc, howl, HOWL, vHowl, pHowl);
        leaves = keep(mc, leaves, LEAVES, vLeaf, pLeaf);
        gale = keep(mc, gale, GALE, vGale, pGale);
        ear = keep(mc, ear, EAR, vEar, 1f);
        roar = keep(mc, roar, ROAR, vRoar, pRoar);
        inWind = keep(mc, inWind, IN_WIND, vIn, pIn);
        creak = keep(mc, creak, CREAK, vCreak, 1f);
        roof = keep(mc, roof, ROOF, vRoof, matP);
        roofHeavy = keep(mc, roofHeavy, ROOF_HEAVY, vRoofH, matP);
        roofDull = keep(mc, roofDull, ROOF_DULL, vDull, 1f);
        rainOut = keep(mc, rainOut, RAIN_OUT, vOut, 1f);
        if (rainOut != null) { rainOut.px = Indoor.outX * rx + Indoor.outZ * rz; rainOut.pz = -(Indoor.outX * fx + Indoor.outZ * fz); }
        hailRoof = keep(mc, hailRoof, HAIL_ROOF, vHail, matP);
        hailGlass = keep(mc, hailGlass, HAIL_GLASS, vHailG, 1f);
        if (ear != null) { ear.px = side; ear.pz = -front; }
    }

    /** Ornstein-Uhlenbeck turbulence plus discrete gust events (rate and sharpness from the gustiness index). */
    private static void stepGusts(float ratio, float gi) {
        float dt = 0.05f;
        float tau = 1.5f - 0.8f * gi;
        float sigma = 0.06f + 0.10f * gi + 0.08f * (ratio - 1f);
        turb += -turb / tau * dt + sigma * (float) Math.sqrt(2 * dt / tau) * (float) RNG.nextGaussian();
        turb = clamp(turb, -0.5f, 0.8f);
        float rate = 0.04f + 0.22f * gi;
        if (gustPhase == 0 && RNG.nextFloat() < rate * dt) {
            gustTarget = (ratio - 1f) * (0.45f + 0.55f * RNG.nextFloat());
            float rise = (2.6f - 1.9f * gi) * (0.7f + 0.6f * RNG.nextFloat());   // s
            float fall = (5.0f - 2.5f * gi) * (0.7f + 0.6f * RNG.nextFloat());
            riseK = 1f - (float) Math.exp(-dt * 3f / rise);
            fallK = 1f - (float) Math.exp(-dt * 3f / fall);
            gustPhase = 1;
        }
        if (gustPhase == 1) {
            gustEnv += (gustTarget * 1.05f - gustEnv) * riseK;
            if (gustEnv >= gustTarget) gustPhase = 2;
        } else {
            gustEnv += (0f - gustEnv) * fallK;
            if (gustPhase == 2 && gustEnv < 0.03f * Math.max(gustTarget, 0.1f)) gustPhase = 0;
        }
    }

    /** Terrain position, height above ground, forest and building shelter, sky openness. */
    private static void scanSurroundings(Minecraft mc) {
        Level lv = mc.level;
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        int px = (int) Math.floor(c.x), pz = (int) Math.floor(c.z);
        double kv = WorldScale.k, kh = WorldScale.h;
        int ground = lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, px, pz);
        // terrain shelter for the wind's direction: lee of cliffs and ridges, speed-up on crests (loaded ground only)
        float e = 1f;
        if (Math.hypot(ClientWeather.windX, ClientWeather.windZ) > 0.3)
            e = dev.mcweather.wind.Lee.factor((x, z) -> lv.hasChunk(x >> 4, z >> 4)
                    ? lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) : dev.mcweather.wind.Lee.UNKNOWN,
                    c.x, c.z, ClientWeather.windX, ClientWeather.windZ);
        lee = e;
        // log wind profile above the ground (10 m = model level), z0 0.3 m
        double feet = mc.player.getY();
        float agl = (float) Math.max(0, (feet - ground) * kv);
        float hf = clamp((float) (Math.log((agl + 10) / 0.3) / Math.log(10 / 0.3)), 1f, 1.8f);
        // leaves around and above the player (sparse sample)
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        int py = (int) Math.floor(c.y), leavesN = 0, above = 0;
        for (int dx = -6; dx <= 6; dx += 2)
            for (int dz = -6; dz <= 6; dz += 2)
                for (int dy = -3; dy <= 9; dy += 2) {
                    mp.set(px + dx, py + dy, pz + dz);
                    if (lv.getBlockState(mp).is(BlockTags.LEAVES)) { leavesN++; if (dy > 0 && Math.abs(dx) <= 2 && Math.abs(dz) <= 2) above++; }
                }
        float leaf = clamp(leavesN / 35f, 0f, 1f);
        float sh = 1f - 0.45f * clamp(above / 4f, 0f, 1f) - 0.15f * leaf;
        // a hole, a bank or a wall around the player (weak shelter); rooms have their own sound
        float cv = (float) dev.mcweather.wind.Cover.share(lv, c.x, c.y, c.z, ClientWeather.windX, ClientWeather.windZ);
        cv = Math.min(sh, cv / Math.min(1f, Math.max(0.1f, e)));
        sh += (cv - sh) * (1f - Indoor.amount);
        mp.set(px, (int) Math.floor(c.y), pz);
        float sky = lv.getBrightness(LightLayer.SKY, mp) / 15f;
        int surf = lv.getHeight(Heightmap.Types.MOTION_BLOCKING, px, pz);
        float o = (float) Math.pow(sky, 2.5);
        if (c.y < surf && surf - c.y < 8) o = Math.max(o, 0.18f);
        // forests around: columns whose top is leaves, on rings 8-48 blocks out (loaded chunks only)
        int trees = 0, cols = 0;
        for (int r = 8; r <= 48; r += 8)
            for (int a = 0; a < 16; a++) {
                double ang = (a + 0.5 * (r / 8 % 2)) * Math.PI / 8;
                int qx = px + (int) Math.round(r * Math.cos(ang)), qz = pz + (int) Math.round(r * Math.sin(ang));
                if (!lv.hasChunk(qx >> 4, qz >> 4)) continue;
                cols++;
                if (lv.getHeight(Heightmap.Types.MOTION_BLOCKING, qx, qz) > lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, qx, qz)) trees++;
            }
        float fo = cols > 0 ? clamp(trees / (0.45f * cols), 0f, 1f) : forest;      // 45 % crown cover counts as full forest
        forest += (fo - forest) * 0.3f;
        // smooth so walking past a tree or a doorway does not click
        exposure += (e - exposure) * 0.5f; heightF += (hf - heightF) * 0.5f;
        shelter += (sh - shelter) * 0.5f; leafAmt += (leaf - leafAmt) * 0.5f; open += (o - open) * 0.6f;
    }

    private static Loop keep(Minecraft mc, Loop l, SoundEvent ev, float vol, float pitch) {
        if (l != null && (l.isStopped() || !mc.getSoundManager().isActive(l)) && l.age > 40) l = null;
        if (l == null) {
            if (vol < 0.002f || restartCooldown > 0) return null;
            l = new Loop(ev);
            mc.getSoundManager().play(l);
            restartCooldown = 10;
        }
        l.targetVol = vol; l.targetPitch = pitch;
        return l;
    }

    private static void stopAll() {
        for (Loop l : new Loop[]{base, howl, leaves, gale, ear, roar, inWind, creak, roof, roofHeavy, roofDull, rainOut, hailRoof, hailGlass}) if (l != null) l.end();
        base = howl = leaves = gale = ear = roar = inWind = creak = roof = roofHeavy = roofDull = rainOut = hailRoof = hailGlass = null;
    }

    static float clamp(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }

    static final class Loop extends AbstractTickableSoundInstance {
        float targetVol, targetPitch = 1f, px, pz;
        int age;
        private boolean ending;

        Loop(SoundEvent ev) {
            super(ev, SoundSource.WEATHER, SoundInstance.createUnseededRandom());
            looping = true; delay = 0; relative = true; attenuation = SoundInstance.Attenuation.NONE;
            x = y = z = 0; volume = 0f;
        }

        void end() { ending = true; targetVol = 0f; }

        @Override public boolean canStartSilent() { return true; }

        @Override
        public void tick() {
            age++;
            volume += (targetVol - volume) * 0.12f;      // ~0.4 s
            pitch += (targetPitch - pitch) * 0.08f;
            x += (px - x) * 0.1; z += (pz - z) * 0.1;
            if (ending && volume < 0.002f) stop();
        }
    }
}
