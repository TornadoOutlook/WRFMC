package dev.mcweather.client;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Clouds from the model instead of vanilla's texture: every CELL-block column is cloudy where clumpy noise falls
 * below the model's cover, and spans the model's cloud base..top.
 */
public final class ModelClouds {
    private ModelClouds() {}

    static final int CELL = 16;
    static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/clouds"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/clouds"))
            .withBlend(BlendFunction.TRANSLUCENT)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS)
            .build();

    /** A built mesh: vertices relative to (ox, oz) world, y absolute minus oy; built with drift (ax, az). */
    record Mesh(ByteBuffer data, int quads, double ox, double oy, double oz, double ax, double az, WeatherState.Snapshot snap, int radius) {}

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-clouds"); t.setDaemon(true); t.setPriority(Thread.MIN_PRIORITY); return t;
    });
    private static final AtomicReference<Mesh> ready = new AtomicReference<>();
    private static volatile boolean building;
    private static Mesh mesh;
    private static GpuBuffer vbuf;
    private static long lastBuild;
    /** Accumulated cloud drift in blocks (pattern frame), and the last frame time. */
    private static double ax, az;
    private static long lastNanos;
    private static WeatherState.Snapshot driftSnap, oldSnap;
    private static double snapAx, snapAz, oldAx, oldAz;
    static boolean devDrift;
    static double[] driftAt(WeatherState.Snapshot s) {
        return s == driftSnap ? new double[]{snapAx, snapAz} : s == oldSnap ? new double[]{oldAx, oldAz} : null;
    }
    public static volatile float cwx, cwz;
    /** Drift of the drawn clouds since the snapshot arrived (blocks): model point = world point - this. */
    static double[] driftNow(WeatherState.Snapshot s) { return s == driftSnap ? new double[]{ax - snapAx, az - snapAz} : new double[]{0, 0}; }

    /** Draw. Returns false when there is no model to draw (vanilla clouds then render). */
    public static boolean render(int color, Vec3 cam) {
        WeatherState.Snapshot s = ClientWeather.snap();
        if (s == null) return false;
        long now = System.nanoTime();
        double dt = lastNanos == 0 ? 0 : Math.min(0.5, (now - lastNanos) / 1e9);
        lastNanos = now;
        drift(s, cam, dt);
        if (s != driftSnap) { oldSnap = driftSnap; oldAx = snapAx; oldAz = snapAz; driftSnap = s;
            double a = DevShots.ON ? 0 : ahead(s) / (WorldScale.h > 0 ? WorldScale.h : 1.0); snapAx = ax + cwx * a; snapAz = az + cwz * a; }
        FarTerrain.blend();
        // camera inside a cloud: the fog is a white wall a block or two away, so the cloud pass would show nothing
        if (ClientWeather.cloudIn > 0.97f) return true;
        if (VolClouds.render(s, color, cam, ax, az)) return true;

        Mesh m = ready.getAndSet(null);
        if (m != null) {
            if (vbuf != null) vbuf.close();
            vbuf = m.quads > 0 ? RenderSystem.getDevice().createBuffer(() -> "arwen clouds", GpuBuffer.USAGE_VERTEX, m.data) : null;
            mesh = m;
        }
        int radius = Math.min(2048, Minecraft.getInstance().options.cloudRange().get() * 16);
        boolean moved = mesh == null || Math.hypot(cam.x - mesh.ox, cam.z - mesh.oz) > 256 || radius != mesh.radius;
        boolean fresh = mesh == null || mesh.snap != s;
        if (!building && (moved || (fresh && now - lastBuild > 2_000_000_000L))) {
            building = true; lastBuild = now;
            final double bx = Math.floor(cam.x), bz = Math.floor(cam.z), dax = snapAx, daz = snapAz;
            EXEC.execute(() -> {
                try { ready.set(build(s, bx, bz, dax, daz, radius)); }
                catch (Throwable t) { dev.mcweather.ArwenWeather.LOG.warn("cloud mesh failed", t); }
                finally { building = false; }
            });
        }
        if (mesh == null || vbuf == null || mesh.quads == 0) return true;

        Vector3f off = new Vector3f((float) (mesh.ox + (ax - mesh.ax) - cam.x), (float) (mesh.oy - cam.y), (float) (mesh.oz + (az - mesh.az) - cam.z));
        GpuBufferSlice tr = RenderSystem.getDynamicUniforms()
                .writeTransform(RenderSystem.getModelViewMatrix(), ARGB.vector4fFromARGB32(color), off, new Matrix4f());
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        RenderTarget ct = Minecraft.getInstance().levelRenderer.getCloudsTarget();
        GpuTextureView col = ct != null ? ct.getColorTextureView() : main.getColorTextureView();
        GpuTextureView dep = ct != null ? ct.getDepthTextureView() : main.getDepthTextureView();
        RenderSystem.AutoStorageIndexBuffer ib = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
        GpuBuffer idx = ib.getBuffer(6 * mesh.quads);
        try (RenderPass p = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(() -> "ArWen clouds", col, OptionalInt.empty(), dep, OptionalDouble.empty())) {
            p.setPipeline(PIPELINE);
            RenderSystem.bindDefaultUniforms(p);
            p.setUniform("DynamicTransforms", tr);
            p.setVertexBuffer(0, vbuf);
            p.setIndexBuffer(idx, ib.type());
            p.drawIndexed(0, 0, 6 * mesh.quads, 1);
        }
        return true;
    }

    /** Integrate the pattern drift with the cloud-layer wind at the camera, in model time. */
    private static void drift(WeatherState.Snapshot s, Vec3 cam, double dt) {
        if (DevShots.ON && devDrift) { double q = 20 * dt / (WorldScale.h > 0 ? WorldScale.h : 1.0); ax += 12 * q; az -= 7 * q; return; }
        if (DevShots.ON) return;
        WeatherState.Grid g = s.at(cam.x, cam.z);
        if (g == null) return;
        float ux = g.sample("cwx", cam.x, cam.z), uz = g.sample("cwz", cam.x, cam.z);
        if (!Float.isFinite(ux) || !Float.isFinite(uz)) {
            ux = 1.5f * ClientWeather.nz(g.sample("wx", cam.x, cam.z));
            uz = 1.5f * ClientWeather.nz(g.sample("wz", cam.x, cam.z));
        }
        cwx += (ux - cwx) * 0.02f; cwz += (uz - cwz) * 0.02f;
        double dT = modelStep(s, dt);
        double h = WorldScale.h > 0 ? WorldScale.h : 1.0;
        ax += cwx * dT / h; az += cwz * dT / h;
    }

    /**
     * The clouds' own model clock (s). The model runs in bursts (2x, 14x, a stop while it exports or steps slowly),
     * and clouds that keep pace with it lurch and freeze.
     */
    private static double clockT = Double.NaN, clockSpeed, pace = Double.NaN, far;   // far 0-1: the model changed speed for good, catch up faster
    private static WeatherState.Snapshot clockSnap;
    private static final double PULL = 0.06, PULL_FAR = 0.06;
    private static double modelStep(WeatherState.Snapshot s, double dt) {
        long now = System.nanoTime();
        if (clockSnap != null && s != clockSnap) {
            double dm = s.modelSeconds() - clockSnap.modelSeconds(), dw = (s.receivedNanos() - clockSnap.receivedNanos()) * 1e-9;
            if (dm > 0 && dw > 0.2 && dm / dw < 2000) pace = Double.isNaN(pace) ? dm / dw : pace + (dm / dw - pace) * (1 - Math.exp(-dw / (25 - 17 * far)));
        }
        clockSnap = s;
        double avg = Double.isFinite(pace) ? pace : Double.isFinite(WeatherState.achieved) && WeatherState.achieved > 0 ? WeatherState.achieved : 1.0;
        double since = (now - s.receivedNanos()) * 1e-9, target = s.modelSeconds() + avg * Math.min(10.0, since);
        if (!Double.isFinite(clockT) || Math.abs(target - clockT) > 900) { clockT = target; clockSpeed = avg; far = 0; return 0; }
        // no word from the sidecar for long (closed, paused): the clouds ease to a stop
        boolean gone = since > 25 && WeatherState.lastTimeNanos != 0 && now - WeatherState.lastTimeNanos > 15_000_000_000L;
        double d = Math.min(dt, 0.1);
        far += (Math.clamp((Math.abs(target - clockT) - 40) / 120, 0.0, 1.0) - far) * Math.min(1, d / 2);
        double pull = PULL + PULL_FAR * far;
        if (gone) clockSpeed -= clockSpeed * 0.3 * d;
        else clockSpeed = Math.max(0.2 * avg, clockSpeed + (pull * pull * (target - clockT) + 2 * pull * (avg - clockSpeed)) * d);
        double step = clockSpeed * dt;
        clockT += step;
        return step;
    }
    /** Model seconds a snapshot is ahead of what is drawn (negative: behind). */
    private static double ahead(WeatherState.Snapshot s) { double a = s.modelSeconds() - clockT; return Double.isFinite(a) ? Math.clamp(a, -900.0, 900.0) : 0; }
    static double clockSpeed() { return clockSpeed; }

    // Mesh

    private static float hash(int x, int z) {
        int h = x * 374761393 + z * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        return ((h ^ (h >>> 16)) & 0xFFFFFF) / (float) 0x1000000;
    }

    private static float smooth(double x, double z) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        float fx = (float) (x - ix), fz = (float) (z - iz);
        fx = fx * fx * (3 - 2 * fx); fz = fz * fz * (3 - 2 * fz);
        float a = hash(ix, iz), b = hash(ix + 1, iz), c = hash(ix, iz + 1), d = hash(ix + 1, iz + 1);
        return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fz;
    }

    /** Clumpy noise in 0..1, roughly uniform, in pattern cells. */
    static float noise(int i, int j) {
        float v = 0.5f * smooth(i / 6.0, j / 6.0) + 0.3f * smooth(i / 2.5 + 31.7, j / 2.5 - 11.3) + 0.2f * hash(i, j);
        // stretch the bell toward uniform so the cloudy fraction tracks the model cover
        v = (v - 0.5f) * 2.1f + 0.5f;
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    /** Nearest finite value of a field around (x, z) (cloud base/top are NaN where clear). */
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

    static Mesh build(WeatherState.Snapshot s, double ox, double oz, double dax, double daz, int radius) {
        int R = Math.max(4, radius / CELL);
        int N = 2 * R + 1;
        // pattern cell (i, j) covers world x in [ox + dax' + i*CELL ...): align the pattern grid to the drift frame
        double fx = Math.floorMod((long) Math.floor(ox - dax), CELL), fz = Math.floorMod((long) Math.floor(oz - daz), CELL);
        double gx0 = ox - fx - R * CELL, gz0 = oz - fz - R * CELL;           // world x of column 0's west edge
        int pi0 = (int) Math.floor((gx0 - dax) / CELL), pj0 = (int) Math.floor((gz0 - daz) / CELL);
        float[] lo = new float[N * N], hi = new float[N * N], bot = new float[N * N], alp = new float[N * N];
        double oy = s.seaY();
        int cloudy = 0;
        for (int j = 0; j < N; j++)
            for (int i = 0; i < N; i++) {
                int k = j * N + i;
                lo[k] = Float.NaN;
                double di = i - R, dj = j - R;
                if (di * di + dj * dj > (double) R * R) continue;
                double x = gx0 + (i + 0.5) * CELL, z = gz0 + (j + 0.5) * CELL;
                WeatherState.Grid g = s.at(x, z);
                if (g == null) continue;
                float cover = g.sample("cover", x, z) * VolClouds.drawn(s, x, z);
                if (!(cover > 0.02f)) continue;
                float nz = noise(pi0 + i, pj0 + j);
                if (nz >= Math.min(1f, cover * 1.05f)) continue;
                float b = nearest(g, "base", x, z), t = nearest(g, "top", x, z);
                if (!Float.isFinite(b) || !Float.isFinite(t)) continue;
                float path = g.sample("path", x, z);
                if (!Float.isFinite(path)) path = (float) (-0.02 * Math.log(Math.max(1e-3, 1 - cover)));
                float rain = CloudSettings.rainOff ? 0 : Math.max(0, ClientWeather.nz(g.sample("rain", x, z))) + Math.max(0, ClientWeather.nz(g.sample("snow", x, z)));
                // lumpy: towers rise where the noise is deep below the cover threshold
                float depth = (cover - nz) / Math.max(0.05f, cover);
                float thick = Math.max(3f, t - b);
                t = b + thick * (0.55f + 0.45f * Math.min(1f, depth * 1.6f));
                b += thick * 0.08f * hash(pi0 + i + 7, pj0 + j - 3);
                lo[k] = (float) (b - oy); hi[k] = (float) (Math.max(b + 2, t) - oy);
                float shade = 0.28f + 0.55f * (float) Math.exp(-path / 0.4);
                shade *= 1f - 0.35f * Math.min(1f, rain / 10f);
                bot[k] = shade;
                alp[k] = 0.35f + 0.65f * Math.min(1f, path / 0.06f);
                cloudy++;
            }
        ByteBuffer bb = ByteBuffer.allocateDirect(Math.max(1, cloudy) * 6 * 4 * 16).order(ByteOrder.nativeOrder());
        int quads = 0;
        // far to near roughly helps translucent blending
        for (int ring = R; ring >= 0; ring--) {
            for (int j = R - ring; j <= R + ring; j++)
                for (int i = R - ring; i <= R + ring; i++) {
                    if (Math.max(Math.abs(i - R), Math.abs(j - R)) != ring) continue;
                    int k = j * N + i;
                    if (!Float.isFinite(lo[k])) continue;
                    if (bb.remaining() < 6 * 4 * 16) bb = grow(bb);
                    quads += cell(bb, i, j, N, lo, hi, bot, alp, (float) (gx0 - ox), (float) (gz0 - oz));
                }
        }
        bb.flip();
        return new Mesh(bb, quads, ox, oy, oz, dax, daz, s, radius);
    }

    private static ByteBuffer grow(ByteBuffer b) {
        ByteBuffer n = ByteBuffer.allocateDirect(b.capacity() * 2).order(ByteOrder.nativeOrder());
        b.flip(); n.put(b); return n;
    }

    private static final int[][] DIRS = {{0, -1}, {0, 1}, {-1, 0}, {1, 0}};
    private static final float[] SIDE = {0.86f, 0.80f, 0.92f, 0.88f};

    private static int cell(ByteBuffer bb, int i, int j, int N, float[] lo, float[] hi, float[] bot, float[] alp, float bx, float bz) {
        int k = j * N + i, q = 0;
        float x0 = bx + i * CELL, x1 = x0 + CELL, z0 = bz + j * CELL, z1 = z0 + CELL;
        float b = lo[k], t = hi[k], sb = bot[k], a = alp[k];
        int cb = col(sb, a), ctop = col(1f, a);
        quad(bb, x0, b, z0, cb, x1, b, z0, cb, x1, b, z1, cb, x0, b, z1, cb); q++;
        quad(bb, x0, t, z0, ctop, x0, t, z1, ctop, x1, t, z1, ctop, x1, t, z0, ctop); q++;
        for (int d = 0; d < 4; d++) {
            int ni = i + DIRS[d][0], nj = j + DIRS[d][1];
            float nb = Float.NaN, nt = Float.NaN;
            if (ni >= 0 && nj >= 0 && ni < N && nj < N && Float.isFinite(lo[nj * N + ni])) { nb = lo[nj * N + ni]; nt = hi[nj * N + ni]; }
            if (!Float.isFinite(nb)) q += side(bb, d, x0, x1, z0, z1, b, t, b, t, sb, a);
            else {
                if (nt < t) q += side(bb, d, x0, x1, z0, z1, Math.max(b, nt), t, b, t, sb, a);
                if (nb > b) q += side(bb, d, x0, x1, z0, z1, b, Math.min(t, nb), b, t, sb, a);
            }
        }
        return q;
    }

    private static int side(ByteBuffer bb, int d, float x0, float x1, float z0, float z1, float y0, float y1, float b, float t, float sb, float a) {
        if (y1 - y0 < 0.25f) return 0;
        float f = SIDE[d], span = Math.max(1f, t - b);
        float s0 = f * (sb + (1f - sb) * (float) Math.pow((y0 - b) / span, 0.7));
        float s1 = f * (sb + (1f - sb) * (float) Math.pow((y1 - b) / span, 0.7));
        int c0 = col(s0, a), c1 = col(s1, a);
        switch (d) {
            case 0 -> quad(bb, x0, y0, z0, c0, x0, y1, z0, c1, x1, y1, z0, c1, x1, y0, z0, c0);
            case 1 -> quad(bb, x1, y0, z1, c0, x1, y1, z1, c1, x0, y1, z1, c1, x0, y0, z1, c0);
            case 2 -> quad(bb, x0, y0, z1, c0, x0, y1, z1, c1, x0, y1, z0, c1, x0, y0, z0, c0);
            default -> quad(bb, x1, y0, z0, c0, x1, y1, z0, c1, x1, y1, z1, c1, x1, y0, z1, c0);
        }
        return 1;
    }

    /** RGBA bytes (memory order R, G, B, A) packed for putInt in native order. */
    private static int col(float s, float a) {
        int v = Math.max(0, Math.min(255, Math.round(s * 255))), al = Math.max(0, Math.min(255, Math.round(a * 255)));
        int r = v, g = v, b = Math.min(255, v + (int) ((1 - s) * 10));
        return ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN ? (al << 24) | (b << 16) | (g << 8) | r : (r << 24) | (g << 16) | (b << 8) | al;
    }

    private static void quad(ByteBuffer bb, float ax, float ay, float az, int ca, float bx, float by, float bz, int cb,
                             float cx, float cy, float cz, int cc, float dx, float dy, float dz, int cd) {
        bb.putFloat(ax).putFloat(ay).putFloat(az).putInt(ca);
        bb.putFloat(bx).putFloat(by).putFloat(bz).putInt(cb);
        bb.putFloat(cx).putFloat(cy).putFloat(cz).putInt(cc);
        bb.putFloat(dx).putFloat(dy).putFloat(dz).putInt(cd);
    }
}
