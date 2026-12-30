package dev.mcweather.client;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.mcweather.ArwenWeather;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;

import java.util.OptionalInt;

/**
 * The overworld's clear sky from a small atmosphere model (Rayleigh + Mie single scattering with ozone, a multiple
 * scattering term, a twilight cut), drawn per pixel in place of vanilla's flat sky disc and sunset fan. The horizon
 * fog colour comes from the same model at the look direction, so terrain fog matches the sky. The model is ported 1:1
 * to sky_atmo.fsh; this side computes the exposure (from the zenith) and the fog colour.
 */
public final class SkyAtmo {
    private SkyAtmo() {}

    static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.FOG_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/sky_atmo"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/sky_atmo"))
            .withUniform("SkyAtmo", UniformType.UNIFORM_BUFFER)
            .withDepthWrite(false)
            .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    static final int UBO_SIZE = new Std140SizeCalculator().putMat4f().putVec4().putVec4().putVec4().get();
    private static MappableRingBuffer ubo;
    private static Boolean valid;
    private static final boolean DEV = System.getProperty("arwen.devShots") != null;
    private static double lastLog = 1e9;

    // Model
    private static final double RE = 6360e3, RA = 6420e3, HR = 8000, HM = 1200, BM = 12e-6, G = 0.8;
    private static final double[] BR = {5.8e-6, 13.5e-6, 33.1e-6}, BO = {2.0e-6, 2.2e-6, 0.085e-6};

    private static double oz(double h) { return Math.max(0, 1 - Math.abs(h - 25e3) / 15e3); }

    private static double raySphere(double ox, double oy, double oz, double dx, double dy, double dz, double r) {
        double b = ox * dx + oy * dy + oz * dz, c = ox * ox + oy * oy + oz * oz - r * r;
        return -b + Math.sqrt(Math.max(b * b - c, 0));
    }

    static double[] single(double[] d, double[] s) {
        double oy = RE + 2;
        double L = Math.min(raySphere(0, oy, 0, d[0], d[1], d[2], RA), 300e3), ds = L / 12;
        double mu = d[0] * s[0] + d[1] * s[1] + d[2] * s[2];
        double[] odv = new double[3], sumR = new double[3], sumM = new double[3];
        for (int i = 0; i < 12; i++) {
            double t = (i + 0.5) * ds;
            double px = d[0] * t, py = oy + d[1] * t, pz = d[2] * t;
            double r = Math.sqrt(px * px + py * py + pz * pz), h = r - RE;
            double hr = Math.exp(-h / HR) * ds, hm = Math.exp(-h / HM) * ds;
            for (int c = 0; c < 3; c++) odv[c] += BR[c] * hr + BO[c] * oz(h) * ds + 1.1 * BM * hm;
            double cosz = (px * s[0] + py * s[1] + pz * s[2]) / r;
            if (cosz <= -Math.sqrt(Math.max(1 - (RE / r) * (RE / r), 0))) continue;
            double Ll = raySphere(px, py, pz, s[0], s[1], s[2], RA), dl = Ll / 8;
            double[] ods = new double[3];
            for (int j = 0; j < 8; j++) {
                double u = (j + 0.5) * dl;
                double qx = px + s[0] * u, qy = py + s[1] * u, qz = pz + s[2] * u;
                double hl = Math.sqrt(qx * qx + qy * qy + qz * qz) - RE;
                for (int c = 0; c < 3; c++) ods[c] += (BR[c] * Math.exp(-hl / HR) + BO[c] * oz(hl) + 1.1 * BM * Math.exp(-hl / HM)) * dl;
            }
            for (int c = 0; c < 3; c++) {
                double att = Math.exp(-(odv[c] + ods[c]));
                sumR[c] += att * hr;
                sumM[c] += att * hm;
            }
        }
        double pr = 3 / (16 * Math.PI) * (1 + mu * mu), g2 = G * G;
        double pm = 3 / (8 * Math.PI) * (1 - g2) * (1 + mu * mu) / ((2 + g2) * Math.pow(1 + g2 - 2 * G * mu, 1.5));
        double[] out = new double[3];
        for (int c = 0; c < 3; c++) out[c] = 20 * (sumR[c] * BR[c] * pr + sumM[c] * BM * pm);
        return out;
    }

    static double[] full(double[] d, double[] s, double sel) {
        double[] ss = single(d, s);
        double dy = Math.max(d[1], 0);
        double tw = Math.min(1, Math.max(0, -sel / 3)) * Math.sqrt(dy);
        double[] cut = {0.55, 0.3, 0}, msc = {0.22, 0.45, 1.0};
        double k = sel >= 0 ? 0.010 * Math.exp(Math.min(sel, 4) / 2.6) : 0.010 * Math.exp(sel / 4.2);
        double shape = 0.55 + 0.45 * Math.exp(-3 * dy);
        for (int c = 0; c < 3; c++) ss[c] = ss[c] * (1 - tw * cut[c]) + (k + 0.00004) * msc[c] * shape;
        // by day multiple scattering whitens the low sky (single scattering alone leaves it greenish)
        double t = Math.min(1, Math.max(0, (sel - 1) / 14)), hz = Math.exp(-dy / 0.15) * t * t * (3 - 2 * t) * 0.7;
        double y = lum(ss), ty = lum(HAZE);
        for (int c = 0; c < 3; c++) ss[c] = ss[c] * (1 - hz) + HAZE[c] / ty * y * hz;
        return ss;
    }

    private static final double[] HAZE = {0.80, 0.90, 1.06};

    static double lum(double[] c) { return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]; }

    static double exposure(double[] s, double sel) {
        // metered with the sun at most 45 deg up: a sun near the zenith would meter its own glow and dim the whole
        // sky
        double m = Math.min(sel, 45), mr = Math.toRadians(m), sl = Math.hypot(s[0], s[2]);
        double[] sm = sel <= 45 ? s : new double[]{(sl > 1e-6 ? s[0] / sl : -1) * Math.cos(mr), Math.sin(mr), (sl > 1e-6 ? s[2] / sl : 0) * Math.cos(mr)};
        double lz = Math.max(lum(full(new double[]{0, 1, 0}, sm, m)), 1e-9);
        return 3 * Math.min(10, Math.pow(0.21 / lz, 0.6));
    }

    static double[] tone(double[] L, double ex) {
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) c[i] = L[i] * ex;
        double y = Math.max(lum(c), 1e-9), f = (1 - Math.exp(-y)) / y;
        double m = 0;
        for (int i = 0; i < 3; i++) { c[i] *= f; m = Math.max(m, c[i]); }
        for (int i = 0; i < 3; i++) {
            if (m > 1) c[i] = c[i] / m + (1 - 1 / m) * 0.6;
            c[i] = Math.pow(Math.min(1, Math.max(0, c[i])), 1 / 2.2);
        }
        return c;
    }

    /** Sun direction {x, y, z} and elevation (deg) for vanilla's sun angle (deg). */
    static double[] sun(float sunDeg) {
        double a = Math.toRadians(sunDeg);
        double sx = -Math.sin(a), sy = Math.cos(a);
        return new double[]{sx, sy, 0, Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, sy))))};
    }

    // Hooks
    private static long cacheKey = Long.MIN_VALUE;
    private static double cacheEx;

    private static double exposureCached(double[] s, double sel) {
        long k = Math.round(sel * 200);                    // 0.005 deg steps: the zenith march is cheap but not free
        if (k != cacheKey) { cacheKey = k; cacheEx = exposure(s, sel); }
        return cacheEx;
    }

    /** Whether the model sky replaces vanilla's here. */
    public static boolean on(ClientLevel level) {
        return CloudSettings.realSky && level != null && level.dimension() == Level.OVERWORLD && !Boolean.FALSE.equals(valid);
    }

    /** Fog colour (ARGB) of the model's horizon at the look azimuth, weather-darkened; replaces vanilla's base fog. */
    public static int fogColor(Camera camera, float pt, ClientLevel level, int vanilla) {
        float sunDeg = camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, pt);
        double[] s4 = sun(sunDeg), s = {s4[0], s4[1], s4[2]};
        double ex = exposureCached(s, s4[3]);
        double yaw = Math.toRadians(camera.yRot());
        double e = Math.asin(0.03);
        double[] d = {-Math.sin(yaw) * Math.cos(e), Math.sin(e), Math.cos(yaw) * Math.cos(e)};
        return weather(tone(full(d, s, s4[3]), ex), level, pt, vanilla);
    }

    /** Sky light for the cloud ambient (ARGB): the model's sky half-way up, beside the sun, weather-darkened. */
    public static int ambient(Camera camera, float pt, ClientLevel level, int vanilla) {
        float sunDeg = camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, pt);
        double[] s4 = sun(sunDeg), s = {s4[0], s4[1], s4[2]};
        double ex = exposureCached(s, s4[3]);
        double[] a = tone(full(new double[]{0, 1, 0}, s, s4[3]), ex);
        double[] b = tone(full(new double[]{0, 0.5, 0.866}, s, s4[3]), ex);
        for (int i = 0; i < 3; i++) a[i] = 0.5 * (a[i] + b[i]);
        return weather(a, level, pt, vanilla);
    }

    private static int weather(double[] c, ClientLevel level, float pt, int vanilla) {
        double rain = level.getRainLevel(pt), thunder = level.getThunderLevel(pt);
        double l = lum(c);
        double[] wk = {1 - 0.5 * rain, 1 - 0.5 * rain, 1 - 0.4 * rain};
        int[] o = new int[3];
        for (int i = 0; i < 3; i++) {
            double v = (c[i] + (l - c[i]) * 0.6 * rain) * wk[i] * (1 - 0.5 * thunder);
            o[i] = (int) Math.round(Math.max(0, Math.min(1, v)) * 255);
        }
        return ARGB.color(ARGB.alpha(vanilla), o[0], o[1], o[2]);
    }

    private static volatile float clear;
    private static volatile long clearAt;

    /**
     * Open-air fog this frame (from the fog colour hook): 1 clear air, 0 fog/rain/cloud greys the fog. Not called in
     * water, lava or powder snow, so the sky then fogs to their colour.
     */
    public static void clearAir(float w) { clear = w; clearAt = System.nanoTime(); }

    /** Draws the sky (replacing the sky disc); false if the pipeline is unavailable (vanilla draws instead). */
    public static boolean draw() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (!on(level)) return false;
        GpuDevice dev = RenderSystem.getDevice();
        if (valid == null) {
            try { valid = dev.precompilePipeline(PIPELINE).isValid(); }
            catch (Throwable t) { valid = false; ArwenWeather.LOG.warn("sky pipeline", t); }
            ArwenWeather.LOG.info(valid ? "model sky on" : "model sky unavailable, using vanilla sky");
            if (!valid) return false;
        }
        if (ubo == null) ubo = new MappableRingBuffer(() -> "arwen sky", 130, UBO_SIZE);
        Camera camera = mc.gameRenderer.getMainCamera();
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        float sunDeg = camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, pt);
        double[] s4 = sun(sunDeg);
        double ex = exposureCached(new double[]{s4[0], s4[1], s4[2]}, s4[3]);
        if (DEV && Math.abs(s4[3] - lastLog) > 0.5) { lastLog = s4[3]; ArwenWeather.LOG.info("sky: sun angle {} elevation {} exposure {} rain {}", sunDeg, s4[3], ex, level.getRainLevel(pt)); }
        Matrix4f inv = new Matrix4f(VolClouds.PROJ).mul(VolClouds.VIEW).invert();
        CommandEncoder enc = dev.createCommandEncoder();
        try (GpuBuffer.MappedView mv = enc.mapBuffer(ubo.currentBuffer(), false, true)) {
            Std140Builder.intoBuffer(mv.data())
                    .putMat4f(inv)
                    .putVec4((float) s4[0], (float) s4[1], (float) s4[2], (float) s4[3])
                    .putVec4((float) ex, level.getRainLevel(pt), level.getThunderLevel(pt),
                            System.nanoTime() - clearAt < 200_000_000L ? clear : 0f)
                    .putVec4(ClientWeather.active ? ClientWeather.sunDim : 0f, ClientWeather.active ? ClientWeather.sunOcc : 0f, 0f, 0f);
        }
        try (RenderPass p = enc.createRenderPass(() -> "ArWen sky", mc.getMainRenderTarget().getColorTextureView(), OptionalInt.empty())) {
            p.setPipeline(PIPELINE);
            RenderSystem.bindDefaultUniforms(p);
            p.setUniform("SkyAtmo", ubo.currentBuffer());
            p.draw(0, 3);
        }
        ubo.rotate();
        return true;
    }
}
