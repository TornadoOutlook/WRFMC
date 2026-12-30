package dev.mcweather.client;

import dev.mcweather.synop.Continent;
import dev.mcweather.synop.Land;
import dev.mcweather.synop.Spawn;
import dev.mcweather.synop.Steer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** "Custom spawn" of a new world: x and z typed in, or clicked on the map in worlds of type ArWen. */
public final class SpawnScreen extends Screen {
    private final Screen back; private final WorldCreationUiState ui; private final boolean map;
    private int px, py, ms, tx, ty, tw;
    private double u, v, zoom = 1;
    private double downX = -1, downY; private boolean moved;
    private EditBox bx, bz;

    public SpawnScreen(Screen back, WorldCreationUiState ui) {
        super(Component.translatable("arwenweather.spawn.title")); this.back = back; this.ui = ui; map = WorldPreview.arwen(ui);
    }

    @Override
    protected void init() {
        tw = 150; ty = 40;
        ms = map ? Math.max(80, Math.min(height - 82, width - tw - 40)) : 0;
        tx = map ? (width - tw - 14 - ms) / 2 : (width - tw) / 2; px = tx + tw + 14; py = 28;
        bx = box(tx + 14, ty, Spawn.x, true); bz = box(tx + 14, ty + 26, Spawn.z, false);
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose()).bounds(width / 2 - 75, height - 26, 150, 20).build());
    }

    private EditBox box(int x, int y, int at, boolean isX) {
        EditBox b = new EditBox(font, x, y, tw - 14, 20, Component.literal(isX ? "X" : "Z"));
        b.setMaxLength(9); b.setFilter(s -> s.matches("-?[0-9]*")); b.setValue(Integer.toString(at));
        b.setResponder(s -> { try { int k = Math.clamp(Integer.parseInt(s), -Spawn.MAX, Spawn.MAX); if (isX) Spawn.x = k; else Spawn.z = k; } catch (NumberFormatException e) { /* half typed */ } });
        return addRenderableWidget(b);
    }

    private boolean onMap(double x, double y) { return map && x >= px && y >= py && x < px + ms && y < py + ms; }
    private void keep() { double m = 1 - 1 / zoom; u = Math.clamp(u, 0, m); v = Math.clamp(v, 0, m); }
    private int block(double part) { return (int) Math.round((part - 0.5) * Land.L / 5); }

    @Override
    public void render(GuiGraphics g, int mx, int my, float dt) {
        super.render(g, mx, my, dt);
        g.drawCenteredString(font, title, width / 2, 9, 0xFFFFFFFF);
        g.drawString(font, "X", tx, ty + 6, 0xFFE0E0E0); g.drawString(font, "Z", tx, ty + 32, 0xFFE0E0E0);
        int y = ty + 56;
        if (!map) { text(g, Component.translatable("arwenweather.spawn.plain"), y, 0xFFA0A0A0); return; }
        WorldPreview.drawPart(g, ui, px, py, ms, u, v, zoom);
        double cx = (WorldPreview.part(Spawn.x) - u) * zoom, cy = (WorldPreview.part(Spawn.z) - v) * zoom;
        if (cx >= 0 && cy >= 0 && cx < 1 && cy < 1) WorldPreview.cross(g, px + (int) (cx * ms), py + (int) (cy * ms));
        for (Component c : about(Spawn.x, Spawn.z)) y = text(g, c, y, 0xFFFFFFFF);
        if (onMap(mx, my)) {
            int hx = block(u + (mx - px + 0.5) / ms / zoom), hz = block(v + (my - py + 0.5) / ms / zoom);
            y = text(g, Component.translatable("arwenweather.spawn.mouse", hx, hz), y + 6, 0xFFFFFF60);
            for (Component c : about(hx, hz)) y = text(g, c, y, 0xFFC0C0A0);
        }
        text(g, Component.translatable("arwenweather.spawn.hint"), y + 6, 0xFFA0A0A0);
    }

    private int text(GuiGraphics g, Component c, int y, int col) { for (var l : font.split(c, tw)) { g.drawString(font, l, tx, y, col); y += 10; } return y; }

    /** Land or sea, latitude and mean temperature there. */
    private java.util.List<Component> about(int x, int z) {
        Land l = WorldPreview.land(); if (l == null) return java.util.List.of();
        double a = x * 5.0, b = -z * 5.0, e = l.at(l.elev, a, b), lat = Continent.latitudeForNew(), t = Steer.seaLevelT(l, lat, a, b) - 6.5e-3 * Math.max(0, e);
        return java.util.List.of(e > 0 ? Component.translatable("arwenweather.spawn.land", Math.round(e / 10) * 10) : Component.translatable("arwenweather.spawn.sea"),
                Component.translatable("arwenweather.spawn.climate", Latitudes.name(lat + b / 111.2e3, 1), Math.round(dev.mcweather.Units.t(t)) + " " + dev.mcweather.Units.unit()));
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean dbl) {
        if (e.button() == 0 && onMap(e.x(), e.y())) { downX = e.x(); downY = e.y(); moved = false; return true; }
        return super.mouseClicked(e, dbl);
    }
    @Override
    public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
        if (downX < 0) return super.mouseDragged(e, dx, dy);
        if (Math.abs(e.x() - downX) + Math.abs(e.y() - downY) >= 4) moved = true;
        if (moved) { u -= dx / ms / zoom; v -= dy / ms / zoom; keep(); }
        return true;
    }
    @Override
    public boolean mouseReleased(MouseButtonEvent e) {
        if (downX < 0) return super.mouseReleased(e);
        if (!moved) { bx.setValue(Integer.toString(block(u + (e.x() - px) / ms / zoom))); bz.setValue(Integer.toString(block(v + (e.y() - py) / ms / zoom))); }
        downX = -1; return true;
    }
    @Override
    public boolean mouseScrolled(double x, double y, double sx, double sy) {
        if (!onMap(x, y)) return super.mouseScrolled(x, y, sx, sy);
        double a = (x - px) / ms, b = (y - py) / ms, z = Math.clamp(zoom * Math.pow(1.3, sy), 1, 16);
        u += a / zoom - a / z; v += b / zoom - b / z; zoom = z; keep(); return true;
    }

    @Override public void onClose() { minecraft.setScreen(back); ui.onChanged(); }
}
