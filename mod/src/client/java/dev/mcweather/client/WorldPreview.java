package dev.mcweather.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.mcweather.ArwenWeather;
import dev.mcweather.synop.Continent;
import dev.mcweather.synop.Land;
import dev.mcweather.synop.Spawn;
import dev.mcweather.synop.Steer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** Map of the continents a world of type ArWen will have, for the world creation screens. */
public final class WorldPreview {
    private WorldPreview() {}
    private record Key(long seed, int[] p, double lat, int version) {
        boolean same(Key o) { return o != null && seed == o.seed && lat == o.lat && version == o.version && Arrays.equals(p, o.p); }
    }
    private record Pic(Key key, NativeImage im, Land land) {}
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "arwen-world-preview"); t.setDaemon(true); return t; });
    private static final MapCanvas.Tex TEX = new MapCanvas.Tex("world_preview");
    private static final AtomicReference<Pic> READY = new AtomicReference<>();
    private static volatile Key wanted; private static volatile boolean busy;
    private static Key shown; private static Land land;
    /** The land on the picture, null before the first one. */
    static Land land() { return land; }

    /** Is the type picked for the new world "ArWen"? */
    public static boolean arwen(WorldCreationUiState ui) {
        return ui.getSettings().selectedDimensions().overworld() instanceof NoiseBasedChunkGenerator g && g.generatorSettings().is(Continent.SETTINGS);
    }

    /** The map as a square of s pixels with a line of text under it (10 pixels). Render thread, every frame. */
    public static void draw(GuiGraphics g, WorldCreationUiState ui, int x, int y, int s) {
        fresh(ui);
        g.fill(x - 1, y - 1, x + s + 1, y + s + 1, 0xFF000000);
        Spawn.Mode m = Spawn.mode;
        if (TEX.ready() && shown != null) {
            TEX.draw(g, x, y, s, s);
            if (m != Spawn.Mode.RANDOM) cross(g, x + (int) (part(m == Spawn.Mode.CUSTOM ? Spawn.x : 0) * s), y + (int) (part(m == Spawn.Mode.CUSTOM ? Spawn.z : 0) * s));
        }
        var f = Minecraft.getInstance().font; Component c = Component.translatable((s >= 150 ? "arwenweather.world.caption" : "arwenweather.world.caption.short") + (m == Spawn.Mode.RANDOM ? ".random" : ""));
        g.drawString(f, c, x + (s - f.width(c)) / 2, y + s + 3, 0xFFA0A0A0);
    }
    /** Place of a block coordinate across the picture, 0 to 1; the world repeats. */
    static double part(double block) { double v = block * 5 / Land.L + 0.5; return v - Math.floor(v); }
    static void cross(GuiGraphics g, int cx, int cy) {
        g.fill(cx - 4, cy - 1, cx + 5, cy + 2, 0xFF000000); g.fill(cx - 1, cy - 4, cx + 2, cy + 5, 0xFF000000);
        g.fill(cx - 3, cy, cx + 4, cy + 1, 0xFFFF4040); g.fill(cx, cy - 3, cx + 1, cy + 4, 0xFFFF4040);
    }
    /** Part of the picture: its corner u v (0 to 1) and how many times it is enlarged. */
    static void drawPart(GuiGraphics g, WorldCreationUiState ui, int x, int y, int s, double u, double v, double zoom) {
        fresh(ui);
        g.fill(x - 1, y - 1, x + s + 1, y + s + 1, 0xFF000000);
        if (!TEX.ready() || shown == null) return;
        g.enableScissor(x, y, x + s, y + s); g.pose().pushMatrix();
        g.pose().translate((float) (x - u * s * zoom), (float) (y - v * s * zoom)); g.pose().scale((float) (s * zoom / TEX.w), (float) (s * zoom / TEX.h));
        TEX.draw(g, 0, 0, TEX.w, TEX.h);
        g.pose().popMatrix(); g.disableScissor();
    }
    /** Orders a new picture when seed or sliders have changed, takes a finished one. */
    private static void fresh(WorldCreationUiState ui) {
        Key k = new Key(ui.getSettings().options().seed(), Continent.next, Continent.latitudeForNew(), Continent.versionForNew());
        if (!k.same(wanted) || shown == null && !busy && READY.get() == null) { wanted = k; if (!busy) { busy = true; EXEC.execute(WorldPreview::work); } }
        Pic p = READY.getAndSet(null);
        if (p != null) { TEX.set(p.im); shown = p.key; land = p.land; }
    }

    private static void work() {
        Key done = null;
        try {
            for (Key k = wanted; !k.same(done); k = wanted) {
                Land l = new Land(k.seed, k.version, k.p);
                Pic old = READY.getAndSet(new Pic(k, MapCanvas.image(paint(l, k.lat), Land.N, Land.N), l));
                if (old != null) old.im.close();
                done = k;
            }
        } catch (Throwable e) { ArwenWeather.LOG.warn("world preview", e); }
        busy = false;
        Key k = wanted; if (done != null && !k.same(done)) wanted = null;
    }

    /**
     * North up, the start in the middle: sea by depth; land green to sandy by its climate, grey when high, white
     * where the year is below freezing.
     */
    static int[] paint(Land l, double lat) {
        int n = Land.N; int[] o = new int[n * n]; double d = Land.L / n;
        java.util.stream.IntStream.range(0, n).parallel().forEach(r -> {
            int k = Math.floorMod(n / 2 - r, n);
            for (int c = 0; c < n; c++) {
                int i = Math.floorMod(c - n / 2, n), at = k * n + i; double e = l.elev[at], x = (c - n / 2) * d, y = (n / 2 - r) * d, t = Steer.seaLevelT(l, lat, x, y) - 6.5e-3 * Math.max(0, e);
                double cr, cg, cb;
                if (e <= 0) {
                    double q = Math.min(1, -e / 3000); cr = 58 - 38 * q; cg = 110 - 56 * q; cb = 158 - 56 * q;
                    double ice = Math.max(0, Math.min(1, (-4 - t) / 3)); cr += (225 - cr) * ice; cg += (235 - cg) * ice; cb += (242 - cb) * ice;
                } else {
                    double dry = Math.min(1, l.dry[at] * 1.1), hi = Math.max(0, Math.min(1, (e - 1200) / 1800)), snow = Math.max(0, Math.min(1, (-1 - t) / 3)), cold = Math.max(0, Math.min(1, (8 - t) / 8));
                    cr = 82 - 22 * cold; cg = 128 - 24 * cold; cb = 60 + 8 * cold;
                    cr += (205 - cr) * dry; cg += (180 - cg) * dry; cb += (126 - cb) * dry;
                    cr += (134 - cr) * 0.75 * hi; cg += (118 - cg) * 0.75 * hi; cb += (102 - cb) * 0.75 * hi;
                    double w = Math.max(0, l.elev[k * n + (i + n - 1) % n]), a = Math.max(0, l.elev[k * n + (i + 1) % n]), s = Math.max(0, l.elev[(k + n - 1) % n * n + i]), u = Math.max(0, l.elev[(k + 1) % n * n + i]);
                    double lit = Math.max(0.55, Math.min(1.35, 1 + (0.4 + 0.6 * l.p[9] / 100.0) * (a - w - (u - s)) / 2600));
                    cr += (246 - cr) * snow; cg += (248 - cg) * snow; cb += (252 - cb) * snow; cr *= lit; cg *= lit; cb *= lit;
                }
                o[r * n + c] = 0xFF000000 | b(cr) << 16 | b(cg) << 8 | b(cb);
            }
        });
        return o;
    }
    private static int b(double v) { return (int) Math.max(0, Math.min(255, v)); }
}
