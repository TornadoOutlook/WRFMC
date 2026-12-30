package dev.mcweather.client;

import com.mojang.blaze3d.buffers.GpuBuffer;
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
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Rain as single drops in the air (core/rain): thin faint streaks along each drop's own path, all driven by the same
 * wind and its gusts, with veils of finer rain behind them, bursts on the ground and spray in a gale.
 */
public final class RainDrops {
    private RainDrops() {}

    static final RenderPipeline PIPELINE = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/rain"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/rain"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/rain"))
            .withSampler("Ground")
            .withUniform("Rain", UniformType.UNIFORM_BUFFER)
            .withBlend(BlendFunction.TRANSLUCENT)
            .withDepthWrite(false)
            .withDepthTestFunction(DepthTestFunction.LEQUAL_DEPTH_TEST)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
            .build();
    private static final int N = 128, STRIP = 16;
    private static Boolean valid;
    private static MappableRingBuffer ubo;
    private static GpuTexture tex;
    private static GpuTextureView view;
    private static final ByteBuffer GROUND = ByteBuffer.allocateDirect(2 * N * N * 4).order(ByteOrder.nativeOrder());
    private static ClientLevel level;
    private static int strip, gx, gz;
    private static boolean dirty;
    /** Water on the leaves 0-1: they hold the first minutes of rain back, and drip on after the last. */
    private static float canopy;
    private static double dx, dy, dz, time;
    private static Vec3 last;
    private static final float[] vel = new float[3];

    /** Whether the drops are drawn (then vanilla's blue splash squares are not needed). */
    public static boolean on() { return Boolean.TRUE.equals(valid) && ClientWeather.active; }

    private static float n1(double x, int s) {
        long i = (long) Math.floor(x); double f = x - i; f = f * f * (3 - 2 * f);
        return (float) (r(i, s) * (1 - f) + r(i + 1, s) * f);
    }
    private static double r(long i, int s) {
        long h = (i * 0x9E3779B97F4A7C15L) ^ (s * 0xC2B2AE3D27D4EB4FL); h = (h ^ h >>> 30) * 0xBF58476D1CE4E5B9L;
        return ((h ^ h >>> 31) & 0xFFFFFF) / (double) 0x1000000 * 2 - 1;
    }

    /**
     * One strip of the ground map a tick: what stands highest in each column, lamp light there, and whether it is
     * water.
     */
    static void tick(Minecraft mc) {
        if (mc.level == null || !ClientWeather.active || mc.gameRenderer == null || mc.isPaused()) return;
        float r = ClientWeather.rainRate ;
        canopy = r > 0.05f ? Math.min(1f, canopy + Math.min(1f, r / 15f) / (30 * 20)) : canopy * 0.9985f;      // full in 30 s of heavy rain; half gone in 23 s
        if (r < 0.02f && canopy < 0.02f) return;
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        int x = (int) Math.floor(c.x), z = (int) Math.floor(c.z);
        boolean all = level != mc.level || Math.abs(x - gx) > 24 || Math.abs(z - gz) > 24;
        level = mc.level; gx = x; gz = z;
        for (int s = 0; s < (all ? N / STRIP : 1); s++) { fill(c, strip); strip = (strip + 1) % (N / STRIP); }
        dirty = true;
    }

    private static void fill(Vec3 c, int s) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int x0 = gx - N / 2, z0 = gz - N / 2, cy = (int) Math.floor(c.y);
        for (int j = 0; j < N; j++) {
            int z = z0 + j;
            if (Math.floorMod(z, N) / STRIP != s) continue;
            for (int i = 0; i < N; i++) {
                int x = x0 + i, y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                float h = y; int lamp = 0, water = 0;
                if (Math.abs(i - N / 2) < 20 && Math.abs(j - N / 2) < 20) {
                    BlockState b = level.getBlockState(p.set(x, y - 1, z));
                    if (!b.getFluidState().isEmpty()) { water = 255; h = y - 1 + b.getFluidState().getHeight(level, p); }
                    else { double m = b.getCollisionShape(level, p).max(net.minecraft.core.Direction.Axis.Y); if (m > 0 && m < 1) h = y - 1 + (float) m; }
                    lamp = level.getBrightness(LightLayer.BLOCK, p.set(x, Math.max(y, Math.min(cy, y + 8)), z)) * 17;
                }
                // under a tree: the ground without the leaves, and the lowest leaf over it
                int solid = 0, low = 0;
                if (Math.abs(i - N / 2) < 40 && Math.abs(j - N / 2) < 40 && level.getBlockState(p.set(x, y - 1, z)).is(BlockTags.LEAVES)) {
                    int q = y - 1, leaf = q;
                    for (; q > y - 48; q--) {
                        BlockState b = level.getBlockState(p.set(x, q, z));
                        if (b.is(BlockTags.LEAVES)) leaf = q; else if (b.blocksMotion() || !b.getFluidState().isEmpty()) break;
                    }
                    solid = (q + 1 + 512) * 32; low = q + 1 < leaf ? (leaf + 512) * 32 : solid;
                } else solid = Math.max(0, Math.min(65535, Math.round((h + 512) * 32)));
                int v = Math.max(0, Math.min(65535, Math.round((h + 512) * 32)));
                int a = (Math.floorMod(z, N) * 2 * N + Math.floorMod(x, N)) * 4, u = a + N * 4;
                GROUND.put(u, (byte) solid).put(u + 1, (byte) (solid >> 8)).put(u + 2, (byte) low).put(u + 3, (byte) (low >> 8));
                GROUND.put(a, (byte) v).put(a + 1, (byte) (v >> 8)).put(a + 2, (byte) lamp).put(a + 3, (byte) water);
            }
        }
    }

    /** Draws the rain; false if the pipeline does not work here (the texture columns are drawn instead). show: 0-1. */
    static boolean draw(Vec3 cam, float wx, float wz, float gust, float rain, float show, double dt) {
        if (show * rain < 0.02f && canopy < 0.02f) return true;
        if (Boolean.FALSE.equals(valid)) return false;
        Minecraft mc = Minecraft.getInstance();
        GpuDevice dev = RenderSystem.getDevice();
        if (valid == null) {
            try { valid = dev.precompilePipeline(PIPELINE).isValid(); }
            catch (Throwable t) { valid = false; ArwenWeather.LOG.warn("rain pipeline", t); }
            ArwenWeather.LOG.info(valid ? "rain drops on" : "rain drops unavailable, using rain columns");
            if (!valid) return false;
        }
        if (level != mc.level) tick(mc);
        if (level == null) return true;
        CommandEncoder enc = dev.createCommandEncoder();
        if (tex == null) {
            tex = dev.createTexture(() -> "arwen rain ground", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, TextureFormat.RGBA8, 2 * N, N, 1, 1);
            view = dev.createTextureView(tex);
            ubo = new MappableRingBuffer(() -> "arwen rain", 130, RainLook.BYTES);
            dirty = true;
        }
        if (dirty) { GROUND.clear(); enc.writeToTexture(tex, GROUND, NativeImage.Format.RGBA, 0, 0, 0, 0, 2 * N, N); dirty = false; }

        // gusts: all the rain swings and quickens together, over a second or three; the direction wanders a little
        time += dt;
        float swell = 0.65f * n1(time / 2.7, 1) + 0.45f * n1(time / 0.95, 2);
        float k = Math.max(0.3f, 1f + gust * 1.1f * swell);
        double turn = Math.toRadians(5 + 5 * gust) * n1(time / 3.6, 3), co = Math.cos(turn), si = Math.sin(turn);
        float vx = (float) (wx * co - wz * si) * k, vz = (float) (wx * si + wz * co) * k;
        ParticleStatus ps = mc.options.particles().get();
        RainLook look = RainLook.of(rain, (float) Math.hypot(vx, vz), gust, show * (ps == ParticleStatus.ALL ? 1f : ps == ParticleStatus.DECREASED ? 0.6f : 0.3f),
                canopy * canopy * Math.min(1f, (0.18f + 0.6f * PrecipRender.ss(1f, 25f, rain * show)) * Math.max(0.6f, k)));
        dx += vx * dt; dy += look.fall() * dt; dz += vz * dt;
        // the camera's own motion slants the streaks too (running into the rain); a teleport does not
        if (last != null && dt > 1e-4) {
            double[] d = {(cam.x - last.x) / dt, (cam.y - last.y) / dt, (cam.z - last.z) / dt};
            boolean jump = Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]) > 150;
            for (int i = 0; i < 3; i++) vel[i] += ((jump ? 0 : (float) d[i]) - vel[i]) * (float) Math.min(1, dt * 12);
        }
        last = cam;

        // the drops pass on the light of the sky they hang under: the open-air fog colour, which is that sky's grey
        int fog = FogTint.argb;
        float lr = ARGB.red(fog) / 255f, lg = ARGB.green(fog) / 255f, lb = ARGB.blue(fog) / 255f, y = 0.3f * lr + 0.6f * lg + 0.1f * lb;
        lr = Math.min(1f, (lr * 0.5f + y * 0.5f) * 1.26f + 0.03f); lg = Math.min(1f, (lg * 0.5f + y * 0.5f) * 1.26f + 0.03f); lb = Math.min(1f, (lb * 0.5f + y * 0.5f) * 1.28f + 0.035f);

        RenderTarget weather = mc.levelRenderer.getWeatherTarget(), main = mc.getMainRenderTarget(), target = weather != null ? weather : main;
        Matrix4f vp = new Matrix4f(VolClouds.PROJ).mul(VolClouds.VIEW);
        try (GpuBuffer.MappedView mv = enc.mapBuffer(ubo.currentBuffer(), false, true)) {
            look.fill(mv.data(), vp, cam.x, cam.y, cam.z, vel, main.height, vx, vz, dx, dy, dz, time, lr, lg, lb, 0f);
        }
        GpuTextureView col = RenderSystem.outputColorTextureOverride != null ? RenderSystem.outputColorTextureOverride : target.getColorTextureView();
        GpuTextureView dep = RenderSystem.outputDepthTextureOverride != null ? RenderSystem.outputDepthTextureOverride : target.getDepthTextureView();
        try (RenderPass p = enc.createRenderPass(() -> "ArWen rain", col, OptionalInt.empty(), dep, OptionalDouble.empty())) {
            p.setPipeline(PIPELINE);
            p.setUniform("Rain", ubo.currentBuffer());
            p.bindTexture("Ground", view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            p.draw(0, look.quads() * 6);
        }
        ubo.rotate();
        return true;
    }

    /** The open-air fog colour of this frame (set by the fog colour hook). */
    public static final class FogTint { public static volatile int argb = 0xFF8C9298; }
}
