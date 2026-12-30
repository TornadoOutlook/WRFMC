package dev.mcweather.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mcweather.client.ClientLightning;
import dev.mcweather.client.ClientWeather;
import dev.mcweather.client.StrikeLog;
import dev.mcweather.link.WeatherState;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LightningBoltRenderer;
import net.minecraft.client.renderer.entity.state.LightningBoltRenderState;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.util.RandomSource;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * The bolt as a real channel: it runs from the cloud base down to the strike point, tortuous (midpoint displacement,
 * a few metres of kink per tens of metres), with forked branches that die out in the air. Drawn as camera-facing
 * ribbons in three passes (violet haze, blue-white glow, white core) with additive blending; its brightness follows
 * the return strokes of the flash and the strike's peak current.
 */
@Mixin(LightningBoltRenderer.class)
public abstract class LightningBoltRendererMixin {

    /** One polyline of the channel and its width class (0 main, 1 branch, 2 twig). */
    private record Line(float[] p, int cls) {}

    @Inject(method = "submit(Lnet/minecraft/client/renderer/entity/state/LightningBoltRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/CameraRenderState;)V",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void arwen$bolt(LightningBoltRenderState st, PoseStack ps, SubmitNodeCollector col, CameraRenderState cam, CallbackInfo ci) {
        WeatherState.Snapshot s = ClientWeather.active ? ClientWeather.snap() : null;
        if (s == null) return;
        ci.cancel();
        double h = 140;
        WeatherState.Grid g = s.at(st.x, st.z);
        if (g != null) {
            float b = g.sample("base", st.x, st.z);
            if (Float.isFinite(b)) h = b - st.y;
        }
        h = Math.max(60, Math.min(400, h));
        RandomSource r = RandomSource.create(st.seed);
        List<Line> lines = build(r, (float) h);

        float cx = (float) (cam.pos.x - st.x), cy = (float) (cam.pos.y - st.y), cz = (float) (cam.pos.z - st.z);
        float dist = (float) Math.sqrt(cx * cx + (cy - h * 0.4) * (cy - h * 0.4) + cz * cz);
        float[] wfs = {Math.max(1f, dist / 600f), Math.max(1f, dist / 300f), Math.max(1f, dist / 180f)};
        float amp = StrikeLog.ampNear(st.x, st.z);
        float stroke = ClientLightning.strokeNow();
        float bri = Math.min(1.6f, (0.8f + 0.6f * stroke) * amp);
        float wAmp = (float) Math.sqrt(amp);
        float near = Math.min(1f, Math.max(0.25f, dist / 50f));

        col.submitCustomGeometry(ps, dev.mcweather.client.BoltType.TYPE, (pose, vc) -> {
            Matrix4f m = pose.pose();
            // haze, glow, core: width (blocks) per class and colour
            float[][] pass = {
                    {7.0f, 3.0f, 1.3f,   0.45f, 0.40f, 1.0f, 0.20f},
                    {1.8f, 0.9f, 0.4f,   0.66f, 0.74f, 1.0f, 0.55f},
                    {0.30f, 0.16f, 0.09f, 1.0f, 1.0f, 1.0f, 1.0f}};
            for (int pi = 0; pi < pass.length; pi++) {
                float[] q = pass[pi];
                for (Line l : lines) {
                    float fade = l.cls == 0 ? 1f : l.cls == 1 ? 0.7f : 0.45f;
                    float w = q[l.cls] * wfs[pi] * wAmp * (pi == 0 ? near : 1f);
                    float a = (float) Math.sqrt(Math.min(1f, q[6] * bri * fade));
                    ribbon(m, vc, l.p, w, q[3], q[4], q[5], a, cx, cy, cz, l.cls > 0);
                }
            }
        });
    }

    /** Main channel ground (0,0,0) to a top offset sideways, then branches off its upper 85 %, twigs off branches. */
    private static List<Line> build(RandomSource r, float h) {
        List<Line> out = new ArrayList<>();
        float tx = (r.nextFloat() - 0.5f) * 0.5f * h, tz = (r.nextFloat() - 0.5f) * 0.5f * h;
        float[] main = path(r, 0, 0, 0, tx, h, tz, 7, 0.16f);
        out.add(new Line(main, 0));
        int nb = 3 + r.nextInt(5);
        int np = main.length / 3;
        for (int i = 0; i < nb; i++) {
            int k = (int) (np * (0.15f + 0.8f * r.nextFloat()));
            k = Math.max(1, Math.min(np - 1, k));
            float x0 = main[3 * k], y0 = main[3 * k + 1], z0 = main[3 * k + 2];
            float len = (0.12f + 0.3f * r.nextFloat()) * h;
            double az = r.nextFloat() * Math.PI * 2;
            float drop = len * (0.45f + 0.4f * r.nextFloat());
            float out_ = (float) Math.sqrt(Math.max(1f, len * len - drop * drop));
            float x1 = x0 + out_ * (float) Math.cos(az), z1 = z0 + out_ * (float) Math.sin(az);
            float y1 = Math.max(2f, y0 - drop);
            float[] br = path(r, x0, y0, z0, x1, y1, z1, 5, 0.2f);
            out.add(new Line(br, 1));
            int nt = r.nextInt(3);
            int bp = br.length / 3;
            for (int j = 0; j < nt; j++) {
                int kk = Math.max(1, Math.min(bp - 2, (int) (bp * (0.2f + 0.6f * r.nextFloat()))));
                float bx = br[3 * kk], by = br[3 * kk + 1], bz = br[3 * kk + 2];
                float tl = len * (0.2f + 0.3f * r.nextFloat());
                double a2 = az + (r.nextFloat() - 0.5f) * 2.0;
                float td = tl * (0.4f + 0.4f * r.nextFloat()), to = (float) Math.sqrt(Math.max(1f, tl * tl - td * td));
                out.add(new Line(path(r, bx, by, bz, bx + to * (float) Math.cos(a2), Math.max(2f, by - td),
                        bz + to * (float) Math.sin(a2), 4, 0.22f), 2));
            }
        }
        return out;
    }

    /** Midpoint displacement between two points: 2^depth segments, each kink up to rough x the segment length. */
    private static float[] path(RandomSource r, float x0, float y0, float z0, float x1, float y1, float z1, int depth, float rough) {
        int n = 1 << depth;
        float[] p = new float[3 * (n + 1)];
        p[0] = x0; p[1] = y0; p[2] = z0;
        p[3 * n] = x1; p[3 * n + 1] = y1; p[3 * n + 2] = z1;
        for (int step = n; step > 1; step >>= 1) {
            for (int i = 0; i < n; i += step) {
                int a = i, b = i + step, mid = i + step / 2;
                float dx = p[3 * b] - p[3 * a], dy = p[3 * b + 1] - p[3 * a + 1], dz = p[3 * b + 2] - p[3 * a + 2];
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                float d = len * rough;
                p[3 * mid] = 0.5f * (p[3 * a] + p[3 * b]) + (float) r.nextGaussian() * d;
                p[3 * mid + 1] = 0.5f * (p[3 * a + 1] + p[3 * b + 1]) + (float) r.nextGaussian() * d * 0.35f;
                p[3 * mid + 2] = 0.5f * (p[3 * a + 2] + p[3 * b + 2]) + (float) r.nextGaussian() * d;
            }
        }
        return p;
    }

    /**
     * A camera-facing strip along the polyline, bright along its centre line and fading to nothing at both edges (two
     * quads per segment). The side vector at each point uses the neighbours, so segments join without notches.
     */
    private static void ribbon(Matrix4f m, VertexConsumer vc, float[] p, float w, float cr, float cg, float cb, float a,
                               float cx, float cy, float cz, boolean taper) {
        int n = p.length / 3 - 1;
        float[] side = new float[3 * (n + 1)];
        for (int i = 0; i <= n; i++) {
            int i0 = Math.max(0, i - 1), i1 = Math.min(n, i + 1);
            float dx = p[3 * i1] - p[3 * i0], dy = p[3 * i1 + 1] - p[3 * i0 + 1], dz = p[3 * i1 + 2] - p[3 * i0 + 2];
            float vx = cx - p[3 * i], vy = cy - p[3 * i + 1], vz = cz - p[3 * i + 2];
            float sx = dy * vz - dz * vy, sy = dz * vx - dx * vz, sz = dx * vy - dy * vx;
            float sl = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
            if (sl < 1e-6f) { sx = 1; sy = 0; sz = 0; sl = 1; }
            float hw = 0.5f * (taper ? w * (1f - 0.8f * i / n) : w);
            side[3 * i] = sx / sl * hw; side[3 * i + 1] = sy / sl * hw; side[3 * i + 2] = sz / sl * hw;
        }
        for (int i = 0; i < n; i++) {
            int j = i + 1;
            float aa = taper ? a * (1f - 0.5f * i / n) : a, ab = taper ? a * (1f - 0.5f * j / n) : a;
            float ax = p[3 * i], ay = p[3 * i + 1], az = p[3 * i + 2];
            float bx = p[3 * j], by = p[3 * j + 1], bz = p[3 * j + 2];
            for (int sgn = -1; sgn <= 1; sgn += 2) {
                vc.addVertex(m, ax, ay, az).setColor(cr, cg, cb, aa);
                vc.addVertex(m, ax + sgn * side[3 * i], ay + sgn * side[3 * i + 1], az + sgn * side[3 * i + 2]).setColor(cr, cg, cb, 0f);
                vc.addVertex(m, bx + sgn * side[3 * j], by + sgn * side[3 * j + 1], bz + sgn * side[3 * j + 2]).setColor(cr, cg, cb, 0f);
                vc.addVertex(m, bx, by, bz).setColor(cr, cg, cb, ab);
            }
        }
    }
}
