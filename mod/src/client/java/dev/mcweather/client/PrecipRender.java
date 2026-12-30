package dev.mcweather.client;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.WeatherRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rain and snow drawn from the model state at the camera instead of vanilla's two textures: drizzle, rain, heavy
 * rain, torrential sheets, sleet, hail; fine dry snow, flakes, big wet aggregates, blizzard grains and drifting
 * veils. Each kind falls at its own speed (rain by drop size from the rate, snow 0.6-1.6 m/s), slants with the local
 * wind, gusts vary the slant column by column, heavy rain comes in moving curtains, and flakes sway. Same
 * camera-facing column quads as vanilla (one per block within the weather radius), drawn in several passes.
 */
public final class PrecipRender {
    private PrecipRender() {}

    static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.WEATHER_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/precip"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/precip"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/precip"))
            .withDepthWrite(false)
            .build();

    enum Tex {
        DRIZZLE("rain_drizzle"), LIGHT("rain_light"), HEAVY("rain_heavy"), SHEET("rain_sheet"), SLEET("sleet"), HAIL("hail"),
        FINE("snow_fine"), FLAKE("snow_flake"), BIG("snow_big"), BLIZZARD("snow_blizzard"), VEIL("snow_veil");
        final Identifier id;
        double phase;
        Tex(String n) { id = Identifier.fromNamespaceAndPath("arwenweather", "textures/environment/" + n + ".png"); }
    }

    private static final Map<Tex, RenderType> TYPES = new HashMap<>();

    private static RenderType type(Tex t) {
        return TYPES.computeIfAbsent(t, k -> RenderType.create("arwen_precip",
                RenderSetup.builder(PIPELINE).withTexture("Sampler0", k.id).setOutputTarget(OutputTarget.WEATHER_TARGET)
                        .useLightmap().createRenderSetup()));
    }

    /** One draw over a column list: texture, opacity, fall speed (m/s), slant limit, layer, sway (U amplitude, Hz). */
    record Pass(Tex tex, float alpha, float vfall, float cap, int layer, float swayA, float swayF) {}

    private static long lastNs;
    private static double time;
    static double camX, camZ;
    static int devLast;

    static float ss(float a, float b, float x) {
        float t = (x - a) / (b - a); t = t < 0 ? 0 : t > 1 ? 1 : t;
        return t * t * (3 - 2 * t);
    }

    /**
     * Rain fall speed (m/s): median drop of a Marshall-Palmer spectrum (D0 = 0.9 R^0.21 mm), Atlas terminal velocity
     * (a little faster: what the eye follows are the bigger drops).
     */
    static float rainFall(float r) {
        float d0 = 0.9f * (float) Math.pow(Math.max(r, 0.05f), 0.21);
        return Math.max(3f, Math.min(9.3f, 9.65f - 10.3f * (float) Math.exp(-0.84f * d0)));
    }

    static List<Pass> rainPasses(boolean drops) {
        float r = Math.max(ClientWeather.rainRate, 0.1f), th = ClientWeather.thunder;
        float sl = ss(0.1f, 0.45f, ClientWeather.snowFrac) * ss(4f, 0f, ClientWeather.t2c);
        float u = ClientWeather.windLocal;
        float cap = 1.2f + 2.3f * ss(15f, 35f, u);
        float vf = rainFall(r), keep = 1f - 0.6f * sl;
        List<Pass> p = new ArrayList<>();
        float wd = 1f - ss(0.4f, 2f, r);
        if (!drops && wd > 0.02f) p.add(new Pass(Tex.DRIZZLE, 0.8f * wd * keep * (0.45f + 0.55f * ss(0.05f, 0.5f, r)), 3.2f, cap, 0, 0, 0));
        float wl = ss(0.2f, 1f, r) * (1f - ss(5f, 15f, r));
        if (!drops && wl > 0.02f) p.add(new Pass(Tex.LIGHT, wl * keep * (0.5f + 0.4f * ss(0.5f, 5f, r)), vf, cap, 0, 0, 0));
        float wh = ss(3f, 10f, r);
        if (!drops && wh > 0.02f) {
            int n = 1 + (r > 12 ? 1 : 0) + (r > 35 ? 1 : 0);
            for (int i = 0; i < n; i++) p.add(new Pass(Tex.HEAVY, wh * keep * (i == 0 ? 0.6f : 0.4f), vf * (1f - 0.06f * i), cap, i, 0, 0));
        }
        float ws = Math.max(ss(20f, 70f, r), ss(12f, 28f, u) * ss(4f, 20f, r));
        if (!drops && ws > 0.02f) {
            p.add(new Pass(Tex.SHEET, 0.28f * ws, vf, cap, 0, 0, 0));
            if (ws > 0.5f) p.add(new Pass(Tex.SHEET, 0.18f * ws, vf * 0.93f, cap, 1, 0, 0));
        }
        if (sl > 0.02f) {
            p.add(new Pass(Tex.SLEET, 0.9f * sl, 4.5f, Math.min(cap, 2.5f), 0, 0, 0));
            if (r > 2) p.add(new Pass(Tex.SLEET, 0.7f * sl, 4.2f, Math.min(cap, 2.5f), 1, 0, 0));
        }
        // hail: from the shared hail source at the camera; denser with the fall rate, faster with bigger stones
        dev.mcweather.link.Hail.At h = dev.mcweather.link.Hail.at(ClientWeather.snap(), camX, camZ);
        if (h.any()) {
            float hl = ss(0.5f, 20f, h.rate()) * (0.5f + 0.5f * ss(4f, 10f, h.mm()));
            float hv = (float) Math.max(10, Math.min(30, dev.mcweather.link.Hail.vt(h.mm())));
            float hc = Math.min(cap, 1.5f + 0.5f * ss(15f, 35f, u));
            if (hl > 0.02f) p.add(new Pass(Tex.HAIL, 0.9f * hl, hv, hc, 0, 0, 0));
            if (h.rate() > 30f) p.add(new Pass(Tex.HAIL, 0.7f * ss(30f, 90f, h.rate()), hv * 0.9f, hc, 1, 0, 0));
        }
        return p;
    }

    static List<Pass> snowPasses() {
        float s = Math.max(ClientWeather.snowRate + (ClientWeather.t2c <= 0.5f ? ClientWeather.rainRate : 0f), 0.05f);
        float t = ClientWeather.t2c, u = ClientWeather.windLocal;
        float a = Math.max(0.3f, Math.min(1f, (float) Math.sqrt(s / 1.2f)));
        float bl = Math.max(ClientWeather.blizzard, ss(14f, 26f, u));
        float big = ss(-4f, -0.5f, t) * (1f - ss(6f, 12f, u));
        float fine = ss(6f, 14f, -t);
        float flake = Math.max(0f, 1f - big - fine);
        float keep = 1f - 0.7f * bl;
        int n = 1 + (s > 1.2f ? 1 : 0) + (s > 3f ? 1 : 0);
        float cap = 3f + 3f * bl;
        List<Pass> p = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            float li = i == 0 ? 1f : 0.75f;
            if (fine > 0.02f) p.add(new Pass(Tex.FINE, 0.95f * fine * keep * a * li, 0.6f + 0.05f * i, cap, i, 0.06f, 0.9f));
            if (flake > 0.02f) p.add(new Pass(Tex.FLAKE, 0.8f * flake * keep * a * li, 1.0f + 0.07f * i, cap, i, 0.10f, 0.6f));
            if (big > 0.02f) if (i < 2) p.add(new Pass(Tex.BIG, 0.9f * big * keep * a * li, 1.6f + 0.1f * i, cap, i, 0.18f, 0.35f));
        }
        if (bl > 0.02f) {
            for (int i = 0; i < 2 + (bl > 0.6f ? 1 : 0); i++)
                p.add(new Pass(Tex.BLIZZARD, 0.75f * bl * Math.max(a, 0.6f) * (i == 0 ? 1f : 0.7f), 1.0f + 0.1f * i, cap, i, 0, 0));
            p.add(new Pass(Tex.VEIL, 0.4f * bl, 0.8f, cap, 0, 0, 0));
        }
        return p;
    }

    /** Replaces WeatherEffectRenderer.render while the model drives the weather. */
    public static void render(MultiBufferSource buffers, Vec3 cam, WeatherRenderState st) {
        Minecraft mc = Minecraft.getInstance();
        long now = System.nanoTime();
        double dt = lastNs == 0 ? 0 : Math.min(0.1, (now - lastNs) / 1e9);
        lastNs = now;
        camX = cam.x; camZ = cam.z;
        if (mc.isPaused()) dt = 0;
        time += dt;
        float wx = ClientWeather.windX, wz = ClientWeather.windZ;
        float wm = (float) Math.hypot(wx, wz);
        float ul = ClientWeather.windLocal;
        if (wm > 0.1f) { wx *= ul / wm; wz *= ul / wm; } else { wx = wz = 0; }
        float g = ClientWeather.gust;
        float gv = Float.isFinite(g) ? Math.min(0.6f, Math.max(0f, (g - wm) / Math.max(wm, 3f)) * 0.8f) : 0.25f * ss(6f, 14f, ul);
        float r = ClientWeather.rainRate;
        float curtain = Math.min(0.6f, 0.25f * ss(5f, 20f, r) + 0.4f * ss(12f, 28f, ul) * ss(3f, 15f, r));
        float snowCurtain = 0.35f * Math.max(ClientWeather.blizzard, ss(10f, 24f, ul));
        int n = 0;
        float show = CloudSettings.precipEffect ? ClientWeather.precipShow * ClientWeather.seen : 0f;
        if (!CloudSettings.precipEffect) { devLast = 0; return; }
        // single drops in the air; the texture columns stay for sleet, hail and snow, and for rain where the drops do
        // not work
        boolean drops = RainDrops.draw(cam, wx, wz, gv, st.rainColumns.isEmpty() ? 0f : r * (1f - 0.6f * ss(0.1f, 0.45f, ClientWeather.snowFrac)), show, dt);
        if (show < 0.01f) { devLast = 0; return; }
        hmFrame++; hmLevel = mc.level; hmX = (int) Math.floor(cam.x); hmZ = (int) Math.floor(cam.z);
        if (!st.rainColumns.isEmpty())
            for (Pass p : rainPasses(drops)) { draw(buffers, st.rainColumns, cam, st.radius, fade(p, show), wx, wz, gv, curtain, 1.0f, 0.45f, dt); n++; }
        if (!st.snowColumns.isEmpty())
            for (Pass p : snowPasses()) { draw(buffers, st.snowColumns, cam, st.radius, fade(p, show), wx, wz, gv, snowCurtain, 0.9f, 0.2f, dt); n++; }
        devLast = n;
    }

    private static Pass fade(Pass p, float f) {
        return f >= 0.999f ? p : new Pass(p.tex(), p.alpha() * f, p.vfall(), p.cap(), p.layer(), p.swayA(), p.swayF());
    }

    private static final int HR = 96, HS = 2 * HR + 1;
    private static final int[] HM = new int[HS * HS], HMF = new int[HS * HS];
    private static int hmFrame = 1, hmX, hmZ;
    private static net.minecraft.client.multiplayer.ClientLevel hmLevel;

    private static int roof(int x, int z) {
        int i = x - hmX + HR, k = z - hmZ + HR;
        if (i < 0 || k < 0 || i >= HS || k >= HS || hmLevel == null) return Integer.MIN_VALUE;
        int a = i * HS + k;
        if (HMF[a] != hmFrame) { HMF[a] = hmFrame; HM[a] = hmLevel.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z); }
        return HM[a];
    }

    /**
     * Lowest height a path reaches from above before a block is in its way: it runs through (ox, oz) at the eye's
     * height camY and (cx, cz) blocks sideways per block of height.
     */
    static float clip(java.util.function.IntBinaryOperator roof, double ox, double oz, float bottom, float top, double camY, float cx, float cz) {
        double y = top, x = ox + cx * (top - camY), z = oz + cz * (top - camY);
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z), dx = cx > 0 ? -1 : 1, dz = cz > 0 ? -1 : 1;
        double ex = Math.abs(cx) < 1e-6 ? 1e9 : 1 / Math.abs(cx), ez = Math.abs(cz) < 1e-6 ? 1e9 : 1 / Math.abs(cz);
        double nx = Math.abs(cx) < 1e-6 ? -1e9 : y - (dx < 0 ? x - bx : bx + 1 - x) * ex, nz = Math.abs(cz) < 1e-6 ? -1e9 : y - (dz < 0 ? z - bz : bz + 1 - z) * ez;
        for (int n = 0; n < 1000; n++) {
            double out = Math.max(nx, nz); int h = roof.applyAsInt(bx, bz);
            if (h >= y) return (float) Math.max(bottom, y);
            if (h > out) return Math.max(bottom, h);
            if (out <= bottom) return bottom;
            y = out;
            if (nx >= nz) { bx += dx; nx -= ex; } else { bz += dz; nz -= ez; }
        }
        return bottom;
    }
    private static final java.util.function.IntBinaryOperator ROOF = PrecipRender::roof;

    /**
     * clip() for the column at (x,z), half a block wide to both sides (px, pz). Its edges count too when the eye is
     * under a roof: they would show inside.
     */
    private static float clipBottom(int x, int z, float bottom, float top, double camY, float cx, float cz, float px, float pz, boolean in) {
        if (cx * cx + cz * cz < 1e-4f) return bottom;          // vertical: vanilla's own column bottom is right
        float b = clip(ROOF, x + 0.5, z + 0.5, bottom, top, camY, cx, cz);
        if (!in || b >= top) return b;
        b = Math.max(b, clip(ROOF, x + 0.5 + px, z + 0.5 + pz, bottom, top, camY, cx, cz));
        return Math.max(b, clip(ROOF, x + 0.5 - px, z + 0.5 - pz, bottom, top, camY, cx, cz));
    }

    private static int hash(int x, int z, int s) {
        int h = x * 374761393 + z * 668265263 + s * 1442695041;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private static float rnd(int x, int z, int s) { return (hash(x, z, s) & 0xFFFFFF) / (float) 0x1000000; }

    /** Smooth value noise, ~1 per cell. */
    private static float noise(double x, double z, int s) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        float fx = (float) (x - ix), fz = (float) (z - iz);
        fx = fx * fx * (3 - 2 * fx); fz = fz * fz * (3 - 2 * fz);
        float a = rnd(ix, iz, s), b = rnd(ix + 1, iz, s), c = rnd(ix, iz + 1, s), d = rnd(ix + 1, iz + 1, s);
        return a + (b - a) * fx + (c - a) * fz + (a - b - c + d) * fx * fz;
    }

    private static void draw(MultiBufferSource buffers, List<WeatherEffectRenderer.ColumnInstance> cols, Vec3 cam, int radius,
                             Pass p, float wx, float wz, float gv, float curtain, float near, float far, double dt) {
        if (p.alpha < 0.01f) return;
        if (p.tex == Tex.BIG) { near = 1f; far = 0.04f; } else if (p.tex == Tex.FLAKE) far = Math.min(far, 0.12f);
        Tex tex = p.tex;
        if (p.layer == 0) tex.phase = (tex.phase + dt * p.vfall * 0.25) % 8.0;
        VertexConsumer vc = buffers.getBuffer(type(tex));
        float r2 = radius * radius;
        float sx = wx / p.vfall, sz = wz / p.vfall;
        float sm = (float) Math.hypot(sx, sz);
        if (sm > p.cap) { sx *= p.cap / sm; sz *= p.cap / sm; }
        // features drift with the wind: curtains and gust patches over ~12 blocks, moving at the wind speed
        double ax = -wx * time, az = -wz * time;
        int salt = tex.ordinal() * 31 + p.layer * 7;
        boolean in = roof(hmX, hmZ) > cam.y;
        for (WeatherEffectRenderer.ColumnInstance c : cols) {
            float j = (float) (c.x() + 0.5 - cam.x), k = (float) (c.z() + 0.5 - cam.z);
            float l = j * j + k * k;
            // hail pellets on the nearest columns would be magnified into big squares: the stone particles cover
            // there
            if (tex == Tex.HAIL && l < 6.25f) continue;
            float al = (near + (far - near) * (float) Math.sqrt(Math.min(l / r2, 1f))) * p.alpha;
            if (curtain > 0) al *= 1f + curtain * (2f * noise((c.x() + ax) / 12.0, (c.z() + az) / 12.0, 911) - 1f);
            if (al < 0.004f) continue;
            float gf = 1f + gv * (2f * noise((c.x() + ax) / 8.0, (c.z() + az) / 8.0, 577 + p.layer) - 1f);
            // higher up a drop is further upwind; slant per block of height relative to the eye
            float cx = -sx * gf, cz = -sz * gf;
            int h = hash(c.x(), c.z(), salt);
            float mult = (6 + ((h >>> 8) % 5 + 5) % 5) / 8f;
            float v0 = (float) -(tex.phase * mult) - rnd(c.x(), c.z(), salt + 1) - 0.37f * p.layer;
            float u0 = rnd(c.x(), c.z(), salt + 2) + 0.5f * p.layer;
            if (p.swayA > 0) u0 += p.swayA * (float) Math.sin(2 * Math.PI * (p.swayF * time + rnd(c.x(), c.z(), salt + 3)));
            float len = (float) Math.sqrt(l);
            float px, pz;
            if (len < 1e-3f) { px = 0.5f; pz = 0; } else { px = -k / len * 0.5f; pz = j / len * 0.5f; }
            float bot = clipBottom(c.x(), c.z(), c.bottomY(), c.topY(), cam.y, cx, cz, px, pz, in);
            if (bot >= c.topY() - 0.05f) continue;
            float t = (float) (c.topY() - cam.y), b = (float) (bot - cam.y);
            float vt = c.bottomY() * 0.25f + v0, vb = (c.topY() + c.bottomY() - bot) * 0.25f + v0;
            int col = ARGB.white(Math.min(al, 1f));
            int light = c.lightCoords();
            vc.addVertex(j - px + cx * t, t, k - pz + cz * t).setUv(u0, vt).setColor(col).setLight(light);
            vc.addVertex(j + px + cx * t, t, k + pz + cz * t).setUv(u0 + 1, vt).setColor(col).setLight(light);
            vc.addVertex(j + px + cx * b, b, k + pz + cz * b).setUv(u0 + 1, vb).setColor(col).setLight(light);
            vc.addVertex(j - px + cx * b, b, k - pz + cz * b).setUv(u0, vb).setColor(col).setLight(light);
        }
    }
}
