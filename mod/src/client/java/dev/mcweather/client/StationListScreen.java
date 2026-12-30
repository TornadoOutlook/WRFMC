package dev.mcweather.client;

import dev.mcweather.link.WorldScale;
import dev.mcweather.station.StationLog;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Every weather station of the world with its last reading, however far away; a click opens its graphs. Nearest
 * first.
 */
public class StationListScreen extends Screen {
    private static final int ROW = 14, TOP = 46;
    private static final String[] HEAD = {"Station", "Distance", "Temp", "Dew pt", "Wind", "Rain", "Pressure", "Last reading"};
    private static final float[] WIDE = {0.21f, 0.12f, 0.08f, 0.085f, 0.105f, 0.11f, 0.11f, 0.18f};

    private final Screen parent;
    private List<StationLog.Info> rows = List.of();
    private int refresh, scroll;
    private static final long ALL = Long.MIN_VALUE + 1; private long askAt, askUntil;
    private static final String ASK = "Sure?";

    private int btnW() { return font.width("Reset all") + 6; }
    private int btnX() { return width - 10 - btnW(); }
    private boolean onBtn(double x, double y, int by) { return x >= btnX() && x < width - 10 && y >= by - 2 && y < by + 10; }
    private boolean asking(long id) { return askAt == id && System.currentTimeMillis() < askUntil; }

    private void button(GuiGraphics g, String s, long id, int y, int mx, int my, boolean on) {
        boolean ask = asking(id), over = on && onBtn(mx, my, y); String t = ask ? ASK : s;
        g.fill(btnX(), y - 2, width - 10, y + 10, ask ? 0x80A02020 : over ? 0x60FFFFFF : 0x30FFFFFF);
        g.drawString(font, t, btnX() + (btnW() - font.width(t)) / 2, y, !on ? 0xFF606060 : ask || over ? 0xFFFFFFFF : 0xFFFF9080);
    }

    /** First click asks, the second within 4 s forgets the readings (names stay). */
    private void press(long id, List<StationLog.Info> which) {
        if (!asking(id)) { askAt = id; askUntil = System.currentTimeMillis() + 4000; return; }
        for (var i : which) StationLog.reset(i.pos());
        askUntil = 0; load();
    }

    public StationListScreen(Screen parent) { super(Component.literal("Weather Stations")); this.parent = parent; load(); }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(parent); }
    @Override public void tick() { if (++refresh % 20 == 0) load(); }

    private void load() {
        var p = net.minecraft.client.Minecraft.getInstance().player; List<StationLog.Info> l = new ArrayList<>(StationLog.all());
        if (p != null) l.sort(Comparator.comparingDouble(i -> Math.hypot(i.pos().getX() + 0.5 - p.getX(), i.pos().getZ() + 0.5 - p.getZ())));
        rows = l;
    }

    private int fit() { return Math.max(1, (height - TOP - 24) / ROW); }

    private void row(GuiGraphics g, String[] c, int y, int col) {
        float x = 10, w = btnX() - 16;
        for (int i = 0; i < c.length; i++) { g.drawString(font, font.plainSubstrByWidth(c[i], (int) (WIDE[i] * w) - 2), (int) x, y, col); x += WIDE[i] * w; }
    }

    private static String num(float f, String fmt) { return Float.isFinite(f) ? String.format(fmt, f) : "-"; }

    @Override
    public void render(GuiGraphics g, int mx, int my, float a) {
        super.render(g, mx, my, a);
        g.fill(0, 0, width, height, 0xC0080A0E);
        g.drawString(font, "Weather Stations", 10, 8, 0xFFFFFFFF);
        var mc = minecraft; var p = mc.player;
        if (!mc.hasSingleplayerServer() || p == null) { g.drawString(font, "Stations can be read in a singleplayer world only.", 10, TOP, 0xFFB0B0B0); return; }
        if (rows.isEmpty()) { g.drawString(font, "No weather stations yet. Place one (Functional Blocks); it shows up here.", 10, TOP, 0xFFB0B0B0); return; }
        g.drawString(font, "Click a station for its graphs and its name.", 10, 20, 0xFFA0A0A0);
        button(g, "Reset all", ALL, 9, mx, my, rows.stream().anyMatch(i -> i.last() != null));
        row(g, HEAD, TOP - 13, 0xFF8FC8FF); g.fill(8, TOP - 3, width - 8, TOP - 2, 0x40FFFFFF);
        long now = mc.level.getDayTime(); int n = fit(); String at = ""; scroll = Math.max(0, Math.min(scroll, rows.size() - n));
        for (int k = 0; k < Math.min(n, rows.size() - scroll); k++) {
            var i = rows.get(k + scroll); int y = TOP + k * ROW;
            String xyz = i.pos().getX() + " " + i.pos().getY() + " " + i.pos().getZ();
            if (my >= y - 1 && my < y + ROW - 1) { if (!i.name().isEmpty()) at = i.name() + ": " + xyz; g.fill(8, y - 2, width - 8, y + ROW - 2, 0x30FFFFFF); }
            double dx = i.pos().getX() + 0.5 - p.getX(), dz = i.pos().getZ() + 0.5 - p.getZ(), km = Math.hypot(dx, dz) * WorldScale.h / 1000;
            String far = (km < 10 ? String.format("%.1f km ", km) : String.format("%.0f km ", km)) + (km < 0.05 ? "" : StationScreen.compass((float) Math.toDegrees(Math.atan2(dx, -dz))));
            var s = i.last(); String[] c = {i.name().isEmpty() ? xyz : i.name(), far, "-", "-", "-", "-", "-", "none yet"};
            if (s != null) {
                float[] v = s.v(); double h = Math.max(0, now - s.t()) / 1000.0;
                c[2] = num(dev.mcweather.Units.t(v[0]), "%.1f°"); c[3] = num(dev.mcweather.Units.t(v[1]), "%.1f°"); c[4] = num(v[4], "%.1f m/s"); c[5] = num(Math.max(0, v[7]) + Math.max(0, v[8]), "%.1f mm/h"); c[6] = num(v[3], "%.0f hPa");
                c[7] = (h < 0.5 ? "now" : h < 48 ? String.format("%.1f h ago", h) : String.format("%.0f days ago", h / 24)) + (StationLog.wide(s) ? ", large-scale" : "");
            }
            row(g, c, y, s == null ? 0xFF909090 : 0xFFE0E0E0);
            button(g, "Reset", i.pos().asLong(), y, mx, my, s != null);
        }
        String foot = rows.size() > n ? String.format("%d-%d of %d, scroll for more", scroll + 1, Math.min(rows.size(), scroll + n), rows.size()) : "";
        g.drawString(font, font.plainSubstrByWidth(!at.isEmpty() ? at : "large-scale: outside the local model, read from the synoptic weather.  " + foot, width - 20), 10, height - 14, 0xFF909090);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean dbl) {
        int k = (int) Math.floor((e.y() - TOP + 1) / ROW);
        if (e.button() == 0 && !rows.isEmpty() && onBtn(e.x(), e.y(), 9)) { if (rows.stream().anyMatch(i -> i.last() != null)) press(ALL, rows); return true; }
        if (e.button() == 0 && e.y() >= TOP - 1 && k < fit() && k + scroll < rows.size() && e.x() >= btnX()) {
            var i = rows.get(k + scroll); if (i.last() != null) press(i.pos().asLong(), List.of(i)); return true;
        }
        if (e.button() == 0 && e.y() >= TOP - 1 && k < fit() && k + scroll < rows.size()) { minecraft.setScreen(new StationScreen(rows.get(k + scroll).pos(), this)); return true; }
        return super.mouseClicked(e, dbl);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double sx, double sy) { scroll -= (int) Math.signum(sy); return true; }

    @Override
    public boolean keyPressed(KeyEvent e) {
        if (ArwenWeatherClient.MAP_KEY.matches(e)) { onClose(); return true; }
        return super.keyPressed(e);
    }
}
