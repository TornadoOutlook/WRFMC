package dev.mcweather.client;

import dev.mcweather.station.StationLog;
import dev.mcweather.station.StationLog.Sample;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.List;

public class StationScreen extends Screen {
    private static final long[] SPANS = {6000, 24000, 72000, 168000, 0};      // ticks; 0 = all
    private static final String[] SPAN_NAMES = {"6 h", "24 h", "3 d", "7 d", "all"};
    private static int spanIdx = 1;

    private final BlockPos pos;
    private List<Sample> data = List.of();
    private int refresh;
    private int spanX0 = -1, spanY = -1;
    private final int[] spanXs = new int[SPANS.length + 1];

    private final Screen parent;
    @Override public void onClose() { minecraft.setScreen(parent); }

    public StationScreen(BlockPos pos) { this(pos, null); }
    public StationScreen(BlockPos pos, Screen parent) {
        super(Component.literal("Weather Station"));
        this.pos = pos; this.parent = parent;
        data = StationLog.get(pos);
    }

    private int resetY = -99; private long askUntil;
    private boolean onReset(double x, double y) { return x >= 4 && x < menuX1 && y >= resetY - 3 && y < resetY + 11; }

    private EditBox edit;
    private int nameX, nameW;

    private void startName(String v) {
        edit = new EditBox(font, 8, 3, 160, 14, Component.literal("Name")); edit.setMaxLength(StationLog.NAME_MAX); edit.setValue(v);
        edit.setHint(Component.literal("Name of this station")); addWidget(edit); setFocused(edit);
    }
    private void endName(boolean keep) { EditBox b = edit; edit = null; setFocused(null); removeWidget(b); if (keep) StationLog.rename(pos, b.getValue()); }
    @Override protected void init() { if (edit != null) startName(edit.getValue()); }

    @Override public boolean isPauseScreen() { return false; }

    @Override
    public void tick() { if (++refresh % 20 == 0) data = StationLog.get(pos); }

    private static String clock(long t) {
        long a = t + 6000, tod = Math.floorMod(a, 24000);
        return String.format("day %d %02d:%02d", Math.floorDiv(a, 24000), tod / 1000, tod % 1000 * 60 / 1000);
    }

    static String compass(float deg) {
        String[] c = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return Float.isFinite(deg) ? c[Math.floorMod(Math.round(deg / 45f), 8)] : "-";
    }

    private static final int FEELS = 100;
    /**
     * Products in the menu: sample index, label, unit, colour, kind (0 line, 1 bars, 2 area 0-100 %, 3 direction
     * dots).
     */
    private static final int[] P_IDX = {0, FEELS, 11, 1, 2, 3, 4, 6, 5, 7, 8, 9, 10};
    private static final String[] P_NAME = {"Temperature", "Feels like", "Outside temp", "Dew point", "Humidity", "Pressure", "Wind speed", "Gust", "Wind direction",
            "Rain", "Snow", "Cloud cover", "Lightning"};
    private static final String[] P_UNIT = {"°C", "°C", "°C", "°C", "%", "hPa", "m/s", "m/s", "", "mm/h", "mm/h", "%", "/km²min"};
    private static final int[] P_COL = {0xFFFF5040, 0xFFFF80C0, 0xFFFFA060, 0xFF40D060, 0xFF60C0A0, 0xFF80C0FF, 0xFF40E0E0, 0xFFA0E0FF, 0xFFD0D0D0,
            0xFF3080FF, 0xFFF0F0F0, 0xFFB0B0B0, 0xFFFFE040};
    private static final int[] P_KIND = {0, 0, 0, 0, 0, 0, 0, 0, 3, 1, 1, 2, 1};
    private static int prod;
    private int menuX1, menuY0;
    private static final int MENU_ROW = 14;

    /** Value of product n in sample s, in display units. */
    private static float val(Sample s, int n) {
        if (P_IDX[n] == FEELS) return dev.mcweather.Units.t(dev.mcweather.station.FeelsLike.of(s.v()[0], s.v()[2], s.v()[4]));
        float f = dev.mcweather.Units.of(P_UNIT[n], s.v()[P_IDX[n]]);
        if (P_IDX[n] == 9) return f * 100;
        return f;
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float a) {
        super.render(g, mx, my, a);
        g.fill(0, 0, width, height, 0xC0080A0E);
        int y = 6;
        int sx = width - 8; spanY = y;
        for (int i = SPANS.length - 1; i >= 0; i--) {
            int w = font.width(SPAN_NAMES[i]); sx -= w; spanXs[i] = sx;
            g.drawString(font, SPAN_NAMES[i], sx, y, i == spanIdx ? 0xFFFFE060 : 0xFF909090);
            sx -= 10;
        }
        spanXs[SPANS.length] = width - 8; spanX0 = sx;
        if (edit != null) { edit.render(g, mx, my, a); g.drawString(font, font.plainSubstrByWidth("Enter: save   Esc: cancel", Math.max(0, sx - 176)), 174, y, 0xFF909090); }
        else {
            String nm = StationLog.name(pos), at = pos.getX() + " " + pos.getY() + " " + pos.getZ(), re = nm.isEmpty() ? "Name it" : "Rename";
            nameW = font.width(re); int room = Math.max(0, sx - 18 - nameW), x = 8;
            String t = font.plainSubstrByWidth(nm.isEmpty() ? "Weather station" : nm, room);
            g.drawString(font, t, x, y, 0xFFFFFFFF); x += font.width(t) + 10;
            String c = font.plainSubstrByWidth(at, Math.max(0, room - x)); if (c.equals(at)) { g.drawString(font, c, x, y, nm.isEmpty() ? 0xFFFFFFFF : 0xFFA0A0A0); x += font.width(c) + 10; }
            nameX = x; boolean hov = mx >= x - 3 && mx < x + nameW + 3 && my >= y - 2 && my < y + 10;
            g.drawString(font, re, x, y, hov ? 0xFFFFFFFF : 0xFF8FC8FF);
        }
        y += 16;
        String in = dev.mcweather.Units.text(StationLog.place(pos));
        if (!in.isEmpty()) { g.drawString(font, font.plainSubstrByWidth(in, width - 16), 8, y - 4, 0xFFFFC080); y += 10; }

        int mw = 0; for (String n : P_NAME) mw = Math.max(mw, font.width(n));
        menuX1 = 8 + mw + 8; menuY0 = y;
        for (int n = 0; n < P_NAME.length; n++) {
            int ry = y + n * MENU_ROW;
            boolean hov = mx >= 4 && mx < menuX1 && my >= ry - 2 && my < ry + MENU_ROW - 2;
            if (n == prod) g.fill(4, ry - 3, menuX1, ry + MENU_ROW - 3, 0x50FFFFFF);
            else if (hov) g.fill(4, ry - 3, menuX1, ry + MENU_ROW - 3, 0x20FFFFFF);
            g.drawString(font, P_NAME[n], 8, ry, n == prod ? 0xFFFFFFFF : 0xFFA0A0A0);
        }

        // under the menu: forget the readings, asked twice
        boolean ask = System.currentTimeMillis() < askUntil; String rs = ask ? "Click again" : "Reset data";
        resetY = y + P_NAME.length * MENU_ROW + 5;
        boolean on = !data.isEmpty(), over = on && onReset(mx, my);
        g.fill(4, resetY - 3, menuX1, resetY + 11, ask ? 0x80A02020 : over ? 0x60FFFFFF : 0x30FFFFFF);
        g.drawString(font, rs, 4 + (menuX1 - 4 - font.width(rs)) / 2, resetY, !on ? 0xFF606060 : ask || over ? 0xFFFFFFFF : 0xFFFF9080);
        if (over) g.setTooltipForNextFrame(font, Component.literal("Deletes all readings of this station. Its name stays."), mx, my);

        List<Sample> d = data;
        int x0 = menuX1 + 40, x1 = width - 40;
        if (d.isEmpty()) {
            g.drawString(font, "No records yet. It logs every 72 game seconds.", x0, y, 0xFFB0B0B0);
            return;
        }
        Sample last = d.get(d.size() - 1);
        long tEnd = last.t(), span = SPANS[spanIdx];
        long tStart = span == 0 ? d.get(0).t() : tEnd - span;
        if (tEnd - tStart < 1000) tStart = tEnd - 1000;   // at least one game hour
        int i0 = 0; while (i0 < d.size() - 1 && d.get(i0).t() < tStart) i0++;
        List<Sample> w = d.subList(i0, d.size());
        final long ts = tStart, te = tEnd;
        java.util.function.LongToDoubleFunction tx = t -> x0 + (double) (t - ts) / (te - ts) * (x1 - x0);

        int n = prod, kind = P_KIND[n], col = P_COL[n];
        String unit = dev.mcweather.Units.name(P_UNIT[n]);
        float now = val(last, n), lo = Float.POSITIVE_INFINITY, hi = Float.NEGATIVE_INFINITY; double tot = 0;
        long pt = Long.MIN_VALUE;
        for (Sample s : w) {
            float f = val(s, n);
            if (Float.isFinite(f)) { lo = Math.min(lo, f); hi = Math.max(hi, f); tot += f * dt(pt, s) / 1000.0; }
            pt = s.t();
        }
        String sum = kind == 3 ? String.format("%s  now %s (%.0f°)", P_NAME[n], compass(now), now)
                : String.format("%s  now %s %s   min %s   max %s%s", P_NAME[n], fmt(now), unit, fmt(lo), fmt(hi),
                    (P_IDX[n] == 7 || P_IDX[n] == 8) ? String.format("   total %.1f mm", tot) : P_IDX[n] == 0 ? String.format("   feels like %s", fmt(val(last, 1))) : "");
        g.drawString(font, sum + "   " + clock(last.t()), x0, y, 0xFFE0E0E0);
        y += 14;

        int bottom = height - 20, py = y, ph = bottom - 12 - py;
        g.fill(x0, py, x1, py + ph, 0x60000000);
        double vlo, vhi;
        if (kind == 3) { vlo = 0; vhi = 360; }
        else if (kind == 2 || P_IDX[n] == 2) { vlo = 0; vhi = 100; }
        else if (kind == 1) { vlo = 0; vhi = Math.max(P_IDX[n] == 10 ? 0.01 : 1, hi); vhi = niceStep(vhi / 4) * 4; }
        else {
            vlo = Float.isFinite(lo) ? lo : 0; vhi = Float.isFinite(hi) ? hi : 1;
            boolean zero = P_IDX[n] == 4 || P_IDX[n] == 6;
            double minSpan = P_IDX[n] == 3 ? 4 : 4;
            if (zero) vlo = 0;
            if (vhi - vlo < minSpan) { double c = zero ? minSpan / 2 : (vhi + vlo) / 2; vlo = c - minSpan / 2; vhi = c + minSpan / 2; }
            double pad = (vhi - vlo) * 0.08; if (!zero) vlo -= pad; vhi += pad;
        }
        final double flo = vlo, fhi = vhi;
        java.util.function.DoubleUnaryOperator yv = f -> py + ph - (f - flo) / (fhi - flo) * ph;
        if (kind == 3) {
            String[] cn = {"N", "E", "S", "W", "N"};
            for (int k = 0; k <= 4; k++) {
                int yy = (int) yv.applyAsDouble(k * 90);
                g.fill(x0, yy, x1, yy + 1, 0x20FFFFFF);
                g.drawString(font, cn[k], x0 - 4 - font.width(cn[k]), yy - 4, 0xFF808080);
            }
        } else {
            double step = niceStep((vhi - vlo) / 5);
            for (double gv = Math.ceil(vlo / step) * step; gv <= vhi + 1e-9; gv += step) {
                int yy = (int) yv.applyAsDouble(gv);
                g.fill(x0, yy, x1, yy + 1, 0x20FFFFFF);
                String s = step < 0.1 ? String.format("%.2f", gv) : step < 1 ? String.format("%.1f", gv) : String.format("%.0f", gv);
                g.drawString(font, s, x0 - 4 - font.width(s), yy - 4, 0xFF808080);
            }
            g.drawString(font, unit, x1 + 4, py, 0xFF808080);
        }
        // time grid under the data
        long hourStep = span == 6000 ? 1000 : span == 24000 ? 3000 : span == 72000 ? 6000 : 12000;
        if (span == 0) hourStep = Math.max(1000, (te - ts) / 8 / 1000 * 1000);
        for (long t = Math.floorDiv(ts + 6000, hourStep) * hourStep - 6000 + hourStep; t <= te; t += hourStep) {
            int xx = (int) tx.applyAsDouble(t);
            g.fill(xx, py, xx + 1, py + ph, Math.floorMod(t + 6000, 24000) == 0 ? 0x50FFFFFF : 0x20FFFFFF);
            long tod = Math.floorMod(t + 6000, 24000);
            String s = tod == 0 ? "day " + Math.floorDiv(t + 6000, 24000) : String.format("%02d:00", tod / 1000);
            g.drawString(font, s, xx - font.width(s) / 2, bottom - 8, 0xFF909090);
        }
        double pxPerTick = (double) (x1 - x0) / Math.max(1, te - ts);
        Sample prev = null;
        for (Sample s : w) {
            float f = val(s, n);
            if (!Float.isFinite(f)) { prev = s; continue; }
            double xx = tx.applyAsDouble(s.t());
            if (kind == 1 || kind == 2) {
                double bw = dt(prev == null ? Long.MIN_VALUE : prev.t(), s) * pxPerTick;
                int xa = (int) (xx - bw), xb = (int) Math.max(xa + 1, xx), top = (int) yv.applyAsDouble(Math.min(f, fhi));
                if (top < py + ph) g.fill(xa, top, xb, py + ph, kind == 2 ? 0xA0A0A0A0 : col);
            } else if (kind == 3) {
                if (s.v()[4] >= 0.3f) { int yy = (int) yv.applyAsDouble(f); g.fill((int) xx - 1, yy - 1, (int) xx + 2, yy + 2, col); }
            } else if (prev != null && Float.isFinite(val(prev, n)) && s.t() - prev.t() <= gap(s)) {
                line(g, tx.applyAsDouble(prev.t()), yv.applyAsDouble(val(prev, n)), xx, yv.applyAsDouble(f), col, 2);
            }
            prev = s;
        }
        // cursor readout
        if (mx >= x0 && mx <= x1 && my >= py && my < py + ph) {
            double tt = ts + (mx - x0) / (double) (x1 - x0) * (te - ts);
            Sample best = w.get(0);
            for (Sample s : w) if (Math.abs(s.t() - tt) < Math.abs(best.t() - tt)) best = s;
            int xx = (int) tx.applyAsDouble(best.t());
            g.fill(xx, py, xx + 1, py + ph, 0x80FFFFFF);
            float f = val(best, n);
            String l = clock(best.t()) + "   " + (kind == 3 ? compass(f) + String.format(" (%.0f°)", f) : fmt(f) + " " + unit) + (StationLog.wide(best) ? "  large-scale" : "");
            int bw2 = font.width(l) + 8, bx = Math.min(mx + 10, width - bw2 - 2), by = Math.max(py, my - 16);
            g.fill(bx, by, bx + bw2, by + 13, 0xE0101418);
            g.drawString(font, l, bx + 4, by + 3, 0xFFFFFFFF);
        }
    }

    private static final long GAP = 6 * StationLog.INTERVAL;

    /** Ticks a sample stands for: the spacing to the previous one, capped at GAP. */
    private static long dt(long prev, Sample s) { return prev == Long.MIN_VALUE ? StationLog.INTERVAL : Math.min(gap(s), Math.max(1, s.t() - prev)); }
    private static long gap(Sample s) { return StationLog.wide(s) ? 3 * StationLog.INTERVAL_WIDE : GAP; }

    private static String fmt(float f) {
        if (!Float.isFinite(f)) return "-";
        return Math.abs(f) < 0.1f && f != 0 ? String.format("%.3f", f) : String.format("%.1f", f);
    }

    private static double niceStep(double raw) {
        double m = Math.pow(10, Math.floor(Math.log10(Math.max(raw, 1e-6)))), f = raw / m;
        return (f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10) * m;
    }

    private static void line(GuiGraphics g, double x0, double y0, double x1, double y1, int col, int w) {
        int n = (int) Math.max(1, Math.ceil(Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0))));
        for (int i = 0; i <= n; i++) {
            int x = (int) Math.round(x0 + (x1 - x0) * i / n), y = (int) Math.round(y0 + (y1 - y0) * i / n);
            g.fill(x, y, x + w, y + w, col);
        }
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean dbl) {
        if (edit != null) { if (edit.isMouseOver(e.x(), e.y())) return super.mouseClicked(e, dbl); endName(true); return true; }
        if (e.button() == 0 && e.y() >= spanY - 2 && e.y() < spanY + 10 && e.x() >= nameX - 3 && e.x() < nameX + nameW + 3) { startName(StationLog.name(pos)); return true; }
        if (e.button() == 0 && e.y() >= spanY - 2 && e.y() < spanY + 10) {
            for (int i = 0; i < SPANS.length; i++)
                if (e.x() >= spanXs[i] - 3 && e.x() < spanXs[i] + font.width(SPAN_NAMES[i]) + 3) { spanIdx = i; return true; }
        }
        if (e.button() == 0 && onReset(e.x(), e.y())) {
            if (data.isEmpty()) return true;
            if (System.currentTimeMillis() < askUntil) { StationLog.reset(pos); data = List.of(); askUntil = 0; } else askUntil = System.currentTimeMillis() + 4000;
            return true;
        }
        askUntil = 0;
        if (e.button() == 0 && e.x() >= 4 && e.x() < menuX1 && e.y() >= menuY0 - 2) {
            int r = (int) ((e.y() - menuY0 + 2) / MENU_ROW);
            if (r >= 0 && r < P_NAME.length) { prod = r; return true; }
        }
        return super.mouseClicked(e, dbl);
    }

    @Override
    public boolean keyPressed(KeyEvent e) {
        int k = e.key();
        if (edit != null) {
            if (k == GLFW.GLFW_KEY_ESCAPE) endName(false);
            else if (k == GLFW.GLFW_KEY_ENTER || k == GLFW.GLFW_KEY_KP_ENTER) endName(true);
            else edit.keyPressed(e);
            return true;
        }
        if (k >= GLFW.GLFW_KEY_1 && k < GLFW.GLFW_KEY_1 + SPANS.length) { spanIdx = k - GLFW.GLFW_KEY_1; return true; }
        if (k == GLFW.GLFW_KEY_DOWN) { prod = (prod + 1) % P_NAME.length; return true; }
        if (k == GLFW.GLFW_KEY_UP) { prod = (prod + P_NAME.length - 1) % P_NAME.length; return true; }
        return super.keyPressed(e);
    }
}
