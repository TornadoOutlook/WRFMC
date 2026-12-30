package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;

/**
 * What the client draws, from the model at the camera: rain/snow intensity, overcast (sky and fog darkening), thunder
 * and the near-surface wind. Updated every client tick, smoothed so grid edges and new snapshots fade. Singleplayer
 * only: the snapshot lives in this JVM, filled by the integrated server's link.
 */
public final class ClientWeather {
    private ClientWeather() {}

    public static volatile boolean active;
    /** Rendered precipitation strength 0..1 (vanilla's rain level for drawing columns/particles). */
    public static volatile float precip, oPrecip;
    /** Sky/fog darkening 0..1 (vanilla's rain level everywhere else). */
    public static volatile float dark, oDark;
    public static volatile float thunder, oThunder;
    /** Surface wind at the camera, m/s (+x east, +z south). */
    public static volatile float windX, windZ;
    public static volatile float gust = Float.NaN, gidx = Float.NaN;
    public static volatile float snowFrac;
    /**
     * Smoothed rain and snow rate at the camera (mm/h water), 2 m temperature (deg C), local wind incl. gust and lee
     * (m/s), blizzard 0..1.
     */
    public static volatile float rainRate, snowRate, t2c = 10f, windLocal, blizzard;
    /** Ground fog at the camera: visibility in metres (20 km = none) and how much of it to draw, 0..1. */
    public static volatile float fogVis = 20000f, fogAmt;
    /** Perceived metres per block for ground-fog visibility (clouds_vol.fsh groundFog uses the same). */
    static final double FOG_MPB = 5.0;
    /** 0..1: how far the camera itself stands in ground fog (fogAmt also counts rain, snow and dust in the air). */
    public static volatile float fogIn;
    private static float fogBaseM = Float.NaN;
    public static volatile float ovcLight = 1f;

    /**
     * 0..1: like precip, but of the rain all round (RainHaze): how grey it makes the air. precip is what falls right
     * here.
     */
    public static volatile float veil;
    private static RainHaze.Air air = new RainHaze.Air(0, 0); private static int airTick;

    /**
     * 0..1: how much falling rain or snow takes the light of the cloud it falls from (snow half: white ground lights
     * it from below).
     */
    public static float wetShade() {
        return Math.min(1f, veil * 1.6f) * (1f - 0.5f * snowRate / Math.max(rainRate + snowRate, 1e-3f));
    }
    static float rainUp() { return 1f - 0.3f * wetShade() * clamp((1f - ovcLight) / 0.45f); }

    /**
     * Where the model's cloud on the ground really begins above this ground (m). The model's ground is smooth: over a
     * valley deeper than it knows its fog is a low cloud overhead.
     */
    static double fogBase(WeatherState.Grid g, dev.mcweather.micro.MicroSky.Local here, double x, double z) {
        double sp = here.t - here.td, m = g.sample("t2", x, z) - 273.15f - g.sample("td2", x, z);
        double down = here.elev - here.h;
        if (Double.isFinite(m) && down > 0) sp = Math.max(sp, m + 0.007 * down * (1 - clamp(-here.dPool) * clamp((float) (130 - down) / 100)));
        return 125 * Math.max(0, sp - 0.4);
    }
    /** 0-1: how far the camera is inside a model cloud (cover, base and top at the drifted camera column). */
    public static volatile float cloudIn;
    public static volatile float devCloudIn = -1f;
    /** 1 = falling rain/snow drawn around the camera, 0 = camera above the cloud top it falls from. */
    public static volatile float precipShow = 1f;
    /** Blowing snow/sand/dust at the camera: 0..1 share of the visibility loss, and its colour (0..1 rgb). */
    public static volatile float sunDim;
    /** 0..1: cloud and rain between the camera and the sun (or moon): hides the disc and its glow only. */
    public static volatile float sunOcc;
    public static volatile float seen = 1f;
    public static volatile float blowAmt, blowR = 0.9f, blowG = 0.9f, blowB = 0.92f;
    /**
     * For the cloud shader, in blocks: 1/visibility through falling precipitation (the whole column up to the clouds)
     * and through the shallow layer (ground fog, blowing snow/sand) with that layer's top as world Y.
     */
    public static volatile float invVisDeep, invVisLow, lowTopY = -1e6f;
    private static float blowVis = 20000f;                             // blocks, through blowing snow alone
    private static float blizz, blowSrcSnow, blowSrcSand, blowSrcDust, blowAgl; private static int blowTick;

    public static WeatherState.Snapshot snap() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.hasSingleplayerServer()) return null;
        return WeatherState.latest;
    }

    static void tick(Minecraft mc) {
        WeatherState.Snapshot s = snap();
        oPrecip = precip; oDark = dark; oThunder = thunder;
        if (s == null || mc.gameRenderer == null) {
            active = false;
            precip = veil = dark = thunder = fogAmt = fogIn = cloudIn = 0; fogBaseM = Float.NaN; fogVis = blowVis = 20000f;
            return;
        }
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        WeatherState.Grid g = s.at(c.x, c.z);
        if (g == null) { active = false; fogAmt = fogIn = cloudIn = 0; fogBaseM = Float.NaN; fogVis = blowVis = 20000f; return; }
        active = true;
        var here = dev.mcweather.micro.Micro.at(g, mc.level, c.x, c.z);
        float rain = nz(here.rain), snow = nz(here.snow);
        float dr0 = VolClouds.devRain(); if (dr0 >= 0) rain = dr0;
        // above the cloud top the rain and snow fall below you: no fog, grey air or dark sky from them up here
        rain *= precipShow; snow *= precipShow;
        float rate = Math.max(0, rain) + Math.max(0, snow);
        seen = VolClouds.drawn(s, c.x, c.z);
        float show = CloudSettings.rainOff ? 0f : seen, rate1 = rate * show;
        float pi = clamp((float) Math.sqrt(rate1 / 8.0));
        if (rate1 < 0.05f) pi = 0;
        if (airTick++ % 4 == 0) air = RainHaze.around(s, c.x, c.z, dev.mcweather.link.WorldScale.h, rain * seen, snow * seen);
        float hr = CloudSettings.rainOff ? 0f : air.rain() * precipShow, hs = CloudSettings.rainOff ? 0f : air.snow() * precipShow;
        float vl = hr + hs < 0.02f ? 0f : clamp((float) Math.sqrt((hr + hs) / 8.0) * RainHaze.murk(hr + 4 * hs) * 1.3f);
        // overcast: mean cover (weighted by cloud water path when exported) within ~1.5 km
        double sum = 0, sumP = 0; int cnt = 0; float ltg = Float.NaN;
        for (int a = -2; a <= 2; a++)
            for (int b = -2; b <= 2; b++) {
                double x = c.x + a * 50, z = c.z + b * 50;
                WeatherState.Grid gg = s.at(x, z);
                if (gg == null) continue;
                float q = VolClouds.drawn(s, x, z), cv = q * gg.sample("cover", x, z), pth = q * gg.sample("path", x, z);
                float lg = q * gg.sample("ltg", x, z);
                if (Float.isFinite(lg)) ltg = Float.isFinite(ltg) ? Math.max(ltg, lg) : lg;
                if (!Float.isFinite(cv)) continue;
                float w = Float.isFinite(pth) ? clamp(pth / 0.15f) : 1f;
                sum += cv * w; cnt++; sumP += Float.isFinite(pth) ? pth : 0;
            }
        float over = cnt > 0 ? (float) (sum / cnt) * precipShow : 0;
        float ol = cnt > 0 ? 0.55f + 0.45f / (1f + 3f * Math.max(0f, (float) (sumP / cnt) * precipShow - 0.15f)) : 1f;
        ovcLight += (ol - ovcLight) * 0.05f;
        // thunderstorm darkness where the model has lightning overhead (heavy rain when it does not export it)
        float th = Float.isFinite(ltg) ? clamp(ltg / 0.3f) * precipShow : clamp((rate1 - 15f) / 25f);
        float k = 0.05f;                                     // ~1 s time constant
        precip += (pi - precip) * k * 0.5f;                 // ~2 s: rain eases in and out
        veil += (vl - veil) * k * 0.4f;
        dark += (Math.max(Math.min(pi, vl), 0.6f * over) - dark) * k;
        thunder += (th - thunder) * k;
        float wx = nz(here.wx), wz = nz(here.wz);
        windX += (wx - windX) * k; windZ += (wz - windZ) * k;
        float gs = here.gust, gi = g.sample("gidx", c.x, c.z);
        gust = !Float.isFinite(gs) ? Float.NaN : Float.isFinite(gust) ? gust + (gs - gust) * k : gs;
        gidx = !Float.isFinite(gi) ? Float.NaN : Float.isFinite(gidx) ? gidx + (gi - gidx) * k : gi;
        snowFrac = rate > 0 ? Math.max(0, snow) / rate : 0;
        rainRate += (Math.max(0, rain) - rainRate) * k * 0.5f; snowRate += (Math.max(0, snow) - snowRate) * k * 0.5f;
        if (Float.isFinite(here.t)) t2c += (here.t - t2c) * k;
        // ground fog: inside the layer the model's visibility, fading out over ~30 m above its top
        float vis = g.sample("fogvis", c.x, c.z) * 1000f, top = g.sample("fogtop", c.x, c.z);
        float in = 0;
        if (VolClouds.devFogOn()) { float[] t = VolClouds.devFog(s, g, c.x, c.z); vis = t[0] * 1000f; top = t[1]; }
        if (Float.isFinite(vis) && Float.isFinite(top) && top > 0 && vis < 10000f && mc.level != null) {
            float el = g.sample("elev", c.x, c.z);
            double kk = dev.mcweather.link.WorldScale.k;
            double topY = s.seaY() + (Math.max(0, Float.isFinite(el) ? el : 0f) + top) / kk;
            double feet = mc.player != null ? Math.min(c.y, mc.player.getY()) : c.y - 1.62;
            in = clamp((float) (1.0 - (feet - topY) / 3.0)) * clamp((10000f - vis) / 5000f);
            if (Float.isFinite(here.t) && Float.isFinite(here.td)) {
                double ground = mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (int) Math.floor(c.x), (int) Math.floor(c.z));
                float fb = (float) fogBase(g, here, c.x, c.z);
                fogBaseM = Float.isFinite(fogBaseM) ? fogBaseM + (fb - fogBaseM) * 0.012f : fb;
                double base = ground + fogBaseM / kk;
                in *= clamp((float) (1 - (base - feet) / 12));
            }
            // no ground fog in a cave (no sky light at the camera)
            in *= clamp((mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, net.minecraft.core.BlockPos.containing(c)) - 8) / 7f);
            // felt at the player's scale (FOG_MPB m per block), not the map's: everything downstream divides by h
            vis *= (float) (dev.mcweather.link.WorldScale.h / FOG_MPB);
        } else vis = 20000f;
        float vr = hr > 0.02f ? 10000f * (float) Math.pow(hr, -0.63) : 1e9f;
        float vs = hs > 0.01f ? 1200f * (float) Math.pow(hs, -0.7) : 1e9f;
        // (a trace of fog is a thin fog: the visibility alone, taken whatever the amount, whited out the whole sky at
        // once)
        fogIn += (in - fogIn) * 0.12f;
        if (fogIn < 0.004f) fogIn = 0;
        in = fogIn;
        float vf = in > 0 ? vis / in : 1e9f;
        // deep underground none of the weather's haze: no sky light and well below the surface (a dark room keeps it
        // outside its windows)
        float open = 1f;
        if (mc.level != null && mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, net.minecraft.core.BlockPos.containing(c)) == 0)
            open = clamp(1f - (float) (mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(c.x), (int) Math.floor(c.z)) - c.y - 8) / 12f);
        vr /= Math.max(open, 1e-4f); vs /= Math.max(open, 1e-4f);
        if (mc.level != null && (blowTick++ % 10 == 0)) sampleGround(mc, c);
        float u = (float) Math.hypot(windX, windZ);
        if (Float.isFinite(gust)) u = 0.6f * u + 0.4f * gust;
        final float uRaw = u;
        u *= Math.max(0.4f, Math.min(1.3f, WindSounds.lee));
        float wet = clamp(rain / 0.5f);
        // snow: 750 m at 12 m/s, 330 at 18, 100 at 27, 45 at 33
        float eS = blowSrcSnow * 40f * clamp((u - 5f) / 5f) * (float) Math.exp(0.135 * (u - 12f)), eA = blowSrcSand * (1f - wet) * (float) Math.exp(0.3 * (u - 7f));
        float eD = blowSrcDust * (1f - wet) * (float) Math.exp(0.3 * (u - 9f));
        float depth = 40f + 8f * Math.max(0f, u - 5f);                       // m
        float hf = clamp(1f - (blowAgl - depth) / depth);
        float eB = (eS + eA + eD) / 30000f * hf * open;                             // 1/m
        if (eB < 1f / 40000f) eB = 0;
        float vb = eB > 0 ? 1f / eB : 1e9f;
        if (eB > 0) {
            float wsum = eS + eA + eD;
            blowR = (eS * 0.90f + eA * 0.86f + eD * 0.66f) / wsum;
            blowG = (eS * 0.91f + eA * 0.76f + eD * 0.56f) / wsum;
            blowB = (eS * 0.94f + eA * 0.58f + eD * 0.46f) / wsum;
        }
        float tv = Math.min(20000f, 1f / (1f / vf + 1f / vr + 1f / vs + 1f / vb));
        blowAmt += ((eB > 0 ? (1f / vb) / (1f / vf + 1f / vr + 1f / vs + 1f / vb) * clamp((12000f - tv) / 6000f) : 0f) - blowAmt) * k;
        // for the clouds: precipitation fills the column; fog and blowing stuff sit below a top
        double hb = dev.mcweather.link.WorldScale.h, kb = dev.mcweather.link.WorldScale.k;
        float deep = (vr < 1e8f ? 1f / vr : 0f) + (vs < 1e8f ? 1f / vs : 0f);
        float low = (in > 0 ? in / vis : 0f) + (eB > 0 ? eB : 0f);
        invVisDeep += ((float) (deep * FOG_MPB) * RainHaze.murk(hr + 4 * hs) - invVisDeep) * k * 0.4f;
        invVisLow += ((float) (low * hb) - invVisLow) * k;
        if (mc.level != null) {
            int gy0 = mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                    (int) Math.floor(c.x), (int) Math.floor(c.z));
            float ft = Float.isFinite(top) && in > 0 ? top : 0f;
            lowTopY = (float) (gy0 + Math.max(ft, eB > 0 ? depth * 2f : 0f) / kb);
        }
        // inside a cloud: cover (or condensate path) at the camera's column, between base and top, faded over 3
        // blocks
        double[] dr = ModelClouds.driftNow(s);
        double mx = c.x - dr[0], mz = c.z - dr[1];
        WeatherState.Grid gc = s.at(mx, mz);
        float ci = 0, above = 0, ovc = 0;
        if (gc != null) {
            float q = VolClouds.drawn(s, mx, mz), cv = q * nz(gc.sample("cover", mx, mz)), pth = q * nz(gc.sample("path", mx, mz));
            float bb = gc.sample("base", mx, mz), tt = gc.sample("top", mx, mz);
            float dens = clamp((Math.max(cv, pth / 0.3f) - 0.3f) / 0.4f);
            float fv = gc.sample("fogvis", mx, mz), ft = gc.sample("fogtop", mx, mz);
            boolean ground = Float.isFinite(fv) && Float.isFinite(ft) && ft > 0 && fv < 10f;
            if (Float.isFinite(tt) && Float.isFinite(bb)) tt = Math.max(bb + 3, tt);
            if (!ground && dens > 0 && Float.isFinite(bb) && Float.isFinite(tt))
                ci = dens * clamp((float) (c.y - bb) / 3f) * clamp((float) (tt - c.y) / 3f);
            // above the top of the cloud overhead the rain is below you: gone over 6 blocks above the top
            if (dens > 0 && Float.isFinite(tt)) above = clamp((float) (c.y - tt) / 6f);
            // cloud overhead (camera below its top): its share of the sky and its thickness
            if (Float.isFinite(tt) && c.y < tt) ovc = clamp((Math.max(cv, pth / 0.3f) - 0.2f) / 0.5f);
        }
        precipShow += ((1f - above) - precipShow) * 0.2f;
        float dimT = ovc * clamp((8000f - fogVis) / 6000f);
        sunDim += (dimT - sunDim) * k;
        if (sunDim < 0.005f) sunDim = 0;
        sunOcc += (sunPath(mc, s, c, dr) - sunOcc) * k;
        if (sunOcc < 0.005f) sunOcc = 0;
        cloudIn += (ci - cloudIn) * 0.2f;
        if (cloudIn < 0.005f) cloudIn = 0;
        float ul = uRaw * WindSounds.lee;
        float sky = mc.level != null ? clamp((mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, net.minecraft.core.BlockPos.containing(c)) - 8) / 7f) : 0f;
        float bz = Math.max(clamp((snow * show - 0.05f) / 0.45f) * clamp((ul - 28f) / 5f),
                clamp(blowSrcSnow / 0.5f) * hf * clamp((ul - 38f) / 5f)) * sky;
        blizz += (bz - blizz) * k;
        if (blizz < 0.005f) blizz = 0;
        blizzard = blizz; windLocal = ul;
        cloudIn = Math.max(cloudIn, blizz);
        if (!CloudSettings.whiteout) cloudIn = 0;
        if (devCloudIn >= 0) cloudIn = devCloudIn;
        in = clamp((12000f - tv) / 6000f);
        fogAmt += (in - fogAmt) * k;
        float bv = eS > 0 && eB > 0 ? (float) Math.min(20000, 30000 / (eS * hf * open + 1e-3) / dev.mcweather.link.WorldScale.h) : 20000f;   // blocks
        blowVis = (float) Math.exp(Math.log(blowVis) + (Math.log(bv) - Math.log(blowVis)) * k);
        fogVis = (float) Math.exp(Math.log(fogVis) + (Math.log(tv) - Math.log(fogVis)) * k);
    }

    /**
     * Optical depth toward the sun (the moon at night) over ~30 km of the model field: cloud between base and top,
     * rain and snow below it.
     */
    private static float sunPath(Minecraft mc, WeatherState.Snapshot s, Vec3 c, double[] dr) {
        if (mc.level == null) return 0f;
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        float deg = mc.gameRenderer.getMainCamera().attributeProbe()
                .getValue(net.minecraft.world.attribute.EnvironmentAttributes.SUN_ANGLE, pt);
        double a = Math.toRadians(deg), sx = -Math.sin(a), sy = Math.cos(a);
        if (sy < 0) { sx = -sx; sy = -sy; }
        double el = Math.max(Math.asin(Math.min(1.0, sy)), Math.toRadians(0.5));
        if (Math.abs(sx) < 1e-3) return 0f;
        double hx = Math.signum(sx);
        double hb = dev.mcweather.link.WorldScale.h, kb = dev.mcweather.link.WorldScale.k;
        double dsB = 30000.0 / hb / 48.0;                                   // blocks per step, 48 steps
        double rise = Math.tan(el) * hb / kb;                               // blocks up per block along
        double tau = 0;
        for (int i = 1; i <= 48 && tau < 6; i++) {
            double d = (i - 0.5) * dsB, x = c.x + hx * d, z = c.z, y = c.y + d * rise;
            double mx = x - dr[0], mz = z - dr[1];
            WeatherState.Grid gq = s.at(mx, mz);
            if (gq == null) break;
            float bb = gq.sample("base", mx, mz), tt = gq.sample("top", mx, mz);
            double segM = dsB * hb / Math.cos(el);
            if (Float.isFinite(bb) && Float.isFinite(tt)) {
                if (y > tt + 20) { if (y > tt + 2000 / kb) break; continue; }
                float q = VolClouds.drawn(s, mx, mz), cv = q * nz(gq.sample("cover", mx, mz)), pth = q * nz(gq.sample("path", mx, mz));
                float dens = clamp((Math.max(cv, pth / 0.3f) - 0.2f) / 0.5f);
                if (y >= bb) { tau += dens * segM / 150.0; continue; }      // in cloud: opaque within ~0.5 km
            } else if (y * kb > 20000) break;
            WeatherState.Grid gr = s.at(x, z);
            if (gr == null || CloudSettings.rainOff) continue;
            float q = VolClouds.drawn(s, x, z), rn = q * Math.max(0, nz(gr.sample("rain", x, z))), sn = q * Math.max(0, nz(gr.sample("snow", x, z)));
            if (rn > 0.05f) tau += segM * 3.0 * Math.pow(rn, 0.63) / 10000.0;
            if (sn > 0.02f) tau += segM * 3.0 * Math.pow(sn, 0.7) / 1200.0;
        }
        return (float) (1.0 - Math.exp(-tau));
    }

    /** Share of the ground around the camera (radius ~200 m) that can blow: snow, sand, dry bare soil. */
    private static void sampleGround(Minecraft mc, Vec3 c) {
        var lvl = mc.level;
        double kb = dev.mcweather.link.WorldScale.k;
        int n = 0; float sn = 0, sa = 0, du = 0;
        int cx = (int) Math.floor(c.x), cz = (int) Math.floor(c.z);
        for (int a = -2; a <= 2; a++)
            for (int b = -2; b <= 2; b++) {
                int x = cx + a * 6, z = cz + b * 6;
                int y = lvl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                var pos = new net.minecraft.core.BlockPos(x, y, z);
                var st = lvl.getBlockState(pos);
                n++;
                if (!st.getFluidState().isEmpty()) continue;
                var bl = st.getBlock();
                if (bl == net.minecraft.world.level.block.Blocks.SNOW || bl == net.minecraft.world.level.block.Blocks.SNOW_BLOCK
                        || bl == net.minecraft.world.level.block.Blocks.POWDER_SNOW) sn++;
                else if (st.is(net.minecraft.tags.BlockTags.SAND)) sa++;
                else if (bl == net.minecraft.world.level.block.Blocks.COARSE_DIRT || bl == net.minecraft.world.level.block.Blocks.GRAVEL
                        || st.is(net.minecraft.tags.BlockTags.TERRACOTTA)
                        || ((bl == net.minecraft.world.level.block.Blocks.DIRT || bl == net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
                            && !lvl.getBiome(pos).value().hasPrecipitation())) du += bl == net.minecraft.world.level.block.Blocks.GRASS_BLOCK ? 0.3f : 1f;
            }
        blowSrcSnow = sn / n; blowSrcSand = sa / n; blowSrcDust = du / n;
        int gy = lvl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, cx, cz);
        double feet = mc.player != null ? Math.min(c.y, mc.player.getY()) : c.y - 1.62;
        blowAgl = (float) (Math.max(0, feet - gy) * kb);
    }

    /**
     * Linear fog end (blocks) that matches the model visibility at half the given distance; blowing snow at half its
     * visibility if that is nearer.
     */
    public static float fogEnd(float renderDist) {
        float vb = (float) (fogVis / dev.mcweather.link.WorldScale.h);         // visibility in blocks
        float d = Math.max(16f, renderDist * 0.5f);
        if (VoxyFog.on) d = Math.max(d, vb * 0.5f);
        // fog, cloud on a mountain, rain and falling snow stay a haze reaching that far; only snow blown off the
        // ground closes in, to 24 blocks at the most
        return Math.min(linear(d, vb), Math.max(24f, linear(Math.min(d, blowVis * 0.5f), blowVis)));
    }
    private static float linear(float d, float vb) {
        float op = 1f - (float) Math.exp(-3.0 * d / vb);                     // opacity at d (5 % contrast at vis)
        return d / Math.max(op, 1e-4f);
    }

    /** Precipitation type for a column, from the model (NONE where it is dry). */
    public static Biome.Precipitation typeAt(double x, double z) {
        WeatherState.Snapshot s = snap();
        if (s == null) return Biome.Precipitation.NONE;
        WeatherState.Grid g = s.at(x, z);
        if (g == null) return Biome.Precipitation.NONE;
        var here = dev.mcweather.micro.Micro.at(g, x, z);
        float rain = Math.max(0, nz(here.rain)), snow = Math.max(0, nz(here.snow));
        if (rain + snow < 0.05f) return Biome.Precipitation.NONE;
        float t2 = here.t;
        if (t2 <= 0.5f) return Biome.Precipitation.SNOW;
        return snow > rain ? Biome.Precipitation.SNOW : Biome.Precipitation.RAIN;
    }

    static float nz(float v) { return Float.isFinite(v) ? v : 0f; }
    static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
    public static float lerp(float f, float a, float b) { return a + (b - a) * f; }
}
