package dev.mcweather.client;

import dev.mcweather.synop.Continent;
import dev.mcweather.synop.Land;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.network.chat.Component;

public final class ContinentScreen extends Screen {
    private final Screen back; private final WorldCreationUiState ui;
    private int mx, my, ms;

    public ContinentScreen(Screen back, WorldCreationUiState ui) { super(Component.translatable("arwenweather.world.title")); this.back = back; this.ui = ui; }

    @Override
    protected void init() {
        ms = Math.max(80, Math.min(height - 76, width - 30 - 214));
        int col = Math.min(150, (width - 30 - ms - 4) / 2), w = 2 * col + 4, x = (width - w - 10 - ms) / 2, y = 26;
        mx = x + w + 10; my = y;
        EditBox seed = new EditBox(font, x, y, w - 74, 20, Component.translatable("selectWorld.enterSeed"));
        seed.setMaxLength(100); seed.setValue(ui.getSeed()); seed.setHint(Component.translatable("selectWorld.enterSeed").withColor(0x808080));
        seed.setResponder(ui::setSeed);
        addRenderableWidget(seed);
        addRenderableWidget(Button.builder(Component.translatable("arwenweather.world.random"),
                b -> seed.setValue(Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong()))).bounds(x + w - 70, y, 70, 20).build());
        for (int i = 0; i < Land.SLIDERS.length; i++) addRenderableWidget(new Slider(i, x + i % 2 * (col + 4), y + 26 + i / 2 * 23, col));
        addRenderableWidget(new Latitude(x, y + 26 + (Land.SLIDERS.length + 1) / 2 * 23, w));
        addRenderableWidget(Button.builder(Component.translatable("arwenweather.world.reset"), b -> { Continent.fresh(); Continent.nextLat = 37; rebuildWidgets(); })
                .bounds(width / 2 - 154, height - 26, 150, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose()).bounds(width / 2 + 4, height - 26, 150, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float dt) {
        super.render(g, mouseX, mouseY, dt);
        g.drawCenteredString(font, title, width / 2, 9, 0xFFFFFFFF);
        WorldPreview.draw(g, ui, mx, my, ms);
    }

    @Override public void onClose() { minecraft.setScreen(back); }

    /** Latitude of the middle of the map (the start): climate, weather and sun. */
    private static final class Latitude extends AbstractSliderButton {
        Latitude(int x, int y, int w) {
            super(x, y, w, 20, Component.empty(), (Continent.latitudeForNew() - 30) / 35);
            setTooltip(Tooltip.create(Component.translatable("arwenweather.world.latitude.tip"))); updateMessage();
        }
        private int at() { return (int) Math.round(30 + value * 35); }
        @Override protected void updateMessage() { setMessage(Component.translatable("arwenweather.world.latitude").append(": " + at() + "\u00b0N")); }
        @Override protected void applyValue() { int v = at(); value = (v - 30) / 35.0; Continent.nextLat = v; }
    }

    private static final class Slider extends AbstractSliderButton {
        private final int i;
        Slider(int i, int x, int y, int w) {
            super(x, y, w, 20, Component.empty(), 0); this.i = i; value = (Continent.next[i] - Land.LO[i]) / (double) (Land.HI[i] - Land.LO[i]);
            setTooltip(Tooltip.create(Component.translatable("arwenweather.world." + Land.SLIDERS[i] + ".tip"))); updateMessage();
        }
        private int at() { return (int) Math.round((Land.LO[i] + value * (Land.HI[i] - Land.LO[i])) / 5) * 5; }
        @Override protected void updateMessage() {
            int v = at();
            setMessage(Component.translatable("arwenweather.world." + Land.SLIDERS[i]).append(": ").append(i == 0 && v == 0 ? Component.translatable("arwenweather.world.byseed") : Component.literal(v + "%")));
        }
        @Override protected void applyValue() {
            int v = at(); value = (v - Land.LO[i]) / (double) (Land.HI[i] - Land.LO[i]);
            if (Continent.next[i] != v) { int[] p = Continent.next.clone(); p[i] = v; Continent.next = p; }
        }
    }
}
