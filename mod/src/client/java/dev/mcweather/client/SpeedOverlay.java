package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/** Toggled with its key. */
final class SpeedOverlay {
    private SpeedOverlay() {}

    private static final int N = 120;                 // 0.5 s per sample -> 60 s
    private static final float[] hist = new float[N];
    private static int head = 0, filled = 0;
    private static long nextSample = 0;

    private static double now() {
        double r = WeatherState.rateNow;
        if (!Double.isFinite(r)) return r;
        double quiet = (System.nanoTime() - WeatherState.lastTimeNanos) * 1e-9;
        return quiet > 1.2 ? r * 3.0 / (3.0 + quiet) : r;
    }

    private static int colour(double a, double t) {
        if (!Double.isFinite(a) || !Double.isFinite(t) || t <= 0) return 0xFFFFFFFF;
        double r = a / t;
        return r >= 0.9 ? 0xFF70E070 : r >= 0.5 ? 0xFFFFD050 : 0xFFFF6060;
    }

    static void render(GuiGraphics g, DeltaTracker dt) {
        long ns = System.nanoTime();
        double a = now(), t = WeatherState.targetSpeed;
        if (ns >= nextSample) {
            nextSample = ns + 500_000_000L;
            hist[head] = Double.isFinite(a) ? (float) a : Float.NaN; head = (head + 1) % N; filled = Math.min(filled + 1, N);
        }
        if (!CloudSettings.speedOverlay) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.getDebugOverlay().showDebugScreen()) return;
        Font f = mc.font;
        String speed = Double.isFinite(a) ? String.format("%.1fx", a) : "-";
        if (Double.isFinite(t) && t > 0) speed += String.format(" / %.0fx", t);
        double avg = WeatherState.achieved;
        String l1 = "Model " + speed, l1b = Double.isFinite(avg) ? String.format("avg %.1fx", avg) : "";
        String l2 = WeatherState.status, l3 = WeatherState.modelTime;
        int gw = 120, gh = 24;
        int w = Math.max(Math.max(f.width(l1) + 6 + f.width(l1b), gw), Math.max(f.width(l2), f.width(l3)));
        int x = g.guiWidth() - w - 6, y = 4;
        int rows = l3.isEmpty() ? 2 : 3, h = rows * 10 + gh + 4;
        g.fill(x - 3, y - 2, x + w + 3, y + h, 0x90000000);
        g.drawString(f, l1, x, y, colour(a, t));
        if (!l1b.isEmpty()) g.drawString(f, l1b, x + w - f.width(l1b), y, colour(avg, t));
        // 60 s trace, scaled to 1.25x the target; dashed line at the target
        int gx = x + w - gw, gy = y + 11, base = gy + gh;
        double top = Double.isFinite(t) && t > 0 ? t * 1.25 : 30;
        g.fill(gx, gy, gx + gw, base, 0x40FFFFFF);
        if (Double.isFinite(t) && t > 0) {
            int ty = base - (int) Math.round(t / top * gh);
            for (int i = 0; i < gw; i += 4) g.fill(gx + i, ty, gx + i + 2, ty + 1, 0x80FFFFFF);
        }
        for (int i = 0; i < filled; i++) {
            float v = hist[(head - 1 - i + 2 * N) % N];
            int px = gx + gw - 1 - i;
            if (px < gx) break;
            if (Float.isNaN(v)) continue;
            int bh = Math.max(1, (int) Math.round(Math.min(v / top, 1.0) * gh));
            g.fill(px, base - bh, px + 1, base, colour(v, t));
        }
        int ly = base + 3;
        g.drawString(f, l2, x, ly, 0xFFC0C0C0);
        if (!l3.isEmpty()) g.drawString(f, l3, x, ly + 10, 0xFFC0C0C0);
    }
}
