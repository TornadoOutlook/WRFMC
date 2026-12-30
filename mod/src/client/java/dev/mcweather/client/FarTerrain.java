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
import dev.mcweather.link.WorldScale;
import dev.mcweather.micro.Micro;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The land beyond chunks and Voxy, out to the edge of the weather model (about 15,000 blocks), as part of the sky: a
 * ray march over height maps that are loaded for the weather anyway, so nothing is generated for it. Near the player
 * it uses the local weather's terrain (10 blocks), beyond that the model's (40 blocks). Drawn right after sun, moon
 * and stars and before the first chunk, without writing depth: chunks, Voxy or any other far terrain simply cover it,
 * and it fills what they leave open. The clouds read its distances (far_march.fsh), so mountains stand in front of or
 * behind them.
 */
public final class FarTerrain {
    private FarTerrain() {}

    static final int UBO_SIZE = new Std140SizeCalculator().putMat4f().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().putVec4().get();
    static final double HBASE = -64;                                        // blocks above sea of code 0 (as in the shaders)

    private static RenderPipeline pipe(String name, String... samplers) { return pipe(name, false, samplers); }
    private static RenderPipeline pipe(String name, boolean beam, String... samplers) { return pipe(name, beam ? "BEAM" : null, samplers, 0); }
    private static RenderPipeline pipe(String name, String def, String[] samplers, int same) {
        RenderPipeline.Builder b = RenderPipeline.builder(RenderPipelines.FOG_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/" + name + (def == null ? "" : "_" + def.toLowerCase(java.util.Locale.ROOT))))
                .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds_vol"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/" + name))
                .withUniform("FarT", UniformType.UNIFORM_BUFFER)
                .withDepthWrite(false).withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST).withCull(false)
                .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES);
        for (String s : samplers) b.withSampler(s);
        if (def != null) b.withShaderDefine(def);
        if (name.equals("far_shade")) b.withBlend(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA); else b.withoutBlend();
        return b.build();
    }
    static final RenderPipeline BEAM = pipe("far_march", true, "Wide", "Fine"), MARCH = pipe("far_march", "Wide", "Fine", "Beam"), SHADE = pipe("far_shade", "Dist", "Wide", "Fine", "WideCol", "FineCol"),
            BLEND = pipe("far_shade", "BLEND", new String[]{"Dist", "SceneDepth", "Wide", "Fine", "WideCol", "FineCol"}, 0);
    private static Boolean valid;
    private static MappableRingBuffer ubo;

    /** A height map on the GPU with its colours. */
    private static final class Map {
        GpuTexture h, c; GpuTextureView hv, cv; int size; double x0, z0, dx; int n;
        void close() { if (h != null) { hv.close(); h.close(); cv.close(); c.close(); h = c = null; } n = 0; }
    }
    private static final Map WIDE = new Map(), FINE = new Map();
    private record Baked(boolean fine, Object of, int size, int n, double dx, double x0, double z0, ByteBuffer[] mips, ByteBuffer col, long ms) {}
    private static final AtomicReference<Baked> readyW = new AtomicReference<>(), readyF = new AtomicReference<>();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "arwen-far"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t; });
    private static volatile boolean busyW, busyF;
    private static Object ofW, ofF;
    private static Micro.Near near;
    private static long colW, colF;
    private static final long RECOLOUR = 8_000_000_000L;

    private static final int TILE = 8;
    private static GpuTexture dist, none, beam; private static GpuTextureView distV, noneV, beamV; private static boolean drawn;
    public static double devMs, devMarch, devBlend;
    /** Drawn last frame. */
    public static boolean shown() { return drawn && CloudSettings.horizon; }

    /** The distances drawn this frame, or an empty map. Render thread. */
    static GpuTextureView dist() {
        if (drawn) return distV;
        if (none == null) {
            GpuDevice d = RenderSystem.getDevice();
            none = d.createTexture(() -> "arwen no far terrain", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, TextureFormat.RGBA8, 1, 1, 1, 1);
            noneV = d.createTextureView(none);
            d.createCommandEncoder().writeToTexture(none, ByteBuffer.allocateDirect(4), NativeImage.Format.RGBA, 0, 0, 0, 0, 1, 1);
        }
        return noneV;
    }

    public static void draw() {
        drawn = false;
        Minecraft mc = Minecraft.getInstance();
        WeatherState.Grid t = WeatherState.terrain;
        if (!CloudSettings.horizon || mc.level == null || mc.level.dimension() != Level.OVERWORLD || t == null || t.fields().get("h") == null) { if (ofW != null && t == null) forget(); return; }
        GpuDevice dev = RenderSystem.getDevice();
        if (valid == null) {
            try { valid = dev.precompilePipeline(BEAM).isValid() && dev.precompilePipeline(MARCH).isValid() && dev.precompilePipeline(SHADE).isValid() && dev.precompilePipeline(BLEND).isValid(); }
            catch (Throwable e) { valid = false; ArwenWeather.LOG.warn("far terrain pipelines", e); }
            ArwenWeather.LOG.info(valid ? "far terrain on" : "far terrain unavailable");
        }
        if (!valid) return;
        CommandEncoder enc = dev.createCommandEncoder();
        ask(t);
        Baked b = readyW.getAndSet(null); if (b != null) { upload(dev, enc, WIDE, b); ofW = b.of; }
        b = readyF.getAndSet(null); if (b != null) { upload(dev, enc, FINE, b); ofF = b.of; }
        if (WIDE.n == 0) return;
        if (ClientWeather.cloudIn > 0.97f) return;
        Camera camera = mc.gameRenderer.getMainCamera(); Vec3 cam = camera.position();
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        RenderTarget main = mc.getMainRenderTarget();
        if (dist == null || dist.getWidth(0) != main.width || dist.getHeight(0) != main.height) {
            if (dist != null) { distV.close(); dist.close(); beamV.close(); beam.close(); }
            int bw = (main.width + TILE - 1) / TILE, bh = (main.height + TILE - 1) / TILE;
            beam = dev.createTexture(() -> "arwen far beam", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, TextureFormat.RGBA8, bw, bh, 1, 1);
            beamV = dev.createTextureView(beam);
            dist = dev.createTexture(() -> "arwen far distance", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, TextureFormat.RGBA8, main.width, main.height, 1, 1);
            distV = dev.createTextureView(dist);
        }
        if (ubo != null) ubo.rotate();
        if (ubo == null) ubo = new MappableRingBuffer(() -> "arwen far terrain", 130, UBO_SIZE);
        double a = Math.toRadians(camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, pt));
        float sx = (float) -Math.sin(a), sy = (float) Math.cos(a), warm = 1 - smooth(0.02f, 0.35f, Math.max(0, sy));
        float up = sy;
        if (sy < -0.05f) { sx = -sx; sy = -sy; }
        float grey = ClientWeather.active ? Math.max(ClientWeather.sunDim, 0.8f * Math.min(1f, ClientWeather.veil)) : 0;
        warm *= (1 - grey) * smooth(-0.12f, 0.02f, up);
        float[] li = skyLight(mc, camera, pt);
        Matrix4f inv = new Matrix4f(VolClouds.PROJ).mul(VolClouds.VIEW).invert();
        double start = Math.max(48, mc.options.getEffectiveRenderDistance() * 16 - 24);
        float vis = 150000f / (float) WorldScale.h;                         // blocks: clear mountain air
        boolean w = ClientWeather.active;
        try (GpuBuffer.MappedView mv = enc.mapBuffer(ubo.currentBuffer(), false, true)) {
            Std140Builder.intoBuffer(mv.data()).putMat4f(inv)
                    .putVec4((float) (WIDE.x0 - cam.x), (float) (WIDE.z0 - cam.z), (float) WIDE.dx, WIDE.n)
                    .putVec4((float) (FINE.x0 - cam.x), (float) (FINE.z0 - cam.z), (float) Math.max(1, FINE.dx), FINE.n)
                    .putVec4((float) (WorldScale.sea() - cam.y), (float) start, log2(WIDE.size), log2(Math.max(1, FINE.size)))
                    .putVec4(sx, sy, 0.05f, warm)
                    .putVec4(li[0], li[1], li[2], 2f / (PIX(VolClouds.PROJ) * main.height))
                    .putVec4(3f / vis, w ? ClientWeather.invVisDeep : 0, w ? ClientWeather.invVisLow : 0, w ? (float) (ClientWeather.lowTopY - cam.y) : 0)
                    .putVec4((float) (cam.x - Math.floor(cam.x / 4096) * 4096), (float) (cam.z - Math.floor(cam.z / 4096) * 4096), FINE.n > 0 ? -4f : -8f, Math.min(CloudSettings.cloudDist, 1600));
        }
        long d0 = 0; if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); d0 = System.nanoTime(); }
        var near = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST); var lin = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GpuTextureView fh = FINE.n > 0 ? FINE.hv : dist0(), fc = FINE.n > 0 ? FINE.cv : dist0();
        try (RenderPass p = enc.createRenderPass(() -> "ArWen far terrain beam", beamV, OptionalInt.empty())) {
            p.setPipeline(BEAM); RenderSystem.bindDefaultUniforms(p); p.setUniform("FarT", ubo.currentBuffer());
            p.bindTexture("Wide", WIDE.hv, near); p.bindTexture("Fine", fh, near);
            p.draw(0, 3);
        }
        try (RenderPass p = enc.createRenderPass(() -> "ArWen far terrain distance", distV, OptionalInt.empty())) {
            p.setPipeline(MARCH); RenderSystem.bindDefaultUniforms(p); p.setUniform("FarT", ubo.currentBuffer());
            p.bindTexture("Wide", WIDE.hv, near); p.bindTexture("Fine", fh, near); p.bindTexture("Beam", beamV, near);
            p.draw(0, 3);
        }
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devMarch = devMarch * 0.9 + (System.nanoTime() - d0) / 1e6 * 0.1; }
        try (RenderPass p = enc.createRenderPass(() -> "ArWen far terrain", main.getColorTextureView(), OptionalInt.empty())) {
            p.setPipeline(SHADE); RenderSystem.bindDefaultUniforms(p); p.setUniform("FarT", ubo.currentBuffer());
            p.bindTexture("Dist", distV, near); p.bindTexture("Wide", WIDE.hv, near); p.bindTexture("Fine", fh, near);
            p.bindTexture("WideCol", WIDE.cv, lin); p.bindTexture("FineCol", fc, lin);
            p.draw(0, 3);
        }
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devMs = devMs * 0.9 + (System.nanoTime() - d0) / 1e6 * 0.1; }
        drawn = true;
    }

    /**
     * Light on open ground as the game's light map has it (lightmap.fsh, full sky light), so that snow far off is as
     * white as the snow close by.
     */
    private static float[] skyLight(Minecraft mc, Camera camera, float pt) {
        int c = camera.attributeProbe().getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, pt); float f = camera.attributeProbe().getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, pt);
        float[] o = {(c >> 16 & 255) / 255f * f, (c >> 8 & 255) / 255f * f, (c & 255) / 255f * f};
        float hi = 0, g = mc.options.gamma().get().floatValue();
        for (int i = 0; i < 3; i++) { o[i] = Math.min(1, o[i] * 0.96f + 0.03f); hi = Math.max(hi, o[i]); }
        float q = 1 - hi, k = hi > 0 ? (1 - q * q * q * q) / hi : 1;
        for (int i = 0; i < 3; i++) o[i] = o[i] * (1 + (k - 1) * g) * 0.96f + 0.03f;
        return o;
    }

    /**
     * After all terrain, before the clouds: real terrain near its end takes on the colours of the land that follows,
     * and the same air and cloud shadow lie over both.
     */
    static void blend() {
        if (!drawn || WIDE.n == 0) return;
        Minecraft mc = Minecraft.getInstance(); RenderTarget main = mc.getMainRenderTarget();
        long d0 = 0; if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); d0 = System.nanoTime(); }
        var near = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST); var lin = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        try (RenderPass p = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "ArWen far terrain seam", main.getColorTextureView(), OptionalInt.empty())) {
            p.setPipeline(BLEND); RenderSystem.bindDefaultUniforms(p); p.setUniform("FarT", ubo.currentBuffer());
            p.bindTexture("Dist", distV, near); p.bindTexture("SceneDepth", main.getDepthTextureView(), near);
            p.bindTexture("Wide", WIDE.hv, near); p.bindTexture("Fine", FINE.n > 0 ? FINE.hv : dist0(), near);
            p.bindTexture("WideCol", WIDE.cv, lin); p.bindTexture("FineCol", FINE.n > 0 ? FINE.cv : dist0(), lin);
            p.draw(0, 3);
        }
        if (DevShots.ON) { org.lwjgl.opengl.GL11.glFinish(); devBlend = devBlend * 0.9 + (System.nanoTime() - d0) / 1e6 * 0.1; }
    }

    private static GpuTextureView dist0() { boolean d = drawn; drawn = false; GpuTextureView v = dist(); drawn = d; return v; }
    private static float PIX(Matrix4f proj) { return Math.max(0.05f, Math.abs(proj.m11())); }
    private static float log2(int v) { return 31 - Integer.numberOfLeadingZeros(v); }
    private static float smooth(float a, float b, float x) { float t = Math.max(0, Math.min(1, (x - a) / (b - a))); return t * t * (3 - 2 * t); }

    private static void forget() { WIDE.close(); FINE.close(); ofW = ofF = null; near = null; readyW.set(null); readyF.set(null); }

    // Maps
    /** Has new terrain, or fresh snow and cloud shade, baked on the worker. */
    private static void ask(WeatherState.Grid t) {
        long now = System.nanoTime();
        var reg = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME);
        if (!busyW && (ofW != t || now - colW > RECOLOUR)) {
            boolean heights = ofW != t; colW = now; busyW = true;
            WeatherState.Biomes bio = WeatherState.terrainBiomes;
            EXEC.execute(() -> {
                try {
                    long t0 = System.nanoTime(); int n = t.n(), size = 1; while (size < n) size *= 2;
                    float[] h = t.fields().get("h");
                    float[][] pal = palette(bio, reg);
                    byte[] at = bio != null && bio.at().length == n * n ? bio.at() : null;
                    ByteBuffer col = colours(size, n, t.dx(), t.x0(), t.z0(), h, at, pal, null, null);
                    readyW.set(new Baked(false, t, size, n, t.dx(), t.x0(), t.z0(), heights ? mips(size, n, h) : null, col, (System.nanoTime() - t0) / 1_000_000));
                } catch (Throwable e) { ArwenWeather.LOG.warn("far terrain map", e); } finally { busyW = false; }
            });
        }
        Micro.Near m = Micro.near(near == null ? null : near.of());
        if (m != null) near = m;
        if (near != null && Micro.version() == null) { near = null; FINE.close(); ofF = null; }
        if (near != null && !busyF && (ofF != near.of() || now - colF > RECOLOUR)) {
            Micro.Near q = near; boolean heights = ofF != q.of(); colF = now; busyF = true;
            WeatherState.Biomes bio = WeatherState.terrainBiomes;
            EXEC.execute(() -> {
                try {
                    long t0 = System.nanoTime(); int n = q.n(), size = 1; while (size < n) size *= 2;
                    float[][] pal = palette(bio, reg); byte[] at = null;
                    if (bio != null && bio.at().length == t.n() * t.n()) {
                        at = new byte[n * n];
                        for (int r = 0; r < n; r++) for (int c = 0; c < n; c++) {
                            // the biome of the 40-block point, its border broken up so that it is no staircase
                            double x = q.x0() + (c + 0.5) * q.dx(), z = q.z0() + (r + 0.5) * q.dx(); int s = c * 73856093 ^ r * 19349663; s ^= s >>> 13;
                            int a = (int) Math.floor((x - t.x0()) / t.dx() + ((s & 255) / 255.0 - 0.5)), b = (int) Math.floor((z - t.z0()) / t.dx() + ((s >> 8 & 255) / 255.0 - 0.5));
                            at[r * n + c] = bio.at()[Math.max(0, Math.min(t.n() - 1, b)) * t.n() + Math.max(0, Math.min(t.n() - 1, a))];
                        }
                    }
                    ByteBuffer col = colours(size, n, q.dx(), q.x0(), q.z0(), q.h(), at, pal, q.canopy(), q.water());
                    readyF.set(new Baked(true, q.of(), size, n, q.dx(), q.x0(), q.z0(), heights ? mips(size, n, q.h()) : null, col, (System.nanoTime() - t0) / 1_000_000));
                } catch (Throwable e) { ArwenWeather.LOG.warn("far terrain near map", e); } finally { busyF = false; }
            });
        }
    }

    private static void upload(GpuDevice dev, CommandEncoder enc, Map m, Baked b) {
        if (b.mips == null && (m.h == null || m.size != b.size || m.x0 != b.x0 || m.z0 != b.z0)) return;
        if (m.h == null || m.size != b.size) {
            m.close(); int u = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
            m.h = dev.createTexture(() -> "arwen far heights", u, TextureFormat.RGBA8, b.size, b.size, 1, 1 + (int) log2(b.size));
            m.c = dev.createTexture(() -> "arwen far colours", u, TextureFormat.RGBA8, b.size, b.size, 1, 1);
            m.hv = dev.createTextureView(m.h); m.cv = dev.createTextureView(m.c); m.size = b.size;
        }
        if (b.mips != null) {
            for (int l = 0; l < b.mips.length; l++) enc.writeToTexture(m.h, b.mips[l], NativeImage.Format.RGBA, l, 0, 0, 0, b.size >> l, b.size >> l);
            m.x0 = b.x0; m.z0 = b.z0; m.dx = b.dx; m.n = b.n;
            ArwenWeather.LOG.info("far terrain: {} map, {} x {} points of {} blocks in {} ms", b.fine ? "near" : "wide", b.n, b.n, b.dx, b.ms);
        }
        enc.writeToTexture(m.c, b.col, NativeImage.Format.RGBA, 0, 0, 0, 0, b.size, b.size);
    }

    private static int code(double hM) { return (int) Math.max(0, Math.min(65535, Math.round((Math.max(0, hM) / WorldScale.k - HBASE) * 20))); }

    static ByteBuffer[] mips(int size, int n, float[] h) {
        int levels = 1 + (int) log2(size); ByteBuffer[] o = new ByteBuffer[levels];
        int[] c = new int[size * size], mx = new int[size * size];
        for (int r = 0; r < n; r++) for (int q = 0; q < n; q++) c[r * size + q] = code(h[r * n + q]);
        for (int r = 0; r < n; r++) for (int q = 0; q < n; q++) {
            int r1 = Math.min(n - 1, r + 1), q1 = Math.min(n - 1, q + 1);
            mx[r * size + q] = Math.max(Math.max(c[r * size + q], c[r * size + q1]), Math.max(c[r1 * size + q], c[r1 * size + q1]));
        }
        for (int l = 0, s = size; l < levels; l++, s /= 2) {
            ByteBuffer b = ByteBuffer.allocateDirect(s * s * 4).order(ByteOrder.nativeOrder());
            for (int i = 0; i < s * s; i++) { int v = l == 0 ? c[i] : 0; b.put((byte) (v >> 8)).put((byte) v).put((byte) (mx[i] >> 8)).put((byte) mx[i]); }
            o[l] = b.flip();
            if (s > 1) {
                int t = s / 2; int[] m2 = new int[t * t];
                for (int r = 0; r < t; r++) for (int q = 0; q < t; q++) { int i = 2 * r * s + 2 * q; m2[r * t + q] = Math.max(Math.max(mx[i], mx[i + 1]), Math.max(mx[i + s], mx[i + s + 1])); }
                mx = m2;
            }
        }
        return o;
    }

    // Colours
    private static final float[] SNOW = {0.93f, 0.95f, 0.98f}, STONE = {0.48f, 0.47f, 0.46f}, SAND = {0.84f, 0.79f, 0.63f};

    /** Per biome: ground colour, colour of the trees, share of trees, snow cover of its own (0/1), temperature. */
    private static float[][] palette(WeatherState.Biomes bio, net.minecraft.core.Registry<Biome> reg) {
        if (bio == null) return null;
        float[][] o = new float[bio.names().length][];
        for (int i = 0; i < o.length; i++) {
            String s = bio.names()[i]; Biome b = null;
            try { b = reg.getValue(Identifier.parse(s)); } catch (RuntimeException ignored) {}
            int g = b == null ? 0x7FB05A : b.getGrassColor(0, 0), f = b == null ? 0x5F9A40 : b.getFoliageColor();
            float bt = b == null ? 0 : b.getBaseTemperature();
            boolean steppe = s.endsWith(":grove") && bt > 1; if (steppe) s = "savanna";
            float[] gr = dull(rgb(g, 0.58f)), fo = dull(rgb(s.contains("birch") ? 0x80A755 : f, 0.42f));
            float trees = 0, snow = 0;
            if (s.contains("taiga") || s.contains("grove")) { fo = rgb(0x619961, 0.33f); trees = s.contains("snowy") || s.contains("sparse") ? 0.3f : 0.65f; }
            else if (s.contains("jungle") || s.contains("dark_forest") || s.contains("mangrove")) trees = 0.9f;
            else if (s.contains("forest") || s.contains("grove") || s.contains("swamp")) trees = s.contains("sparse") || s.contains("swamp") ? 0.3f : 0.65f;
            else if (s.contains("savanna") || s.contains("wooded")) trees = steppe ? 0 : 0.2f;
            if (s.contains("desert") || s.contains("beach")) gr = SAND;
            else if (s.contains("badlands")) gr = new float[]{0.71f, 0.38f, 0.19f};
            else if (s.contains("stony") || s.contains("gravel") || s.contains("peaks") && !s.contains("frozen") && !s.contains("snow") && !s.contains("jagged")) gr = STONE;
            else if (s.contains("windswept")) gr = mix(gr, STONE, 0.4f);
            // ground of snow blocks; elsewhere snow only lies where the model has some (as near the player)
            if (bt < 0.15f && (s.endsWith("snowy_slopes") || s.endsWith("frozen_peaks") || s.endsWith("jagged_peaks") || s.endsWith("ice_spikes") || s.endsWith(":grove"))) snow = 1;
            float[] w = seaColour(s, b == null ? 0x3F76E4 : b.getWaterColor());
            o[i] = new float[]{gr[0], gr[1], gr[2], fo[0], fo[1], fo[2], trees, snow, b == null ? 2 : bt, w[0], w[1], w[2]};
        }
        return o;
    }
    /**
     * Water as chunks and Voxy show it from afar: the biome's colour, in warm seas with the sand and sea grass under
     * it, in frozen ones with ice.
     */
    private static float[] seaColour(String s, int c) {
        float[] w = {(c >> 16 & 255) / 255f * 0.97f, (c >> 8 & 255) / 255f * 0.86f, (c & 255) / 255f * 0.81f};
        if (s.endsWith("warm_ocean")) return s.contains("deep") ? w : mix(w, new float[]{0.24f, 0.32f, 0.22f}, s.contains("luke") ? 0.2f : 0.4f);
        return s.contains("frozen") ? mix(w, new float[]{0.62f, 0.73f, 0.92f}, 0.6f) : w;
    }
    private static float[] rgb(int c, float k) { return new float[]{(c >> 16 & 255) / 255f * k, (c >> 8 & 255) / 255f * k, (c & 255) / 255f * k}; }
    private static float[] dull(float[] c) { float l = 0.3f * c[0] + 0.59f * c[1] + 0.11f * c[2]; return mix(c, new float[]{l, l, l}, 0.18f); }
    private static float[] mix(float[] a, float[] b, float t) { return new float[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t}; }

    /**
     * The snow layer new chunks are generated with (0..1): where the biome is cold enough at that height, as the game
     * reckons it, and the air has not been above +1 C, where WorldWeather melts it. The model need not have any snow
     * there.
     */
    private static float generated(WeatherState.Grid g, WeatherState.Snapshot sn, float bt, float h, double x, double z) {
        if (g == null || sn == null || bt - Math.max(0, h / (float) WorldScale.k - 17) * 0.00125f >= 0.15f) return 0;
        float t = g.sample("t2", x, z) - 273.15f, d = Micro.dT(g, x, z);
        if (d == d) t += d;
        return t == t ? Math.max(0, Math.min(1, 1.5f - t)) : 0;
    }

    private static ByteBuffer colours(int size, int n, double dx, double x0, double z0, float[] h, byte[] at, float[][] pal, float[] canopy, float[] water) {
        ByteBuffer b = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder());
        WeatherState.Snapshot sn = WeatherState.latest;
        float[] ground = new float[3];
        for (int r = 0; r < n; r++) for (int c = 0; c < n; c++) {
            int i = r * n + c; double x = x0 + (c + 0.5) * dx, z = z0 + (r + 0.5) * dx;
            WeatherState.Grid g = sn == null ? null : sn.at(x, z);
            boolean sea = h[i] <= 0;
            float light = 1;
            if (g != null) {
                float cov = g.sample("cover", x, z), path = g.sample("path", x, z);
                if (cov == cov && path == path) light = 1 - VolClouds.drawn(sn, x, z) * Math.max(0, Math.min(1, cov)) * (float) (1 - Math.exp(-12 * Math.max(0, path)));
            }
            float cr, cg, cb;
            if (sea) { float[] p = at == null || pal == null ? null : pal[Math.min(pal.length - 1, at[i] & 255)]; cr = p == null ? 0.24f : p[9]; cg = p == null ? 0.40f : p[10]; cb = p == null ? 0.72f : p[11]; }
            else {
                float[] p = at == null || pal == null ? null : pal[Math.min(pal.length - 1, at[i] & 255)];
                float trees, own;
                if (p == null) {
                    // no biomes from the sidecar: from the height and the warmth of the air
                    float t = g == null ? 10 : g.sample("t2", x, z) - 273.15f; own = 0; trees = canopy != null ? 0 : h[i] > 2200 ? 0 : 0.5f;
                    float k = Math.max(0, Math.min(1, (h[i] - 2200) / 900f));
                    p = new float[]{0.28f + 0.2f * k, 0.40f + 0.07f * k, 0.18f + 0.28f * k, 0.15f, 0.25f, 0.13f, trees, t < -12 ? 1 : 0, 2};
                }
                trees = canopy != null ? Math.max(0.6f * p[6], Math.min(1, canopy[i])) : p[6]; own = Math.max(p[7], generated(g, sn, p[8], h[i], x, z));
                float snow = Math.max(own, Math.min(1, Micro.snowDepth(x, z) / 1.5f));
                float gs = 0.97f * snow, ts = 0.45f * snow;
                for (int q = 0; q < 3; q++) {
                    float a = p[q] + (SNOW[q] - p[q]) * gs, f = p[3 + q] + (SNOW[q] - p[3 + q]) * ts;
                    ground[q] = a + (f - a) * trees;
                }
                cr = ground[0]; cg = ground[1]; cb = ground[2];
            }
            int o = (r * size + c) * 4;
            b.put(o, u8(cr)).put(o + 1, u8(cg)).put(o + 2, u8(cb)).put(o + 3, u8(light));
        }
        return b;
    }
    private static byte u8(float v) { return (byte) Math.max(0, Math.min(255, Math.round(v * 255))); }
}
