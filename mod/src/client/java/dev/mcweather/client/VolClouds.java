package dev.mcweather.client;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.mcweather.ArwenWeather;
import dev.mcweather.link.WeatherState;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Volumetric clouds: a full-screen ray march through the model's cloud layer. The model gives, per column, cloud base
 * and top, cover fraction and condensate path (on its 200/600 m grid); those are baked into a field texture around
 * the camera. Shapes below the model grid (towers, cauliflower edges, wisps) are synthesized from tiling noise,
 * constrained so the cloudy fraction tracks the model cover and the optical depth tracks the model path (tau ~ 150 x
 * path). Lighting: Beer-Lambert sun march, multi-scatter octaves, two-lobe phase, sky ambient.
 */
public final class VolClouds {
    private VolClouds() {}

    public static final Matrix4f VIEW = new Matrix4f(), PROJ = new Matrix4f();
    static final String MODE = System.getProperty("arwen.clouds", "vol");

    static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.FOG_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds_vol"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withSampler("FieldA").withSampler("FieldB").withSampler("FieldA0").withSampler("FieldB0").withSampler("Noise").withSampler("SceneDepth").withSampler("FarDist").withSampler("Vol").withSampler("Vol0").withSampler("Puff").withSampler("FieldC").withSampler("Warp")
            .withUniform("CloudVol", UniformType.UNIFORM_BUFFER)
            .withBlend(BlendFunction.TRANSLUCENT)
            .withDepthWrite(false)
            .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    /** Upscale of the reduced-resolution cloud pass (premultiplied colour, depth-aware) onto the clouds target. */
    static final RenderPipeline UPSCALE = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds_up"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_up"))
            .withSampler("Low").withSampler("SceneDepth").withSampler("FarDist")
            .withBlend(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA)
            .withDepthWrite(false)
            .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    static final RenderPipeline PIPELINE_Q = RenderPipeline.builder(RenderPipelines.FOG_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds_vol_q"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withShaderDefine("REPROJ")
            .withSampler("FieldA").withSampler("FieldB").withSampler("FieldA0").withSampler("FieldB0").withSampler("Noise").withSampler("SceneDepth").withSampler("FarDist").withSampler("Vol").withSampler("Vol0").withSampler("Puff").withSampler("FieldC").withSampler("Warp")
            .withUniform("CloudVol", UniformType.UNIFORM_BUFFER)
            .withBlend(BlendFunction.TRANSLUCENT)
            .withDepthWrite(true)
            .withDepthTestFunction(DepthTestFunction.LEQUAL_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    static final RenderPipeline RESOLVE = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds_rp"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_rp"))
            .withSampler("Quarter").withSampler("QDepth").withSampler("Hist").withSampler("SceneDepth")
            .withUniform("CloudRp", UniformType.UNIFORM_BUFFER)
            .withoutBlend()
            .withDepthWrite(false)
            .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    static final RenderPipeline[] MIX = {mixPipe("MIX_V"), mixPipe("MIX_A"), mixPipe("MIX_B")};
    private static RenderPipeline mixPipe(String what) {
        return RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds_" + what.toLowerCase(java.util.Locale.ROOT)))
                .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_mix"))
                .withShaderDefine(what)
                .withSampler("CurA").withSampler("CurB").withSampler("CurV").withSampler("OldA").withSampler("OldB").withSampler("OldV")
                .withUniform("CloudMix", UniformType.UNIFORM_BUFFER)
                .withoutBlend()
                .withDepthWrite(false)
                .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
                .withCull(false)
                .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
                .build();
    }
    private static final GpuTexture[] texM = new GpuTexture[3];
    private static final GpuTextureView[] viewM = new GpuTextureView[3];
    private static MappableRingBuffer uboMix;
    private static int mixStep = -1;
    static final int RP_SIZE = new Std140SizeCalculator().putMat4f().putMat4f().putVec4().putVec4().putVec4().get();
    private static GpuTexture texLow;
    private static GpuTextureView viewLow;
    private static GpuTexture texQ, texQD;
    private static GpuTextureView viewQ, viewQD;
    private static final GpuTexture[] texH = new GpuTexture[2];
    private static final GpuTextureView[] viewH = new GpuTextureView[2];
    private static MappableRingBuffer uboRp;
    private static int hCur, phase, rpDist, rpLevels;
    private static boolean histOk;
    private static long rpLast;
    private static final Matrix4f prevVP = new Matrix4f();
    private static double pcx, pcy, pcz, pax, paz;
    private static final float[][] OFFS = {{0, 0}, {1, 1}, {1, 0}, {0, 1}};

    /** Field texture: TEX x TEX texels of TEXEL blocks centred on the camera. */
    static final int TEX = 512, TEXEL = 8, NOISE = 128;
    /**
     * Nested field levels: level k has texels of TEXEL * 2^k blocks around the same centre (4096 * 2^k blocks
     * across), so near clouds keep 8-block detail at any reach. Packed as quadrants (k & 1, k >> 1) of 2x2 atlases.
     */
    static final int LMAX = 4;
    static volatile float H_SCALE = 5f;
    static float hScaleFor(double k) { return (float) Math.ceil(16000.0 / (255.0 * Math.max(k, 0.1))); }
    static final int UBO_SIZE = new Std140SizeCalculator().putMat4f()
            .putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().get();
    /**
     * Cloud volume: VTEX x VTEX texels of VTEXEL blocks (same footprint as the field), slices packed 4 per RGBA texel
     * into a VT x VT atlas of tiles (tile t holds slices 4t..4t+3).
     */
    static final int VTEX = 256, VT = 4, VMAX = 4 * VT * VT, VEMPTY = 6;

    record Field(ByteBuffer a, ByteBuffer b, ByteBuffer c, ByteBuffer v, WeatherState.Vol vp, double texel, double x0, double z0, double hOff,
                 float ymin, float ymax, WeatherState.Snapshot snap, boolean any, boolean fog, float fogTop, int levels, Field[] up,
                 double[] at) {}

    /** Levels (1-4) needed for a cloud reach in blocks, with room past it (3.2x) for the far pass. */
    static int levelsFor(int dist) {
        int l = 1;
        while (l < LMAX && TEX * TEXEL / 2 * (1 << (l - 1)) < dist * 3.2) l++;
        return l;
    }

    /** Level 0 plus the coarser levels as one field. */
    private static Field nest(Field f0, Field[] up, double[] at) {
        float ymin = Float.POSITIVE_INFINITY, ymax = Float.NEGATIVE_INFINITY; boolean any = false;
        for (int k = 0; k <= up.length; k++) {
            Field u = k == 0 ? f0 : up[k - 1];
            if (u.any) { ymin = Math.min(ymin, u.ymin); ymax = Math.max(ymax, u.ymax); any = true; }
        }
        if (!any) { ymin = f0.ymin; ymax = f0.ymax; }
        WeatherState.Vol vp = f0.vp;
        for (Field u : up) if (vp == null) vp = u.vp;
        return new Field(f0.a, f0.b, f0.c, f0.v, vp, f0.texel, f0.x0, f0.z0, f0.hOff, ymin, ymax, f0.snap, any, f0.fog, f0.fogTop, up.length + 1, up, at);
    }

    private static ByteBuffer zeroV;   // clears a level's volume quadrant when that level has none

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-volclouds"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t;
    });
    private static final AtomicReference<Field> ready = new AtomicReference<>();
    private static volatile boolean building;
    private static long lastBuild;
    private static Field field, prev;
    private static final GpuTexture[] texA = new GpuTexture[2], texB = new GpuTexture[2];
    private static final GpuTextureView[] viewA = new GpuTextureView[2], viewB = new GpuTextureView[2];
    private static final GpuTexture[] texV = new GpuTexture[2], texC = new GpuTexture[2];
    private static final GpuTextureView[] viewC = new GpuTextureView[2];
    private static final GpuTextureView[] viewV = new GpuTextureView[2];
    private static GpuTexture texN;
    private static GpuTextureView viewN;
    private static GpuTexture texP;
    private static GpuTextureView viewP;
    private static GpuTexture texW;
    private static GpuTextureView viewW;
    private static Field pend;
    private static int pendK;
    private static final java.util.concurrent.ConcurrentLinkedQueue<ByteBuffer> POOL = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static ByteBuffer take(int cap) {
        for (var it = POOL.iterator(); it.hasNext(); ) {
            ByteBuffer b = it.next();
            if (b.capacity() == cap && POOL.remove(b)) { b.clear(); org.lwjgl.system.MemoryUtil.memSet(b, 0); return b; }
        }
        return ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
    }
    private static void give(ByteBuffer b) { if (b != null && POOL.size() < 24) POOL.add(b); }
    private static int slot;
    private static long fadeStart;
    private static double fAx, fAz, pAx, pAz;
    private static double bAx, bAz;
    private static long builtAt;
    private static double fadeNs = 3.0e9, gapNs = 4.0e9;
    private static MappableRingBuffer ubo;
    private static Boolean valid;
    private static boolean mixOk;
    static boolean devNoMix;
    private static int frame;

    private static float fadeT(long now) { return (float) Math.min(1.0, (now - fadeStart) / fadeNs); }

    /** True when the volumetric pass handled the clouds this frame (false: caller falls back to the mesh). */
    static boolean render(WeatherState.Snapshot s, int color, Vec3 cam, double ax, double az) {
        if (!"vol".equals(MODE)) return false;
        boolean histWas = histOk;
        histOk = false;
        if (DevShots.ON) DevShots.frame(Minecraft.getInstance());
        if (devFreeze) { if (devFz == null) devFz = new double[]{ax, az}; ax = devFz[0]; az = devFz[1]; } else devFz = null;
        GpuDevice dev = RenderSystem.getDevice();
        if (valid == null) {
            try { valid = dev.precompilePipeline(PIPELINE).isValid() && dev.precompilePipeline(UPSCALE).isValid()
                    && dev.precompilePipeline(PIPELINE_Q).isValid() && dev.precompilePipeline(RESOLVE).isValid(); }
            catch (Throwable t) { valid = false; ArwenWeather.LOG.warn("volumetric clouds pipeline", t); }
            try { mixOk = dev.precompilePipeline(MIX[0]).isValid() && dev.precompilePipeline(MIX[1]).isValid() && dev.precompilePipeline(MIX[2]).isValid(); }
            catch (Throwable t) { mixOk = false; }
            if (!mixOk) ArwenWeather.LOG.warn("cloud field blend pass unavailable: the march blends the fields itself (slower)");
            if (!valid) ArwenWeather.LOG.warn("volumetric clouds unavailable, using mesh clouds");
            else ArwenWeather.LOG.info("volumetric clouds on");
        }
        if (!valid) return false;
        CommandEncoder enc = dev.createCommandEncoder();
        if (texN == null) init(dev, enc);

        long now = System.nanoTime();
        boolean off = field != null && (Math.abs(cam.x - (field.x0 + ax - fAx + TEX * TEXEL / 2.0)) > 700 || Math.abs(cam.z - (field.z0 + az - fAz + TEX * TEXEL / 2.0)) > 700);
        if (pend == null && (prev == null || off) && (pend = ready.getAndSet(null)) != null) pendK = 0;
        Field f = null;
        if (pend != null) {
            int ns = field == null ? slot : 1 - slot;
            prev = null;
            do {
                Field l = pendK == 0 ? pend : pend.up[pendK - 1];
                if (pendK == 0) enc.writeToTexture(texC[ns], pend.c, NativeImage.Format.RGBA, 0, 0, 0, 0, TEX, TEX);
                int qx = pendK & 1, qy = pendK >> 1, A = VTEX * VT;
                enc.writeToTexture(texA[ns], l.a, NativeImage.Format.RGBA, 0, 0, qx * TEX, qy * TEX, TEX, TEX);
                enc.writeToTexture(texB[ns], l.b, NativeImage.Format.RGBA, 0, 0, qx * TEX, qy * TEX, TEX, TEX);
                if (pend.vp != null) {
                    if (l.v == null && zeroV == null) zeroV = ByteBuffer.allocateDirect(A * A * 4).order(ByteOrder.nativeOrder());
                    enc.writeToTexture(texV[ns], l.v != null ? l.v : zeroV, NativeImage.Format.RGBA, 0, 0, qx * A, qy * A, A, A);
                }
                give(l.a); give(l.b); give(l.c); give(l.v);
            } while (++pendK < pend.levels && field == null);
            if (pendK >= pend.levels) { f = pend; pend = null; }
        }
        if (f != null) {
            int ns = field == null ? slot : 1 - slot;
            prev = field != null && field.any ? field : null;
            if (field != null) {
                double gap = Math.min(15e9, now - fadeStart);
                gapNs += (gap - gapNs) * 0.3;
                fadeNs = Math.clamp(gapNs * 0.85, 2.5e9, 8e9);
                // a burst of the model puts a minute of weather between two fields: spread it at the clouds' own
                // pace, or a whole cloud melts away in half a second
                double dm = f.snap().modelSeconds() - field.snap().modelSeconds();
                if (!off && dm > 0 && dm < 900) fadeNs = Math.max(fadeNs, Math.min(6e9, 0.9e9 * dm / Math.max(0.1, ModelClouds.clockSpeed())));
            }
            double[] d0 = f.at();
            pAx = fAx; pAz = fAz; fAx = d0 != null ? d0[0] : ax; fAz = d0 != null ? d0[1] : az;
            slot = ns; field = f; fadeStart = now; mixStep = -1;
        }
        final int levels = levelsFor(CloudSettings.cloudDist), snap = TEXEL << (levels - 1);
        final double half = TEX * TEXEL / 2.0;
        boolean moved = field == null || field.levels != levels
                || Math.abs(cam.x - (field.x0 + ax - fAx + half)) > 384 || Math.abs(cam.z - (field.z0 + az - fAz + half)) > 384;
        boolean fresh = field == null || field.snap != s;
        int look = (CloudSettings.innerOnly ? 1 : 0) + (CloudSettings.rainOff ? 2 : 0);
        if (!building && (moved || look != builtLook || (fresh && now - lastBuild > 2_000_000_000L))) {
            building = true; lastBuild = now; builtLook = look;
            double[] ds = ModelClouds.driftAt(s);
            double sx0 = ds != null ? ax - ds[0] : 0, sz0 = ds != null ? az - ds[1] : 0;
            // and half a rebuild interval ahead, so it passes the camera between two rebuilds instead of running off
            // centre
            double lead = 1.25e9 / Math.max(5e8, now - builtAt);
            sx0 += Math.clamp((ax - bAx) * lead, -320, 320); sz0 += Math.clamp((az - bAz) * lead, -320, 320);
            builtAt = now; bAx = ax; bAz = az;
            // centre on the coarsest level's texel grid, so every level's texels line up
            double cx = Math.floor((cam.x - sx0) / snap) * snap, cz = Math.floor((cam.z - sz0) / snap) * snap;
            EXEC.execute(() -> {
                try {
                    long t0 = System.nanoTime();
                    Field f0 = build(s, cx - half, cz - half, TEXEL, true);
                    Field[] up = new Field[levels - 1];
                    for (int k = 1; k < levels; k++) up[k - 1] = build(s, cx - half * (1 << k), cz - half * (1 << k), TEXEL << k, false);
                    ready.set(nest(f0, up, ds));
                    if (DevShots.ON) ArwenWeather.LOG.info("cloud field: {} levels in {} ms", levels, (System.nanoTime() - t0) / 1_000_000);
                }
                catch (Throwable t) { ArwenWeather.LOG.warn("cloud field failed", t); }
                finally { building = false; }
            });
        }
        if (field == null) return true;
        float lin = prev == null ? 1f : fadeT(now);
        if (lin >= 1f) prev = null;
        float blend = 0.5f * lin + 0.5f * lin * lin * (3f - 2f * lin);
        if (!field.any && !field.fog && prev == null) return true;
        WeatherState.Vol vp = field.vp;
        boolean vol = vp != null;
        boolean mixed = mixOk && !devNoMix && vol && prev != null && prev.vp != null && mixFields(dev, enc, blend);
        if (!mixed) mixStep = -1;
        final float mb = mixed ? 1f : blend;
        Field old = prev != null && !mixed ? prev : field;
        final float yLo = prev != null ? Math.min(field.ymin, prev.ymin) : field.ymin, yHi = prev != null ? Math.max(field.ymax, prev.ymax) : field.ymax;
        boolean oldVol = old.vp != null;

        Minecraft mc = Minecraft.getInstance();
        Camera camera = mc.gameRenderer.getMainCamera();
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        float sunDeg = camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, pt);
        int sky = camera.attributeProbe().getValue(EnvironmentAttributes.SKY_COLOR, pt);
        if (SkyAtmo.on(mc.level)) sky = SkyAtmo.ambient(camera, pt, mc.level, sky);
        int glow = camera.attributeProbe().getValue(EnvironmentAttributes.SUNRISE_SUNSET_COLOR, pt);
        double a = Math.toRadians(sunDeg);
        float sx = (float) -Math.sin(a), sy = (float) Math.cos(a);
        // light source: the sun by day, a faint moon by night
        float lx = sx, ly = sy, lz = 0.05f, li;
        float[] lc;
        if (sy > -0.03f) {
            float e = Math.max(0f, sy);
            float day = smooth(-0.03f, 0.08f, sy);
            float warm = 1f - smooth(0.02f, 0.35f, e);
            lc = new float[]{1f, 0.95f - 0.35f * warm, 0.88f - 0.6f * warm};
            float ga = ARGB.alpha(glow) / 255f;
            if (ga > 0) for (int i = 0; i < 3; i++) lc[i] = lc[i] * (1 - 0.5f * ga) + 0.5f * ga * comp(glow, i);
            li = day;
        } else {
            lx = -sx; ly = -sy; lz = -0.05f;
            lc = new float[]{0.55f, 0.62f, 0.8f};
            li = 0.12f * smooth(0.0f, 0.15f, -sy);
        }
        float cloudLum = (ARGB.red(color) + ARGB.green(color) + ARGB.blue(color)) / (3f * 255f);
        float skyR = comp(sky, 0), skyG = comp(sky, 1), skyB = comp(sky, 2);
        float skyLum = Math.max(Math.max(0.02f, 0.38f * li), Math.min(1f, cloudLum));

        RenderTarget main = mc.getMainRenderTarget();
        RenderTarget ct = mc.levelRenderer.getCloudsTarget();
        GpuTextureView col = ct != null ? ct.getColorTextureView() : main.getColorTextureView();
        GpuTextureView depth = main.getDepthTextureView();
        int w = main.width, h = main.height;
        float scale = CloudSettings.cloudScale;
        boolean low = scale < 0.99f;
        if (low) {
            w = Math.max(16, (int) Math.ceil(main.width * scale)); h = Math.max(16, (int) Math.ceil(main.height * scale));
            if (texLow == null || texLow.getWidth(0) != w || texLow.getHeight(0) != h) {
                if (viewLow != null) viewLow.close();
                if (texLow != null) texLow.close();
                texLow = dev.createTexture(() -> "arwen clouds low-res", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                        TextureFormat.RGBA8, w, h, 1, 1);
                viewLow = dev.createTextureView(texLow);
            }
        } else if (texLow != null) { viewLow.close(); texLow.close(); viewLow = null; texLow = null; }
        boolean reuse = low && CloudSettings.cloudReuse;
        int qw = (w + 1) / 2, qh = (h + 1) / 2;
        if (reuse && (texQ == null || texH[0].getWidth(0) != w || texH[0].getHeight(0) != h)) {
            freeReuse();
            int u = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
            texQ = dev.createTexture(() -> "arwen clouds quarter", u, TextureFormat.RGBA8, qw, qh, 1, 1);
            texQD = dev.createTexture(() -> "arwen clouds quarter depth", u, TextureFormat.DEPTH32, qw, qh, 1, 1);
            viewQ = dev.createTextureView(texQ); viewQD = dev.createTextureView(texQD);
            for (int i = 0; i < 2; i++) {
                texH[i] = dev.createTexture(() -> "arwen clouds history", u, TextureFormat.RGBA8, w, h, 1, 1);
                viewH[i] = dev.createTextureView(texH[i]);
            }
            histWas = false;
        } else if (!reuse && texQ != null) freeReuse();
        if (reuse) phase = (phase + 1) & 3;
        float maxDist = (float) Math.min(CloudSettings.cloudDist, half * (1 << (field.levels - 1)) - (TEXEL << (field.levels - 1)));   // the outermost level's edge

        Matrix4f inv = new Matrix4f(PROJ).mul(VIEW).invert();
        double wrap = 2048.0;
        float nox = (float) Math.floorMod((long) Math.floor(cam.x - ax), (long) wrap) + (float) ((cam.x - ax) - Math.floor(cam.x - ax));
        float noz = (float) Math.floorMod((long) Math.floor(cam.z - az), (long) wrap) + (float) ((cam.z - az) - Math.floor(cam.z - az));
        float[] rm = Indoor.box(cam);
        float time = devFreeze ? 1234.5f : (float) ((now / 1e9) % 10000.0);
        try (GpuBuffer.MappedView mv = enc.mapBuffer(ubo.currentBuffer(), false, true)) {
            Std140Builder.intoBuffer(mv.data())
                    .putMat4f(inv)
                    .putVec4((float) (field.x0 + (ax - fAx) - cam.x), (float) (field.z0 + (az - fAz) - cam.z), (float) (TEX * TEXEL), (float) (1.0 / (TEX * TEXEL)))
                    .putVec4(nox, (float) cam.y, noz, time)
                    .putVec4(lx, ly, lz, li)
                    .putVec4(lc[0], lc[1], lc[2], sy)
                    .putVec4(skyR * skyLum, skyG * skyLum, skyB * skyLum, skyLum)
                    .putVec4((float) (field.hOff - cam.y), H_SCALE, (float) (yLo - cam.y), (float) (yHi - cam.y))
                    .putVec4(maxDist, frame++ & 1023, w, h)
                    .putVec4((float) WeatherState_k(s), mb, (float) (old == field ? field.x0 + (ax - fAx) - cam.x : old.x0 + (ax - pAx) - cam.x),
                            (float) (old == field ? field.z0 + (az - fAz) - cam.z : old.z0 + (az - pAz) - cam.z))
                    .putVec4((float) (ClientLightning.flashX - cam.x), (float) (ClientLightning.flashZ - cam.z), ClientLightning.flashNow(), skyExposure(mc, cam))
                    .putVec4((float) (s.seaY() - cam.y), (float) s.k(), vol ? (float) vp.a() : 100f, vol ? (float) vp.c() : 2.1f)
                    .putVec4(vol ? 1f : 0f, vol ? Math.min(vp.nv(), VMAX) : 1f, vol ? (float) vp.lwcMax() : 3f, oldVol ? 1f : 0f)
                    .putVec4(ClientWeather.invVisDeep, (float) (ClientWeather.lowTopY - cam.y), ClientWeather.invVisLow, ClientWeather.fogIn)
                    .putVec4((float) (ClientLightning.flashY - cam.y), (float) (ClientLightning.groundY - cam.y), ClientLightning.boltSeed, ClientLightning.channelNow())
                    .putVec4((float) (field.x0 - cam.x), (float) (field.z0 - cam.z), (float) WS_H(), field.fog && !devNoFog ? (float) (field.fogTop + 4 - cam.y) : -1e5f)
                    .putVec4(field.levels, old.levels, reuse ? OFFS[phase][0] : 0, reuse ? OFFS[phase][1] : 0)
                    .putVec4(rm[0], rm[1], rm[2], rm[3]).putVec4(rm[4], rm[5], rm[6], ClientWeather.active ? ClientWeather.rainUp() : 1f);
        }
        Matrix4f vpm = new Matrix4f(PROJ).mul(VIEW);
        if (reuse) {
            double dx = cam.x - pcx, dy = cam.y - pcy, dz = cam.z - pcz;
            boolean reset = !histWas || now - rpLast > 250_000_000L || dx * dx + dy * dy + dz * dz > 64 * 64
                    || rpDist != CloudSettings.cloudDist || rpLevels != field.levels;
            double wx = ax - pax, wz = az - paz;
            if (wx * wx + wz * wz > 64 * 64) { wx = wz = 0; reset = true; }
            float flash = ClientLightning.flashNow() > 0.01f || ClientLightning.channelNow() > 0.01f ? 1f : 0f;
            try (GpuBuffer.MappedView mv = enc.mapBuffer(uboRp.currentBuffer(), false, true)) {
                Std140Builder.intoBuffer(mv.data())
                        .putMat4f(inv).putMat4f(prevVP)
                        .putVec4((float) dx, (float) dy, (float) dz, reset ? 1f : 0f)
                        .putVec4(w, h, OFFS[phase][0], OFFS[phase][1])
                        .putVec4(flash, (float) wx, (float) wz, 0);
            }
        }
        GpuTextureView farDist = FarTerrain.dist();
        long devT0 = 0;
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devT0 = System.nanoTime(); }
        try (RenderPass p = reuse
                ? enc.createRenderPass(() -> "ArWen volumetric clouds (quarter)", viewQ, OptionalInt.of(0), viewQD, java.util.OptionalDouble.of(1.0))
                : enc.createRenderPass(() -> "ArWen volumetric clouds", low ? viewLow : col, low ? OptionalInt.of(0) : OptionalInt.empty())) {
            p.setPipeline(reuse ? PIPELINE_Q : PIPELINE);
            RenderSystem.bindDefaultUniforms(p);
            p.setUniform("CloudVol", ubo.currentBuffer());
            var sc = RenderSystem.getSamplerCache();
            int os = old != field ? 1 - slot : slot;
            p.bindTexture("FieldA", mixed ? viewM[1] : viewA[slot], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("FieldB", mixed ? viewM[2] : viewB[slot], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("FieldA0", mixed ? viewM[1] : viewA[os], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("FieldB0", mixed ? viewM[2] : viewB[os], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("Noise", viewN, sc.getRepeat(FilterMode.LINEAR));
            p.bindTexture("SceneDepth", depth, sc.getClampToEdge(FilterMode.NEAREST));
            p.bindTexture("FarDist", farDist, sc.getClampToEdge(FilterMode.NEAREST));
            p.bindTexture("Vol", mixed ? viewM[0] : viewV[slot], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("Vol0", mixed ? viewM[0] : viewV[oldVol ? os : slot], sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("Puff", viewP, sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("Warp", viewW, sc.getClampToEdge(FilterMode.LINEAR));
            p.bindTexture("FieldC", viewC[slot], sc.getClampToEdge(FilterMode.LINEAR));
            p.draw(0, 3);
        }
        long devT1 = 0, devT2 = 0;
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devT1 = System.nanoTime(); }
        if (reuse) {
            try (RenderPass p = enc.createRenderPass(() -> "ArWen clouds resolve", viewH[hCur], OptionalInt.empty())) {
                p.setPipeline(RESOLVE);
                p.setUniform("CloudRp", uboRp.currentBuffer());
                var sc = RenderSystem.getSamplerCache();
                p.bindTexture("Quarter", viewQ, sc.getClampToEdge(FilterMode.NEAREST));
                p.bindTexture("QDepth", viewQD, sc.getClampToEdge(FilterMode.NEAREST));
                p.bindTexture("Hist", viewH[1 - hCur], sc.getClampToEdge(FilterMode.LINEAR));
                p.bindTexture("SceneDepth", depth, sc.getClampToEdge(FilterMode.NEAREST));
                p.draw(0, 3);
            }
            uboRp.rotate();
            histOk = true; rpLast = now; rpDist = CloudSettings.cloudDist; rpLevels = field.levels;
            prevVP.set(vpm); pcx = cam.x; pcy = cam.y; pcz = cam.z; pax = ax; paz = az;
        }
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devT2 = System.nanoTime(); devMsM = devMsM * 0.9 + (devT1 - devT0) / 1e6 * 0.1; devMsR = devMsR * 0.9 + (devT2 - devT1) / 1e6 * 0.1; }
        if (low) try (RenderPass p = enc.createRenderPass(() -> "ArWen clouds upscale", col, OptionalInt.empty())) {
            p.setPipeline(UPSCALE);
            var sc = RenderSystem.getSamplerCache();
            p.bindTexture("Low", reuse ? viewH[hCur] : viewLow, sc.getClampToEdge(FilterMode.NEAREST));
            p.bindTexture("SceneDepth", depth, sc.getClampToEdge(FilterMode.NEAREST));
            p.bindTexture("FarDist", farDist, sc.getClampToEdge(FilterMode.NEAREST));
            p.draw(0, 3);
        }
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); double ms = (System.nanoTime() - devT0) / 1e6; devMs = devMs <= 0 ? ms : devMs * 0.9 + ms * 0.1; }
        ubo.rotate();
        if (reuse) hCur = 1 - hCur;
        return true;
    }

    /**
     * Renders the cross-fade of prev and field into texM. The fade takes seconds: after the first frame one of the
     * three textures a frame, in turn.
     */
    private static boolean mixFields(GpuDevice dev, CommandEncoder enc, float w) {
        if (texM[0] == null) {
            int u = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
            for (int i = 0; i < 3; i++) {
                int n = i == 0 ? 2 * VTEX * VT : 2 * TEX;
                texM[i] = dev.createTexture(() -> "arwen cloud field blend", u, TextureFormat.RGBA8, n, n, 1, 1);
                viewM[i] = dev.createTextureView(texM[i]);
            }
            uboMix = new MappableRingBuffer(() -> "arwen cloud blend ubo", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, new Std140SizeCalculator().putVec4().putVec4().get());
        }
        mixStep++;
        try (GpuBuffer.MappedView mv = enc.mapBuffer(uboMix.currentBuffer(), false, true)) {
            Std140Builder.intoBuffer(mv.data())
                    .putVec4((float) ((field.x0 - fAx) - (prev.x0 - pAx)), (float) ((field.z0 - fAz) - (prev.z0 - pAz)), w, (float) (TEX * TEXEL))
                    .putVec4(field.levels, prev.levels, 0, 0);
        }
        int cur = slot, was = 1 - slot;
        var lin = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        for (int i = 0; i < 3; i++) {
            if (mixStep > 0 && mixStep % 3 != i) continue;
            try (RenderPass p = enc.createRenderPass(() -> "ArWen cloud field blend", viewM[i], OptionalInt.empty())) {
                p.setPipeline(MIX[i]);
                p.setUniform("CloudMix", uboMix.currentBuffer());
                p.bindTexture("CurA", viewA[cur], lin); p.bindTexture("CurB", viewB[cur], lin); p.bindTexture("CurV", viewV[cur], lin);
                p.bindTexture("OldA", viewA[was], lin); p.bindTexture("OldB", viewB[was], lin); p.bindTexture("OldV", viewV[was], lin);
                p.draw(0, 3);
            }
        }
        uboMix.rotate();
        return true;
    }

    private static void freeReuse() {
        if (viewQ != null) { viewQ.close(); texQ.close(); viewQD.close(); texQD.close(); }
        for (int i = 0; i < 2; i++) if (viewH[i] != null) { viewH[i].close(); texH[i].close(); viewH[i] = null; texH[i] = null; }
        viewQ = viewQD = null; texQ = texQD = null;
    }

    private static double WS_H() { return dev.mcweather.link.WorldScale.h; }

    private static double WeatherState_k(WeatherState.Snapshot s) { return s.k(); }

    private static float comp(int argb, int i) {
        return (i == 0 ? ARGB.red(argb) : i == 1 ? ARGB.green(argb) : ARGB.blue(argb)) / 255f;
    }

    private static float smooth(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
        return t * t * (3 - 2 * t);
    }

    private static void init(GpuDevice dev, CommandEncoder enc) {
        int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
        for (int i = 0; i < 2; i++) {
            texA[i] = dev.createTexture(() -> "arwen cloud field A", usage, TextureFormat.RGBA8, 2 * TEX, 2 * TEX, 1, 1);
            texB[i] = dev.createTexture(() -> "arwen cloud field B", usage, TextureFormat.RGBA8, 2 * TEX, 2 * TEX, 1, 1);
            viewA[i] = dev.createTextureView(texA[i]); viewB[i] = dev.createTextureView(texB[i]);
            texC[i] = dev.createTexture(() -> "arwen ground fog", usage, TextureFormat.RGBA8, TEX, TEX, 1, 1);
            viewC[i] = dev.createTextureView(texC[i]);
            texV[i] = dev.createTexture(() -> "arwen cloud volume", usage, TextureFormat.RGBA8, 2 * VTEX * VT, 2 * VTEX * VT, 1, 1);
            viewV[i] = dev.createTextureView(texV[i]);
        }
        texN = dev.createTexture(() -> "arwen cloud noise", usage, TextureFormat.RGBA8, NOISE, NOISE, 1, 1);
        viewN = dev.createTextureView(texN);
        enc.writeToTexture(texN, noise(), NativeImage.Format.RGBA, 0, 0, 0, 0, NOISE, NOISE);
        texP = dev.createTexture(() -> "arwen cloud puffs", usage, TextureFormat.RGBA8, PA, PA, 1, 1);
        viewP = dev.createTextureView(texP);
        enc.writeToTexture(texP, puffs(), NativeImage.Format.RGBA, 0, 0, 0, 0, PA, PA);
        texW = dev.createTexture(() -> "arwen cloud warp", usage, TextureFormat.RGBA8, WAW, WAH, 1, 1);
        viewW = dev.createTextureView(texW);
        enc.writeToTexture(texW, warps(), NativeImage.Format.RGBA, 0, 0, 0, 0, WAW, WAH);
        ubo = new MappableRingBuffer(() -> "arwen cloud vol", 130, UBO_SIZE);
        uboRp = new MappableRingBuffer(() -> "arwen cloud rp", 130, RP_SIZE);
    }

    // Field

    /**
     * Layout (little endian): int n, int nv, float dxBlocks, then nv*n*n uint8 volume (k, j, i) and float32 n*n each
     * of cover, path, base m, top m (NaN: none), rain mm/h, snow fraction.
     */
    record Scene(int n, int nv, float dx, byte[] vol, float[] cov, float[] path, float[] base, float[] top, float[] rain, float[] snow) {
        float f(float[] a, double x, double z) {
            int i = (int) Math.floor((x - sx0) / dx), j = (int) Math.floor((z - sz0) / dx);
            return i < 0 || j < 0 || i >= n || j >= n ? (a == base || a == top ? Float.NaN : 0f) : a[j * n + i];
        }
        int v(int k, double x, double z) {
            double fx = (x - sx0) / dx - 0.5, fz = (z - sz0) / dx - 0.5;
            int i = (int) Math.floor(fx), j = (int) Math.floor(fz);
            if (i < 0 || j < 0 || i >= n - 1 || j >= n - 1 || k >= nv) return 0;
            double ax = fx - i, az = fz - j; int o = k * n * n + j * n + i;
            return (int) Math.round((1 - az) * ((1 - ax) * (vol[o] & 255) + ax * (vol[o + 1] & 255)) + az * ((1 - ax) * (vol[o + n] & 255) + ax * (vol[o + n + 1] & 255)));
        }
    }
    static boolean devNoFog;
    static boolean devFreeze;
    private static double[] devFz;
    static double devMs, devMsM, devMsR;
    static Scene scene; static double sx0 = Double.NaN, sz0, scx = Double.NaN, scz; static long sceneMt;
    static Scene scene(double cx, double cz) {
        if (!DevShots.ON) return null;
        java.nio.file.Path p = Minecraft.getInstance().gameDirectory.toPath().resolve("cloudscene.bin");
        if (!java.nio.file.Files.exists(p)) return scene = null;
        long mt; try { mt = java.nio.file.Files.getLastModifiedTime(p).toMillis(); } catch (Exception e) { mt = 0; }
        if (scene != null && mt == sceneMt) return scene;
        sceneMt = mt;
        try {
            ByteBuffer b = ByteBuffer.wrap(java.nio.file.Files.readAllBytes(p)).order(ByteOrder.LITTLE_ENDIAN);
            int n = b.getInt(), nv = b.getInt(); float dx = b.getFloat();
            byte[] vol = new byte[nv * n * n]; b.get(vol);
            float[][] f = new float[6][n * n];
            for (float[] a : f) { for (int i = 0; i < a.length; i++) a[i] = b.getFloat(); }
            if (Double.isNaN(scx)) { scx = cx; scz = cz; }
            try { String[] at = java.nio.file.Files.readString(p.resolveSibling("cloudscene.at")).trim().split("\\s+"); scx = Double.parseDouble(at[0]); scz = Double.parseDouble(at[1]); } catch (Exception ignored) {}
            sx0 = scx - n * dx / 2.0; sz0 = scz - n * dx / 2.0;
            ArwenWeather.LOG.info("dev cloud scene {}x{} at {} {}", n, nv, sx0, sz0);
            return scene = new Scene(n, nv, dx, vol, f[0], f[1], f[2], f[3], f[4], f[5]);
        } catch (Exception e) { ArwenWeather.LOG.warn("cloud scene", e); return null; }
    }

    static float sceneElev(WeatherState.Snapshot s, double x, double z) {
        double sum = 0; int n = 0;
        for (int dj = -2; dj <= 2; dj++) for (int di = -2; di <= 2; di++) {
            double xx = x + di * 32, zz = z + dj * 32;
            WeatherState.Grid g = s.at(xx, zz);
            if (g == null) continue;
            float e = g.sample("elev", xx, zz);
            if (Float.isFinite(e)) { sum += Math.max(0, e); n++; }
        }
        return n > 0 ? (float) (sum / n) : 0f;
    }

    /**
     * Ground fog texel: r log visibility (0: 10 m .. 1: 10 km, 1 = none), g fog-top altitude (1.5-block steps above
     * seaY - 20), b presence.
     */
    static final double FOG_DY = 1.5, FOG_REF = 20;
    static float[] devFog(WeatherState.Snapshot s, WeatherState.Grid g, double x, double z) {
        double u = Math.sin(x / 700.0) * Math.cos(z / 900.0);
        float e0 = g != null ? g.sample("elev", x, z) : 0f;
        float lvl = (float) ((28 + 8 * u) * s.k());
        return new float[]{DEV_FOG_VIS, Float.isFinite(e0) ? lvl - Math.max(0, e0) : lvl};
    }
    static float DEV_FOG_VIS = 0.3f;
    static boolean devFogOn() {
        return DevShots.ON && java.nio.file.Files.exists(Minecraft.getInstance().gameDirectory.toPath().resolve("fogtest"));
    }
    static float devRain() {
        if (!DevShots.ON) return -1f;
        try {
            var p = Minecraft.getInstance().gameDirectory.toPath().resolve("raintest");
            return java.nio.file.Files.exists(p) ? Float.parseFloat(java.nio.file.Files.readString(p).trim()) : -1f;
        } catch (Exception e) { return -1f; }
    }
    private static final float[][] fwKey = new float[2][];
    private static final WeatherState.Grid[] fwVal = new WeatherState.Grid[2];
    private static int fwNext;

    /**
     * Share of each cell's fog drawn as ground fog (field "w"), once per snapshot and grid: 0 in a cloud deeper than
     * 300 m on the ground and in foggy cells joined to one within 4 cells, 1 from 10 cells on.
     */
    private static synchronized WeatherState.Grid fogWeight(WeatherState.Grid g) {
        float[] t = g.fields().get("fogtop");
        for (int i = 0; i < 2; i++) if (fwKey[i] == t) return fwVal[i];
        int n = g.n(), head = 0, tail = 0;
        int[] q = new int[n * n], d = new int[n * n];
        for (int i = 0; i < n * n; i++) { if (t[i] > 300f) { d[i] = 0; q[tail++] = i; } else d[i] = 99; }
        while (head < tail) {
            int i = q[head++], r = i / n, c = i % n;
            if (d[i] >= 10) continue;
            for (int a = Math.max(0, r - 1); a <= Math.min(n - 1, r + 1); a++)
                for (int b = Math.max(0, c - 1); b <= Math.min(n - 1, c + 1); b++) {
                    int j = a * n + b;
                    if (d[j] == 99 && t[j] > 0) { d[j] = d[i] + 1; q[tail++] = j; }
                }
        }
        float[] w = new float[n * n];
        for (int i = 0; i < n * n; i++) {
            float e = Math.max(0f, Math.min(1f, (d[i] - 4) / 6f)), f = Math.max(0f, Math.min(1f, (t[i] - 200f) / 100f));
            w[i] = t[i] > 0 ? e * e * (3f - 2f * e) * (1f - f * f * (3f - 2f * f)) : 1f;
        }
        // a clear cell beside a storm's rim counts as the rim, or the interpolation brings the rim back
        float[] m = w.clone();
        for (int i = 0; i < n * n; i++) if (!(t[i] > 0))
            for (int a = Math.max(0, i / n - 1); a <= Math.min(n - 1, i / n + 1); a++)
                for (int b = Math.max(0, i % n - 1); b <= Math.min(n - 1, i % n + 1); b++) m[i] = Math.min(m[i], w[a * n + b]);
        float[] vis = g.fields().get("fogvis");
        float[] phi = new float[n * n], vt = new float[n * n], vv = new float[n * n];
        for (int i = 0; i < n * n; i++) {
            boolean on = vis != null && t[i] > 0 && vis[i] < 10f;
            phi[i] = on ? m[i] * Math.max(0f, Math.min(1f, (10f - vis[i]) / 5f)) : 0f;
            vt[i] = phi[i] > 0 ? t[i] : 0f; vv[i] = phi[i] > 0 ? vis[i] : 10f;
        }
        float[] vt0 = vt.clone(), vv0 = vv.clone();
        for (int i = 0; i < n * n; i++) if (!(phi[i] > 0))
            for (int a = Math.max(0, i / n - 1); a <= Math.min(n - 1, i / n + 1); a++)
                for (int b = Math.max(0, i % n - 1); b <= Math.min(n - 1, i % n + 1); b++) {
                    int j = a * n + b;
                    if (phi[j] > 0) { vt[i] = Math.max(vt[i], vt0[j]); vv[i] = Math.min(vv[i], vv0[j]); }
                }
        WeatherState.Grid o = new WeatherState.Grid(g.id(), n, g.dx(), g.x0(), g.z0(),
            java.util.Map.of("w", m, "phi", phi, "top", vt, "vis", vv), null);
        fwKey[fwNext] = t; fwVal[fwNext] = o; fwNext ^= 1;
        return o;
    }

    private static float fog(ByteBuffer fc, int k, WeatherState.Snapshot s, WeatherState.Grid g, double x, double z, boolean test) {
        float vis = g != null ? g.sample("fogvis", x, z) : Float.NaN, top = g != null ? g.sample("fogtop", x, z) : Float.NaN;
        if (test) { float[] t = devFog(s, g, x, z); vis = t[0]; top = t[1]; }
        float el = g != null ? g.sample("elev", x, z) : Float.NaN;
        if (!Float.isFinite(el)) el = 0;
        float fw = 1f;
        if (g != null && !test) {
            WeatherState.Grid fg = fogWeight(g);
            float ph = fg.sample("phi", x, z);
            if (!(ph > 0.002f)) { fw = 0; top = 0; }
            else {
                float sh = ph * ph * (3f - 2f * ph);
                fw = Math.min(1f, sh * 3f);
                top = fg.sample("top", x, z) * (float) Math.sqrt(sh);
                vis = (float) Math.exp(Math.log(12.0) + (Math.log(Math.max(fg.sample("vis", x, z), 0.05f)) - Math.log(12.0)) * sh);
            }
        }
        if (!Float.isFinite(fw)) fw = 0;
        fw *= drawn(s, x, z);
        double floorM = Math.max(0, el);
        if (fw > 0 && !test && g != null) {
            var here = dev.mcweather.micro.Micro.at(g, x, z);
            if (Float.isFinite(here.t) && Float.isFinite(here.td) && Float.isFinite(here.h))
                floorM = Math.min(floorM, Math.max(0, here.h) + ClientWeather.fogBase(g, here, x, z));
        }
        int pres = Math.round(255f * fw);
        if (test) top *= fw;
        boolean on = Float.isFinite(vis) && Float.isFinite(top) && top > 0 && vis < 10f && pres > 0;
        double topY = s.seaY() + (Math.max(0, el) + (on ? top : 0)) / s.k();
        int r = 255, gg = (int) Math.round(Math.max(0, Math.min(255, (topY - (s.seaY() - FOG_REF)) / FOG_DY)));
        if (on) r = Math.round(Math.max(0f, Math.min(1f, ((float) Math.log10(Math.max(vis, 0.01f)) + 2f) / 3f)) * 254f);
        // alpha: depth of the layer in blocks, from its top down to the underside or the ground
        int dep = on ? (int) Math.round(Math.max(0, Math.min(255, (Math.max(0, el) + top - floorM) / s.k()))) : 0;
        fc.put(k * 4, (byte) r).put(k * 4 + 1, (byte) gg).put(k * 4 + 2, (byte) (on ? pres : 0)).put(k * 4 + 3, (byte) dep);
        return on ? (float) topY : Float.NaN;
    }

    private static int builtLook;
    /**
     * 0-1: share of the model's clouds drawn at a place: with the inner domain alone they thin out over the last 5 %
     * before its edge.
     */
    static float drawn(WeatherState.Snapshot s, double x, double z) {
        WeatherState.Grid g = s.inner();
        if (!CloudSettings.innerOnly || g == null) return 1f;
        double w = g.n() * g.dx(), d = Math.min(Math.min(x - g.x0(), g.x0() + w - x), Math.min(z - g.z0(), g.z0() + w - z)) / (0.05 * w);
        float t = (float) Math.max(0, Math.min(1, d));
        return t * t * (3f - 2f * t);
    }

    static Field build(WeatherState.Snapshot s, double x0, double z0, double TEXEL, boolean withFog) {
        ByteBuffer a = take(TEX * TEX * 4);
        ByteBuffer b = take(TEX * TEX * 4);
        ByteBuffer fc = take(TEX * TEX * 4);
        double hOff = s.seaY() - 64;
        H_SCALE = hScaleFor(s.k());
        float[] base = new float[TEX * TEX], top = new float[TEX * TEX], cov = new float[TEX * TEX], path = new float[TEX * TEX], rain = new float[TEX * TEX], snowF = new float[TEX * TEX];
        float[] gnd = new float[TEX * TEX];
        boolean wet = false;
        boolean[] ok = new boolean[TEX * TEX];
        boolean test = DevShots.ON && java.nio.file.Files.exists(Minecraft.getInstance().gameDirectory.toPath().resolve("cloudtest"));
        boolean fogTest = DevShots.ON && java.nio.file.Files.exists(Minecraft.getInstance().gameDirectory.toPath().resolve("fogtest"));
        Scene sc = scene(x0 + TEX * TEXEL / 2.0, z0 + TEX * TEXEL / 2.0);
        float ymin = Float.POSITIVE_INFINITY, ymax = Float.NEGATIVE_INFINITY;
        double sumB = 0, sumT = 0; int nB = 0;
        float fogTop = Float.NEGATIVE_INFINITY;
        for (int j = 0; j < TEX; j++)
            for (int i = 0; i < TEX; i++) {
                int k = j * TEX + i;
                double x = x0 + (i + 0.5) * TEXEL, z = z0 + (j + 0.5) * TEXEL;
                float seen = drawn(s, x, z);
                WeatherState.Grid g = seen > 0 ? s.at(x, z) : null;
                base[k] = top[k] = Float.NaN;
                float ftop = withFog ? fog(fc, k, s, g, x, z, fogTest) : Float.NaN;
                if (Float.isFinite(ftop)) fogTop = Math.max(fogTop, ftop);
                if (sc != null) {
                    ok[k] = true; cov[k] = sc.f(sc.cov(), x, z); path[k] = sc.f(sc.path(), x, z);
                    rain[k] = sc.f(sc.rain(), x, z); snowF[k] = sc.f(sc.snow(), x, z);
                    float bb = sc.f(sc.base(), x, z), tt = sc.f(sc.top(), x, z);
                    float el = sceneElev(s, x, z); bb += el; tt += el;
                    if (Float.isFinite(bb) && Float.isFinite(tt)) {
                        base[k] = (float) (s.seaY() + bb / s.k()); top[k] = Math.max(base[k] + 3, (float) (s.seaY() + tt / s.k()));
                        if (cov[k] > 0.01f && rain[k] > 0.1f) wet = true;
                        if (cov[k] > 0.01f) { ymin = Math.min(ymin, base[k]); ymax = Math.max(ymax, top[k]); sumB += base[k]; sumT += top[k]; nB++; }
                    }
                    continue;
                }
                if (g == null) { ok[k] = seen <= 0; continue; }
                ok[k] = true;
                float c = g.sample("cover", x, z);
                cov[k] = Float.isFinite(c) ? Math.max(0, Math.min(1, c)) : 0;
                float p = g.sample("path", x, z);
                if (!Float.isFinite(p)) p = (float) (-0.02 * Math.log(Math.max(1e-3, 1 - cov[k])));
                path[k] = Math.max(0, p);
                float rr = Math.max(0, ClientWeather.nz(g.sample("rain", x, z))), ss = Math.max(0, ClientWeather.nz(g.sample("snow", x, z)));
                rain[k] = rr + ss;
                snowF[k] = rain[k] > 0 ? ss / rain[k] : 0;
                // model columns with heavy condensate or rain are cloudy even when the cover diagnostic says less
                cov[k] = Math.max(cov[k], Math.min(1f, Math.max(path[k] / 0.3f, rain[k] / 3f)));
                cov[k] *= seen; path[k] *= seen; rain[k] *= CloudSettings.rainOff ? 0 : seen;
                float bb = g.sample("base", x, z), tt = g.sample("top", x, z);
                if (test) {
                    double u = Math.sin(x / 700.0) * Math.cos(z / 900.0) + 0.5 * Math.sin((x + z) / 330.0);
                    cov[k] = (float) Math.max(0, Math.min(1, 0.35 + 0.45 * u));
                    float th = (float) (15 + 130 * Math.max(0, u));
                    bb = (float) (s.seaY() + 90); tt = bb + th;
                    path[k] = (float) (0.03 + 0.8 * Math.max(0, u) * Math.max(0, u));
                    rain[k] = (float) (u > 0.9 ? 15 * (u - 0.9) * 10 : 0);
                }
                if (!Float.isFinite(bb) || !Float.isFinite(tt)) { bb = nearest(g, "base", x, z); tt = nearest(g, "top", x, z); }
                float el = g.sample("elev", x, z);
                if (Float.isFinite(bb) && Float.isFinite(el)) {
                    double agl = (bb - s.seaY()) * s.k() - Math.max(0, el);
                    gnd[k] = (float) Math.max(0, Math.min(1, (220 - agl) / 100));
                }
                if (Float.isFinite(bb) && Float.isFinite(tt)) {
                    base[k] = bb; top[k] = Math.max(bb + 3, tt);
                    if (cov[k] > 0.01f && rain[k] > 0.1f) wet = true;
                    if (cov[k] > 0.01f) { ymin = Math.min(ymin, bb); ymax = Math.max(ymax, top[k]); sumB += bb; sumT += top[k]; nB++; }
                }
            }
        Vb vb = volume(s, x0, z0, TEX * TEXEL / VTEX, test);
        float defB = nB > 0 ? (float) (sumB / nB) : (float) (s.seaY() + 1500 / Math.max(1e-6, s.k()));
        float defT = nB > 0 ? (float) (sumT / nB) : defB + 40;
        boolean[] noBase = dilate(base, defB); dilate(top, defT);
        despike(base, top, cov, TEXEL);
        for (int k = 0; k < TEX * TEX; k++) {
            if (!ok[k] || cov[k] <= 0.01f) { cov[k] = ok[k] ? cov[k] : 0; }
            if (noBase[k]) rain[k] = 0;
            int eb = enc(base[k], hOff), et = enc(top[k], hOff), pb = eb;
            if (vb != null) {
                int i = (k % TEX) * VTEX / TEX, j = (k / TEX) * VTEX / TEX, vk = j * VTEX + i;
                if (vb.lo[vk] <= vb.hi[vk]) { eb = encFloor(vb.lo[vk], hOff); et = encCeil(vb.hi[vk], hOff); }
                else { eb = 0; et = 0; }
                pb = (int) Math.max(0, Math.min(255, Math.round((base[k] - gnd[k] * 225 / s.k() - hOff) * s.k() / 20.0)));
            } else if (et <= eb) et = Math.min(255, eb + 1);
            a.put((byte) eb).put((byte) et).put((byte) Math.round(cov[k] * 255)).put((byte) Math.round(Math.min(1, Math.sqrt(path[k] / 4.0)) * 255));
            b.put((byte) Math.round(Math.min(1, Math.sqrt(rain[k] / 50.0)) * 255)).put((byte) (ok[k] ? 255 - Math.round(gnd[k] * 127) : 0)).put((byte) Math.round(snowF[k] * 255)).put((byte) pb);
        }
        a.flip(); b.flip(); fc.position(0);
        boolean anyFog = fogTop > Float.NEGATIVE_INFINITY;
        if (vb != null) {
            ymin = Math.min(ymin, vb.ymin); ymax = Math.max(ymax, vb.ymax);
            nB += vb.ymin <= vb.ymax ? 1 : 0;
        }
        boolean any = nB > 0;
        if (!any) { ymin = defB; ymax = defT; }
        if (wet) ymin = Math.min(ymin, (float) hOff + 4);
        return new Field(a, b, fc, vb != null ? vb.atlas : null, vb != null ? vb.vp : null, TEXEL, x0, z0, hOff, ymin - 4, ymax + 4, s, any, anyFog, fogTop, 1, new Field[0], null);
    }

    /**
     * Volume atlas plus, per volume texel, the lowest and highest cloudy height (blocks; lo > hi: clear), widened
     * over the 5x5 neighbours so the shader's bilinear and warped (+-15 blocks) lookups stay inside the bounds.
     */
    record Vb(ByteBuffer atlas, WeatherState.Vol vp, float[] lo, float[] hi, float ymin, float ymax) {}

    static Vb volume(WeatherState.Snapshot s, double x0, double z0, double VTEXEL, boolean test) {
        WeatherState.Vol vp = s.outer() != null && s.outer().vol() != null ? s.outer().vol()
                : s.inner() != null ? s.inner().vol() : null;
        Scene sc = scene;
        if (sc != null) vp = new WeatherState.Vol(64, 100, 2.1, 3.0, null);
        if (vp == null && test) vp = new WeatherState.Vol(64, 100, 2.1, 3.0, null);
        if (vp == null) return null;
        int nv = Math.min(vp.nv(), VMAX), A = VTEX * VT;
        double K = Math.max(1e-6, s.k());
        ByteBuffer at = take(A * A * 4);
        byte[] px = new byte[A * A * 4];
        int[] klo = new int[VTEX * VTEX], khi = new int[VTEX * VTEX];
        int[] col = new int[nv];
        for (int j = 0; j < VTEX; j++)
            for (int i = 0; i < VTEX; i++) {
                double x = x0 + (i + 0.5) * VTEXEL, z = z0 + (j + 0.5) * VTEXEL;
                int lo = nv, hi = -1;
                java.util.Arrays.fill(col, 0);
                WeatherState.Grid g = s.at(x, z);
                if (sc != null) {
                    double el = sceneElev(s, x, z);
                    for (int k = 0; k < nv; k++) {
                        double zs = vp.a() * k + vp.c() * k * k - el;
                        if (zs < 0) { col[k] = 0; continue; }
                        double fk = (-vp.a() + Math.sqrt(vp.a() * vp.a() + 4 * vp.c() * zs)) / (2 * vp.c());
                        int k0 = (int) Math.floor(fk); double w = fk - k0;
                        col[k] = (int) Math.round((1 - w) * sc.v(k0, x, z) + w * sc.v(k0 + 1, x, z));
                    }
                } else if (test) {
                    double u = Math.sin(x / 700.0) * Math.cos(z / 900.0) + 0.5 * Math.sin((x + z) / 330.0);
                    double zb = 90 * K, zt = zb + (15 + 130 * Math.max(0, u)) * K;
                    for (int k = 0; k < nv; k++) {
                        double zk = vp.a() * k + vp.c() * k * k;
                        if (u > -0.2 && zk >= zb && zk <= zt) col[k] = (int) Math.round(255 * Math.sqrt(Math.min(1, (0.05 + 0.5 * Math.max(0, u)) / vp.lwcMax())));
                    }
                } else if (g != null && g.vol() != null && g.vol().nv() >= nv) {
                    int n = g.n();
                    byte[] d = g.vol().data();
                    double fx = (x - g.x0()) / g.dx() - 0.5, fz = (z - g.z0()) / g.dx() - 0.5;
                    int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
                    double ax = fx - c, az = fz - r;
                    c = Math.max(0, Math.min(n - 2, c)); r = Math.max(0, Math.min(n - 2, r));
                    ax = Math.max(0, Math.min(1, ax)); az = Math.max(0, Math.min(1, az));
                    int o = r * n + c, nn = n * n; float seen = drawn(s, x, z);
                    for (int k = 0; k < nv; k++) {
                        int b = k * nn + o;
                        double v = (1 - az) * ((1 - ax) * (d[b] & 255) + ax * (d[b + 1] & 255))
                                + az * ((1 - ax) * (d[b + n] & 255) + ax * (d[b + n + 1] & 255));
                        col[k] = (int) Math.round(v * seen);
                    }
                }
                for (int k = 0; k < nv; k++) {
                    if (col[k] >= VEMPTY) { lo = Math.min(lo, k); hi = k; }
                    int t = k >> 2, ax = (t % VT) * VTEX + i, ay = (t / VT) * VTEX + j;
                    px[(ay * A + ax) * 4 + (k & 3)] = (byte) col[k];
                }
                klo[j * VTEX + i] = lo; khi[j * VTEX + i] = hi;
            }
        at.put(px).flip();
        float[] lo = new float[VTEX * VTEX], hi = new float[VTEX * VTEX];
        float ymin = Float.POSITIVE_INFINITY, ymax = Float.NEGATIVE_INFINITY;
        for (int j = 0; j < VTEX; j++)
            for (int i = 0; i < VTEX; i++) {
                int a = nv, b = -1;
                for (int dj = -4; dj <= 4; dj++)
                    for (int di = -4; di <= 4; di++) {
                        int ii = i + di, jj = j + dj;
                        if (ii < 0 || jj < 0 || ii >= VTEX || jj >= VTEX) continue;
                        int q = jj * VTEX + ii;
                        if (khi[q] >= 0) { a = Math.min(a, klo[q]); b = Math.max(b, khi[q]); }
                    }
                int q = j * VTEX + i;
                if (b < 0) { lo[q] = 1; hi[q] = 0; continue; }
                int ka = Math.max(0, a - 2), kb = Math.min(nv - 1, b + 2);
                lo[q] = (float) (s.seaY() + (vp.a() * ka + vp.c() * ka * ka) / K);
                hi[q] = (float) (s.seaY() + (vp.a() * kb + vp.c() * kb * kb) / K);
                ymin = Math.min(ymin, lo[q]); ymax = Math.max(ymax, hi[q]);
            }
        return new Vb(at, vp, lo, hi, ymin, ymax);
    }

    private static int encFloor(float y, double hOff) {
        return (int) Math.max(0, Math.min(255, Math.floor((y - hOff) / H_SCALE)));
    }

    private static int encCeil(float y, double hOff) {
        return (int) Math.max(1, Math.min(255, Math.ceil((y - hOff) / H_SCALE)));
    }

    /**
     * Single model cells with a much lower base (or higher top) than their surroundings become cones/needles once
     * bilinearly interpolated. Limit base and top to a cover-weighted neighbourhood mean (~130 blocks across).
     */
    private static void despike(float[] base, float[] top, float[] cov, double texel) {
        int R = (int) Math.max(1, Math.round(64 / texel)), RW = (int) Math.max(3, Math.round(160 / texel));
        float[] w = new float[cov.length];
        for (int k = 0; k < w.length; k++) w[k] = 0.05f + cov[k];
        float[] mb = boxMean(base, w, R), mt = boxMean(top, w, R);
        // cloud bases are nearly level across a cloud: pull the base towards a wide mean (no sloped sheets)
        float[] wb = boxMean(base, w, RW);
        for (int k = 0; k < base.length; k++) {
            float thick = Math.max(3, mt[k] - mb[k]);
            float lb = 0.8f * wb[k] + 0.2f * base[k];
            float b = Math.max(lb, mb[k] - Math.max(4, 0.2f * thick));
            float t = Math.min(top[k], mt[k] + Math.max(8, 0.5f * thick));
            base[k] = b; top[k] = Math.max(b + 3, t);
        }
    }

    /** Weighted box mean (separable, radius r texels). */
    private static float[] boxMean(float[] f, float[] w, int r) {
        int n = TEX;
        float[] sx = new float[f.length], wx = new float[f.length], out = new float[f.length];
        for (int j = 0; j < n; j++) {
            double s = 0, ws = 0;
            for (int i = -r; i <= r; i++) { int ii = Math.max(0, Math.min(n - 1, i)); s += f[j * n + ii] * w[j * n + ii]; ws += w[j * n + ii]; }
            for (int i = 0; i < n; i++) {
                sx[j * n + i] = (float) s; wx[j * n + i] = (float) ws;
                int add = Math.min(n - 1, i + r + 1), rem = Math.max(0, i - r);
                s += f[j * n + add] * w[j * n + add] - f[j * n + rem] * w[j * n + rem];
                ws += w[j * n + add] - w[j * n + rem];
            }
        }
        for (int i = 0; i < n; i++) {
            double s = 0, ws = 0;
            for (int j = -r; j <= r; j++) { int jj = Math.max(0, Math.min(n - 1, j)); s += sx[jj * n + i]; ws += wx[jj * n + i]; }
            for (int j = 0; j < n; j++) {
                out[j * n + i] = (float) (s / Math.max(1e-6, ws));
                int add = Math.min(n - 1, j + r + 1), rem = Math.max(0, j - r);
                s += sx[add * n + i] - sx[rem * n + i];
                ws += wx[add * n + i] - wx[rem * n + i];
            }
        }
        return out;
    }

    private static int enc(float y, double hOff) {
        return (int) Math.max(0, Math.min(255, Math.round((y - hOff) / H_SCALE)));
    }

    /** Fill NaN texels from finite neighbours (a few passes), the rest with a default. */
    /** Fills NaN texels from their neighbours (6 passes); the rest get def. */
    private static boolean[] dilate(float[] f, float def) {
        float[] tmp = new float[f.length];
        for (int pass = 0; pass < 6; pass++) {
            boolean change = false;
            System.arraycopy(f, 0, tmp, 0, f.length);
            for (int j = 0; j < TEX; j++)
                for (int i = 0; i < TEX; i++) {
                    int k = j * TEX + i;
                    if (Float.isFinite(f[k])) continue;
                    float s = 0; int n = 0;
                    for (int dj = -1; dj <= 1; dj++)
                        for (int di = -1; di <= 1; di++) {
                            int ii = i + di, jj = j + dj;
                            if (ii < 0 || jj < 0 || ii >= TEX || jj >= TEX) continue;
                            float v = f[jj * TEX + ii];
                            if (Float.isFinite(v)) { s += v; n++; }
                        }
                    if (n > 0) { tmp[k] = s / n; change = true; }
                }
            System.arraycopy(tmp, 0, f, 0, f.length);
            if (!change) break;
        }
        boolean[] d = new boolean[f.length];
        for (int k = 0; k < f.length; k++) if (!Float.isFinite(f[k])) { f[k] = def; d[k] = true; }
        return d;
    }

    private static float nearest(WeatherState.Grid g, String name, double x, double z) {
        float[] f = g.fields().get(name);
        if (f == null) return Float.NaN;
        int n = g.n();
        int c = (int) Math.floor((x - g.x0()) / g.dx()), r = (int) Math.floor((z - g.z0()) / g.dx());
        c = Math.max(0, Math.min(n - 1, c)); r = Math.max(0, Math.min(n - 1, r));
        float v = f[r * n + c];
        if (Float.isFinite(v)) return v;
        for (int rr = Math.max(0, r - 1); rr <= Math.min(n - 1, r + 1); rr++)
            for (int cc = Math.max(0, c - 1); cc <= Math.min(n - 1, c + 1); cc++)
                if (Float.isFinite(f[rr * n + cc])) return f[rr * n + cc];
        return Float.NaN;
    }

    // Noise

    /**
     * 3D puff texture: PN^3 voxels, tiling, as an 8x8 atlas of z slices with a 1 texel wrap border (bilinear in xy).
     */
    static final int PN = 64, PT = PN + 2, PA = PT * 8;

    /**
     * Inverted 3D Worley F1 (1 at a feature point, 0 halfway to the next): rounded convex puffs with sharp creases,
     * the cauliflower of a cumulus.
     */
    static ByteBuffer puffs() {
        float[][] w = new float[5][];
        int[] cells = {4, 8, 16, 32};
        for (int k = 0; k < 4; k++) w[k] = worley3(cells[k], 101 + k);
        float[] vn = new float[PN * PN * PN];
        for (int z = 0; z < PN; z++) for (int y = 0; y < PN; y++) for (int x = 0; x < PN; x++)
            vn[(z * PN + y) * PN + x] = (float) (0.55 * vnoise3(x, y, z, 8, 7) + 0.3 * vnoise3(x, y, z, 16, 8) + 0.15 * vnoise3(x, y, z, 32, 9));
        ByteBuffer bb = ByteBuffer.allocateDirect(PA * PA * 4).order(ByteOrder.nativeOrder());
        for (int ay = 0; ay < PA; ay++)
            for (int ax = 0; ax < PA; ax++) {
                int z = (ay / PT) * 8 + ax / PT;
                int x = Math.floorMod(ax % PT - 1, PN), y = Math.floorMod(ay % PT - 1, PN);
                int i = (z * PN + y) * PN + x;
                double r = 0.6 * w[0][i] + 0.28 * w[1][i] + 0.12 * w[2][i];
                double g = 0.6 * w[1][i] + 0.28 * w[2][i] + 0.12 * w[3][i];
                double b = 0.7 * w[2][i] + 0.3 * w[3][i];
                bb.put(b8(r)).put(b8(g)).put(b8(b)).put(b8(vn[i]));
            }
        bb.flip();
        return bb;
    }

    private static float[] worley3(int cells, int seed) {
        float[] out = new float[PN * PN * PN];
        double cs = (double) PN / cells;
        double[] fx = new double[cells * cells * cells], fy = new double[fx.length], fz = new double[fx.length];
        for (int i = 0; i < fx.length; i++) {
            fx[i] = fhash(i, seed, 1); fy[i] = fhash(i, seed, 2); fz[i] = fhash(i, seed, 3);
        }
        for (int z = 0; z < PN; z++) for (int y = 0; y < PN; y++) for (int x = 0; x < PN; x++) {
            double px = (x + 0.5) / cs, py = (y + 0.5) / cs, pz = (z + 0.5) / cs;
            int ix = (int) Math.floor(px), iy = (int) Math.floor(py), iz = (int) Math.floor(pz);
            double best = 9;
            for (int dz = -1; dz <= 1; dz++) for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                int cx = ix + dx, cy = iy + dy, cz = iz + dz;
                int ci = (Math.floorMod(cz, cells) * cells + Math.floorMod(cy, cells)) * cells + Math.floorMod(cx, cells);
                double ddx = cx + fx[ci] - px, ddy = cy + fy[ci] - py, ddz = cz + fz[ci] - pz;
                double d = ddx * ddx + ddy * ddy + ddz * ddz;
                if (d < best) best = d;
            }
            out[(z * PN + y) * PN + x] = (float) (1 - Math.min(1, Math.sqrt(best)));
        }
        return out;
    }

    private static double vnoise3(int x, int y, int z, int cells, int seed) {
        double cs = (double) PN / cells;
        double px = x / cs, py = y / cs, pz = z / cs;
        int ix = (int) Math.floor(px), iy = (int) Math.floor(py), iz = (int) Math.floor(pz);
        double tx = px - ix, ty = py - iy, tz = pz - iz;
        tx = tx * tx * (3 - 2 * tx); ty = ty * ty * (3 - 2 * ty); tz = tz * tz * (3 - 2 * tz);
        double acc = 0;
        for (int c = 0; c < 8; c++) {
            int ox = c & 1, oy = (c >> 1) & 1, oz = c >> 2;
            int ci = (Math.floorMod(iz + oz, cells) * cells + Math.floorMod(iy + oy, cells)) * cells + Math.floorMod(ix + ox, cells);
            acc += fhash(ci, seed, 4) * (ox == 1 ? tx : 1 - tx) * (oy == 1 ? ty : 1 - ty) * (oz == 1 ? tz : 1 - tz);
        }
        return acc;
    }

    /**
     * Billow-warp noise: WC^3 lattice cells, WS texels per cell, tiling; an atlas of WN z slices (16 x 8) with a 1
     * texel wrap border.
     */
    static final int WC = 32, WS = 4, WN = WC * WS, WT = WN + 2, WAW = WT * 16, WAH = WT * 8;

    static ByteBuffer warps() {
        float[][] lat = new float[3][WC * WC * WC];
        for (int c = 0; c < 3; c++) for (int i = 0; i < lat[c].length; i++) lat[c][i] = (float) fhash(i, 211 + c, 5);
        // per-axis smoothstep weights: texel x sits at lattice coordinate (x + 0.5) / WS
        int[] i0 = new int[WN]; float[] w = new float[WN];
        for (int x = 0; x < WN; x++) {
            double u = (x + 0.5) / WS; int iu = (int) Math.floor(u); double f = u - iu;
            i0[x] = iu; w[x] = (float) (f * f * (3 - 2 * f));
        }
        byte[] vol = new byte[WN * WN * WN * 3];
        for (int z = 0; z < WN; z++) for (int y = 0; y < WN; y++) for (int x = 0; x < WN; x++) {
            int x0 = i0[x], x1 = (x0 + 1) % WC, y0 = i0[y], y1 = (y0 + 1) % WC, z0 = i0[z], z1 = (z0 + 1) % WC;
            float fx = w[x], fy = w[y], fz = w[z];
            for (int c = 0; c < 3; c++) {
                float[] L = lat[c];
                float a = lerp(lerp(L[(z0 * WC + y0) * WC + x0], L[(z0 * WC + y0) * WC + x1], fx),
                               lerp(L[(z0 * WC + y1) * WC + x0], L[(z0 * WC + y1) * WC + x1], fx), fy);
                float b = lerp(lerp(L[(z1 * WC + y0) * WC + x0], L[(z1 * WC + y0) * WC + x1], fx),
                               lerp(L[(z1 * WC + y1) * WC + x0], L[(z1 * WC + y1) * WC + x1], fx), fy);
                vol[((z * WN + y) * WN + x) * 3 + c] = b8(lerp(a, b, fz));
            }
        }
        ByteBuffer bb = ByteBuffer.allocateDirect(WAW * WAH * 4).order(ByteOrder.nativeOrder());
        for (int ay = 0; ay < WAH; ay++)
            for (int ax = 0; ax < WAW; ax++) {
                int z = (ay / WT) * 16 + ax / WT;
                int x = Math.floorMod(ax % WT - 1, WN), y = Math.floorMod(ay % WT - 1, WN);
                int i = ((z * WN + y) * WN + x) * 3;
                bb.put(vol[i]).put(vol[i + 1]).put(vol[i + 2]).put((byte) 0);
            }
        bb.flip();
        return bb;
    }

    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    /** Tiling noise: R Perlin-Worley (8 cells), G inverted Worley (16), B inverted Worley (32), A value fbm. */
    static ByteBuffer noise() {
        ByteBuffer bb = ByteBuffer.allocateDirect(NOISE * NOISE * 4).order(ByteOrder.nativeOrder());
        for (int y = 0; y < NOISE; y++)
            for (int x = 0; x < NOISE; x++) {
                double u = (x + 0.5) / NOISE, v = (y + 0.5) / NOISE;
                double pf = 0.55 * perlin(u, v, 4) + 0.3 * perlin(u, v, 8) + 0.15 * perlin(u, v, 16);   // ~0..1
                double w8 = 1 - worley(u, v, 8, 1);
                double r = remap(pf, -(w8) * 0.6 + 0.3, 1, 0, 1) * 0.5 + 0.5 * w8;
                double g = 0.625 * (1 - worley(u, v, 16, 2)) + 0.25 * (1 - worley(u, v, 32, 3)) + 0.125 * (1 - worley(u, v, 64, 4));
                double b = 0.625 * (1 - worley(u, v, 32, 5)) + 0.25 * (1 - worley(u, v, 64, 6)) + 0.125 * perlin(u, v, 32);
                double a = 0.5 * perlin(u, v, 8) + 0.3 * perlin(u, v, 16) + 0.2 * perlin(u, v, 32);
                bb.put(b8(r)).put(b8(g)).put(b8(b)).put(b8(a));
            }
        bb.flip();
        return bb;
    }

    private static double remap(double v, double l0, double h0, double l1, double h1) {
        return l1 + (v - l0) * (h1 - l1) / Math.max(1e-6, h0 - l0);
    }

    private static byte b8(double v) { return (byte) Math.round(Math.max(0, Math.min(1, v)) * 255); }

    private static int ihash(int x, int y, int s) {
        int h = x * 374761393 + y * 668265263 + s * 1442695041;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private static double fhash(int x, int y, int s) { return (ihash(x, y, s) & 0xFFFFFF) / (double) 0x1000000; }

    /** Tiling Worley F1 distance, normalised so cell spacing = 1. */
    private static double worley(double u, double v, int cells, int seed) {
        double x = u * cells, y = v * cells;
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double best = 9;
        for (int dy = -1; dy <= 1; dy++)
            for (int dx = -1; dx <= 1; dx++) {
                int cx = ix + dx, cy = iy + dy;
                int wx = Math.floorMod(cx, cells), wy = Math.floorMod(cy, cells);
                double px = cx + fhash(wx, wy, seed), py = cy + fhash(wx, wy, seed + 77);
                double d = (px - x) * (px - x) + (py - y) * (py - y);
                if (d < best) best = d;
            }
        return Math.min(1, Math.sqrt(best));
    }

    /** Tiling gradient noise mapped to ~0..1. */
    private static double perlin(double u, double v, int cells) {
        double x = u * cells, y = v * cells;
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double fx = x - ix, fy = y - iy;
        double a = grad(ix, iy, cells, fx, fy), b = grad(ix + 1, iy, cells, fx - 1, fy);
        double c = grad(ix, iy + 1, cells, fx, fy - 1), d = grad(ix + 1, iy + 1, cells, fx - 1, fy - 1);
        double sx = fx * fx * fx * (fx * (fx * 6 - 15) + 10), sy = fy * fy * fy * (fy * (fy * 6 - 15) + 10);
        double n = a + (b - a) * sx + ((c + (d - c) * sx) - (a + (b - a) * sx)) * sy;
        return 0.5 + 0.7 * n;
    }

    private static double grad(int ix, int iy, int cells, double dx, double dy) {
        double ang = fhash(Math.floorMod(ix, cells), Math.floorMod(iy, cells), cells * 13) * Math.PI * 2;
        return Math.cos(ang) * dx + Math.sin(ang) * dy;
    }

    private static float exposure = 1f;
    private static float skyExposure(Minecraft mc, Vec3 cam) {
        float target = 1f;
        if (mc.level != null) {
            int sl = mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, net.minecraft.core.BlockPos.containing(cam));
            target = Math.max(0f, (sl - 8) / 7f);
        }
        exposure += (target - exposure) * 0.03f;
        return exposure;
    }
}
