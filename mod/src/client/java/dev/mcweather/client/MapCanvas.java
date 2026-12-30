package dev.mcweather.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class MapCanvas {
    private record Text(String s, int x, int y, int col, boolean shadow, float scale) {}

    final int x, y, w, h; final int[] px;
    private int cx0, cy0, cx1, cy1;
    float scale = 1;
    private final List<Text> texts = new ArrayList<>();

    MapCanvas(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = Math.max(1, w); this.h = Math.max(1, h); px = new int[this.w * this.h]; unclip(); }

    void clear() { Arrays.fill(px, 0); texts.clear(); }
    void clip(int x0, int y0, int x1, int y1) { cx0 = Math.max(0, x0 - x); cy0 = Math.max(0, y0 - y); cx1 = Math.min(w, x1 - x); cy1 = Math.min(h, y1 - y); }
    void unclip() { cx0 = cy0 = 0; cx1 = w; cy1 = h; }

    void fill(int x0, int y0, int x1, int y1, int col) {
        if (x0 > x1) { int t = x0; x0 = x1; x1 = t; }
        if (y0 > y1) { int t = y0; y0 = y1; y1 = t; }
        x0 = Math.max(cx0, x0 - x); x1 = Math.min(cx1, x1 - x); y0 = Math.max(cy0, y0 - y); y1 = Math.min(cy1, y1 - y);
        for (int j = y0; j < y1; j++) for (int i = x0; i < x1; i++) px[j * w + i] = blend(col, px[j * w + i]);
    }

    void line(double x0, double y0, double x1, double y1, int col, int wd) {
        int n = (int) Math.max(1, Math.ceil(Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0))));
        for (int i = 0; i <= n; i++) {
            int a = (int) Math.round(x0 + (x1 - x0) * i / n), b = (int) Math.round(y0 + (y1 - y0) * i / n);
            fill(a, b, a + wd, b + wd, col);
        }
    }

    void text(String s, int tx, int ty, int col, boolean shadow) { texts.add(new Text(s, tx, ty, col, shadow, scale)); }

    static int blend(int s, int d) {
        int sa = s >>> 24, da = d >>> 24;
        if (sa == 255 || da == 0) return s;
        if (sa == 0) return d;
        int rest = da * (255 - sa) / 255, a = sa + rest, out = a << 24;
        for (int sh = 0; sh <= 16; sh += 8) out |= ((s >> sh & 255) * sa + (d >> sh & 255) * rest) / a << sh;
        return out;
    }

    /** ARGB pixels as an image for a texture. Any thread; the caller closes it or hands it to a texture. */
    static NativeImage image(int[] argb, int w, int h) {
        int[] c = new int[w * h];
        for (int i = 0; i < c.length; i++) { int v = argb[i]; c[i] = v & 0xFF00FF00 | v >> 16 & 255 | (v & 255) << 16; }
        NativeImage im = new NativeImage(w, h, false);
        MemoryUtil.memIntBuffer(im.getPointer(), c.length).put(c);
        return im;
    }

    /** Texture that takes images of changing size. Render thread. */
    static final class Tex {
        final Identifier id; private DynamicTexture t; int w, h;
        Tex(String name) { id = Identifier.fromNamespaceAndPath("arwenweather", name); }
        void set(NativeImage im) {
            if (t != null && w == im.getWidth() && h == im.getHeight()) { t.setPixels(im); t.upload(); return; }
            close(); w = im.getWidth(); h = im.getHeight();
            t = new DynamicTexture(() -> "arwen " + id.getPath(), im); t.upload();
            Minecraft.getInstance().getTextureManager().register(id, t);
        }
        boolean ready() { return t != null; }
        void close() { if (t != null) { Minecraft.getInstance().getTextureManager().release(id); t = null; } }
        /** The whole picture over a w x h piece of the screen. */
        void draw(GuiGraphics g, int x, int y, int dw, int dh) { g.blit(RenderPipelines.GUI_TEXTURED, id, x, y, 0, 0, dw, dh, w, h, w, h); }
    }

    void upload(Tex t) { t.set(image(px, w, h)); }
    void draw(GuiGraphics g, Font f, Tex t) {
        t.draw(g, x, y, w, h);
        for (Text s : texts) {
            if (s.scale == 1) { g.drawString(f, s.s, s.x, s.y, s.col, s.shadow); continue; }
            g.pose().pushMatrix(); g.pose().scale(s.scale, s.scale); g.drawString(f, s.s, s.x, s.y, s.col, s.shadow); g.pose().popMatrix();
        }
    }
}
