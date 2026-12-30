package dev.mcweather.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mcweather.link.WeatherState;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * Debug view: paints the top of every ground block around the player in the colour of one weather variable (the
 * weather map's layers and palettes), with the colour table across the top of the screen.
 */
public final class DebugColours {
    private DebugColours() {}

    static WeatherMapScreen.Layer layer;
    private static final int R = 96, N = 2 * R + 1, NONE = 0xFF303030;
    private static final int[] COL = new int[N * N];
    private static final float[] TOP = new float[N * N];
    private static int cx, cz, refresh;
    private static boolean ready;
    private static float vmin, vmax;

    static void set(WeatherMapScreen.Layer l) { layer = l; ready = false; refresh = 0; }

    /** Layer by enum name or by its map label (spaces as _), any case; null if none. */
    static WeatherMapScreen.Layer find(String s) {
        for (var l : WeatherMapScreen.Layer.values())
            if (l.name().equalsIgnoreCase(s) || l.label.replace(' ', '_').equalsIgnoreCase(s)) return l;
        return null;
    }

    static void tick(Minecraft mc) {
        if (layer == null || mc.level == null || mc.player == null) return;
        if (refresh-- > 0) return;
        refresh = 20;
        ClientLevel lv = mc.level;
        cx = mc.player.getBlockX(); cz = mc.player.getBlockZ();
        WeatherState.Snapshot s = WeatherState.latest;
        WeatherState.Grid syn = WeatherState.synoptic;
        boolean wide = WeatherMapScreen.wide(layer);
        net.minecraft.core.BlockPos.MutableBlockPos mp = new net.minecraft.core.BlockPos.MutableBlockPos();
        float mn = Float.POSITIVE_INFINITY, mx = Float.NEGATIVE_INFINITY;
        for (int k = 0; k < N; k++)
            for (int i = 0; i < N; i++) {
                int x = cx - R + i, z = cz - R + k, a = k * N + i;
                if (!lv.hasChunk(x >> 4, z >> 4)) { COL[a] = 0; continue; }
                TOP[a] = surface(lv, mp, x, z);
                WeatherState.Grid g = wide ? (syn != null && syn.contains(x + 0.5, z + 0.5) ? syn : null)
                        : s != null ? s.at(x + 0.5, z + 0.5) : null;
                float v = g == null && !worldLayer(layer) ? Float.NaN : WeatherMapScreen.value(g, layer, x + 0.5, z + 0.5);
                if (!Float.isNaN(v)) { mn = Math.min(mn, v); mx = Math.max(mx, v); }
                int c = WeatherMapScreen.colour(layer, v);
                COL[a] = (c >>> 24) == 0 ? NONE : c | 0xFF000000;
            }
        vmin = mn; vmax = mx;
        ready = true;
    }

    private static float surface(ClientLevel lv, net.minecraft.core.BlockPos.MutableBlockPos mp, int x, int z) {
        int hw = lv.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
        var st = lv.getBlockState(mp.set(x, hw - 1, z));
        if (st.blocksMotion() || st.getBlock() instanceof net.minecraft.world.level.block.SnowLayerBlock) {
            var sh = st.getShape(lv, mp);
            if (!sh.isEmpty()) return hw - 1 + (float) sh.max(net.minecraft.core.Direction.Axis.Y);
        }
        return lv.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
    }

    /** Layers read from the world's own maps, not the model grid. */
    private static boolean worldLayer(WeatherMapScreen.Layer l) {
        return l == WeatherMapScreen.Layer.MAXWIND || l == WeatherMapScreen.Layer.SNOWH
                || l == WeatherMapScreen.Layer.HAIL || l == WeatherMapScreen.Layer.FLOOD || l == WeatherMapScreen.Layer.FLOODV;
    }

    /** From the weather pass (WeatherEffectRendererMixin), camera-relative. */
    public static void render(MultiBufferSource buffers, Vec3 cam) {
        if (layer == null || !ready) return;
        VertexConsumer vc = buffers.getBuffer(RenderTypes.debugQuads());
        final float e = 0.015f;
        for (int k = 0; k < N; k++)
            for (int i = 0; i < N; i++) {
                int a = k * N + i, c = COL[a];
                if ((c >>> 24) == 0) continue;
                float x = (float) (cx - R + i - cam.x), z = (float) (cz - R + k - cam.z);
                float t = TOP[a], y = (float) (t + e - cam.y);
                vc.addVertex(x, y, z).setColor(c);
                vc.addVertex(x, y, z + 1).setColor(c);
                vc.addVertex(x + 1, y, z + 1).setColor(c);
                vc.addVertex(x + 1, y, z).setColor(c);
                int cs = shade(c, 0.86f), cw = shade(c, 0.74f);
                side(vc, a, i, k, 1, 0, t, x + 1 + e, z, x + 1 + e, z + 1, cw, cam);
                side(vc, a, i, k, -1, 0, t, x - e, z, x - e, z + 1, cw, cam);
                side(vc, a, i, k, 0, 1, t, x, z + 1 + e, x + 1, z + 1 + e, cs, cam);
                side(vc, a, i, k, 0, -1, t, x, z - e, x + 1, z - e, cs, cam);
            }
    }

    private static void side(VertexConsumer vc, int a, int i, int k, int di, int dk, float t,
                             float x0, float z0, float x1, float z1, int c, Vec3 cam) {
        int ni = i + di, nk = k + dk;
        if (ni < 0 || nk < 0 || ni >= N || nk >= N) return;
        int b = nk * N + ni;
        if ((COL[b] >>> 24) == 0) return;
        float nt = TOP[b];
        if (nt >= t) return;
        float y0 = (float) (nt - cam.y), y1 = (float) (t + 0.015f - cam.y);
        vc.addVertex(x0, y1, z0).setColor(c);
        vc.addVertex(x1, y1, z1).setColor(c);
        vc.addVertex(x1, y0, z1).setColor(c);
        vc.addVertex(x0, y0, z0).setColor(c);
    }

    private static int shade(int c, float f) {
        int r = (int) (((c >> 16) & 255) * f), g = (int) (((c >> 8) & 255) * f), b = (int) ((c & 255) * f);
        return c & 0xFF000000 | r << 16 | g << 8 | b;
    }

    /** The colour table across the top of the screen: title, unit, scale ticks, and what lies around the player. */
    static void renderHud(GuiGraphics g, DeltaTracker dt) {
        if (layer == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        Font f = mc.font;
        int w = Math.min(320, g.guiWidth() - 40), x0 = (g.guiWidth() - w) / 2, y0 = 16, h = 10;
        float lo = WeatherMapScreen.lo(layer), hi = WeatherMapScreen.hi(layer);
        g.fill(x0 - 4, 2, x0 + w + 4, y0 + h + 14, 0x90000000);
        String t = layer.title + (layer.unit.isEmpty() ? "" : " (" + layer.unit + ")");
        g.drawString(f, t, x0, 5, 0xFFFFFFFF);
        for (int i = 0; i < w; i++) {
            float v = lo + (hi - lo) * (i + 0.5f) / w;
            int c = WeatherMapScreen.colour(layer, v);
            g.fill(x0 + i, y0, x0 + i + 1, y0 + h, (c >>> 24) == 0 ? 0xFF303030 : c | 0xFF000000);
        }
        for (int j = 0; j <= 4; j++) {
            float v = lo + (hi - lo) * j / 4;
            int px = x0 + (w - 1) * j / 4;
            g.fill(px, y0 + h, px + 1, y0 + h + 3, 0xFFFFFFFF);
            String s = num(v);
            int sw = f.width(s);
            g.drawString(f, s, Math.max(x0 - 2, Math.min(x0 + w + 2 - sw, px - sw / 2)), y0 + h + 4, 0xFFE0E0E0);
        }
        String here = ready && vmin <= vmax ? "here " + num(vmin) + " .. " + num(vmax) : "no data here";
        g.drawString(f, here, x0 + w - f.width(here), 5, 0xFFB0B0B0);
    }

    private static String num(float v) {
        float a = Math.abs(v);
        return a >= 100 || v == Math.rint(v) ? String.valueOf(Math.round(v)) : a >= 10 ? "%.1f".formatted(v) : "%.2f".formatted(v);
    }
}
