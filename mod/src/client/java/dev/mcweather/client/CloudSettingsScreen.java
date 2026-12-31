package dev.mcweather.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** ArWen Weather client settings (from Mod Menu, or the settings key). */
public class CloudSettingsScreen extends Screen {
    private final Screen parent;
    static int tab;
    private static final int TABS = 8, TOP = 92;
    private static final String[] CLIMATE = {"temp", "dew", "lapse", "cap", "wind", "jet", "lat", "land"}, MODEL = {"quality", "outer", "inner"};
    private final double[] edit = CloudSettings.env.clone();
    private Button apply;

    public CloudSettingsScreen(Screen parent) {
        super(Component.translatable("arwenweather.settings.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        for (int t = 0; t < TABS; t++) {
            final int tt = t;
            Button b = Button.builder(Component.translatable("arwenweather.settings.tab." + t), q -> { tab = tt; rebuildWidgets(); })
                    .bounds(width / 2 - 154 + t % 4 * 78, 32 + t / 4 * 22, 74, 20).build();
            b.active = tab != t;
            addRenderableWidget(b);
        }
        addRenderableWidget(CycleButton.<Integer>builder(i -> Component.literal(i == 1 ? "\u00b0F" : "\u00b0C"), (Integer) (dev.mcweather.Units.fahrenheit ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.unit.tip")))
                .create(width / 2 + 84, 8, 70, 20, Component.translatable("arwenweather.settings.unit"),
                        (b, i) -> { dev.mcweather.Units.fahrenheit = i == 1; CloudSettings.save(); if (tab == 5) rebuildWidgets(); }));
        switch (tab) {
            case 1 -> view();
            case 2 -> damage();
            case 3 -> local();
            case 4 -> maps();
            case 5 -> environment(CLIMATE);
            case 6 -> environment(MODEL);
            case 7 -> clock();
            default -> clouds();
        }
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> { applyEnv(); if (moved) dev.mcweather.ArwenWeather.setClock(dev.mcweather.ArwenWeather.modelDate().withDayOfYear(Math.min(day + 1, dev.mcweather.ArwenWeather.modelDate().lengthOfYear())).toString(), minute); onClose(); }).bounds(width / 2 - 100, height - 28, 200, 20).build());
    }

    /** Rows of the settings, closer together in low windows so that they end above Done. */
    private int row(int rows) { return Math.min(24, (height - 32 - TOP) / rows); }

    private int cx(int col) { return width / 2 - 154 + (col == 1 ? 156 : 0); }
    private static int cw(int col) { return col < 0 ? 308 : 152; }

    /** Settings of the weather model: they wait for Apply (or Done), also across the two tabs that hold them. */
    private void environment(String[] keys) {
        int row = row((keys.length + 1) / 2 + 1), h = Math.min(20, row), n = 0;
        for (String k : keys) {
            int i = 0; while (!CloudSettings.ENV[i].key().equals(k)) i++;
            int col = keys == MODEL && n == 0 ? -1 : n % 2, x = cx(col), y = TOP + n / 2 * row;
            if (k.equals("land")) continents(i, x, y, h); else if (k.equals("quality")) quality(i, x, y, h);
            else addRenderableWidget(new EnvSlider(i, x, y, h));
            n += col < 0 ? 2 : 1;
        }
        int y = TOP + (n + 1) / 2 * row;
        addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.env.reset"), b -> {
            for (int i = 0; i < edit.length; i++) if (java.util.Arrays.asList(keys).contains(CloudSettings.ENV[i].key())) edit[i] = CloudSettings.ENV[i].neutral();
            rebuildWidgets();
        }).bounds(cx(0), y, 152, h).build());
        apply = addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.env.apply"), b -> applyEnv())
                .bounds(cx(1), y, 152, h).build());
        apply.active = changed();
    }

    private boolean moved;
    private int day = -1, minute = -1;

    /** The model's calendar and time of day: two sliders, four seasons, and back to the real clock. */
    private void clock() {
        boolean on = dev.mcweather.ArwenWeather.setClockable(); int x = width / 2 - 154;
        java.time.LocalDate d0 = dev.mcweather.ArwenWeather.modelDate();
        if (day < 0) day = d0.getDayOfYear() - 1;
        if (minute < 0) try { minute = java.time.LocalTime.parse(dev.mcweather.link.WeatherState.modelTime.substring(11, 16)).toSecondOfDay() / 60 / 5 * 5; } catch (RuntimeException e) { minute = 12 * 60; }
        int days = d0.lengthOfYear(); day = Math.min(day, days - 1);
        addRenderableWidget(new ClockSlider(x, TOP, days - 1, () -> day, v -> { day = v; moved = true; }, v -> Component.translatable("arwenweather.settings.clock.date")
                .append(": " + d0.withDayOfYear(v + 1).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.ENGLISH)))));
        addRenderableWidget(new ClockSlider(x, TOP + 24, 287, () -> minute / 5, v -> { minute = v * 5; moved = true; }, v -> Component.translatable("arwenweather.settings.clock.time")
                .append(String.format(java.util.Locale.ROOT, ": %02d:%02d", v * 5 / 60, v * 5 % 60))));
        String[] season = {"03-20", "06-21", "09-22", "12-21"};
        for (int i = 0; i < 4; i++) {
            String md = season[i];
            addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.clock.season." + i),
                    b -> { day = java.time.LocalDate.parse(d0.getYear() + "-" + md).getDayOfYear() - 1; moved = true; rebuildWidgets(); }).bounds(x + i * 78, TOP + 48, 74, 20).build());
        }
        Button set = addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.clock.set"),
                b -> { if (dev.mcweather.ArwenWeather.setClock(d0.withDayOfYear(day + 1).toString(), minute)) onClose(); }).bounds(x, TOP + 76, 152, 20).build());
        Button now = addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.clock.now"),
                b -> { if (dev.mcweather.ArwenWeather.setClock("now", -1)) onClose(); }).bounds(x + 156, TOP + 76, 152, 20).build());
        set.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.clock.set.tip")));
        now.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.clock.now.tip")));
        set.active = now.active = on;
    }

    private static final class ClockSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
        private final int max; private final java.util.function.IntConsumer to; private final java.util.function.IntFunction<Component> text;
        ClockSlider(int x, int y, int max, java.util.function.IntSupplier at, java.util.function.IntConsumer to, java.util.function.IntFunction<Component> text) {
            super(x, y, 308, 20, Component.empty(), at.getAsInt() / (double) max);
            this.max = max; this.to = to; this.text = text; updateMessage();
        }
        private int at() { return (int) Math.round(value * max); }
        @Override protected void updateMessage() { setMessage(text.apply(at())); }
        @Override protected void applyValue() { to.accept(at()); }
    }

    /** Cost of the weather model; like the sliders it takes effect with Apply. */
    private void quality(int i, int x, int y, int h) {
        addRenderableWidget(CycleButton.<Integer>builder(q -> Component.translatable("arwenweather.settings.env.quality." + q), (Integer) (int) Math.round(edit[i]))
                .withValues(-1, 0, 1, 3, 4, 2)
                .withTooltip(q -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.env.quality.tip." + q)))
                .create(x, y, 308, h, Component.translatable("arwenweather.settings.env.quality"),
                        (b, q) -> { edit[i] = q; if (apply != null) apply.active = changed(); }));
    }

    private void continents(int i, int x, int y, int h) {
        addRenderableWidget(CycleButton.<Integer>builder(q -> Component.translatable("arwenweather.settings.env.land." + q), (Integer) (int) Math.round(edit[i]))
                .withValues(0, 1)
                .withTooltip(q -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.env.land.tip")))
                .create(x, y, 152, h, Component.translatable("arwenweather.settings.env.land"),
                        (b, q) -> { edit[i] = q; if (apply != null) apply.active = changed(); }));
    }

    private boolean changed() { return !java.util.Arrays.equals(edit, CloudSettings.env); }

    private void applyEnv() {
        if (!changed()) return;
        System.arraycopy(edit, 0, CloudSettings.env, 0, edit.length);
        CloudSettings.save();
        dev.mcweather.ArwenWeather.applyEnv(CloudSettings.envMap());
        if (apply != null) apply.active = false;
    }

    private final class EnvSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
        private final int i;
        private final CloudSettings.Env e;

        EnvSlider(int i, int x, int y, int h) {
            super(x, y, 152, h, Component.empty(), 0);
            this.i = i; e = CloudSettings.ENV[i];
            value = (edit[i] - e.lo()) / (e.hi() - e.lo());
            boolean own = fixedLat();
            if (own) { active = false; value = (dev.mcweather.synop.Continent.latitude(45) - e.lo()) / (e.hi() - e.lo()); }
            setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.env." + e.key() + (own ? ".own" : ".tip"))));
            updateMessage();
        }

        private boolean fixedLat() { return e.key().equals("lat") && dev.mcweather.synop.Continent.land != null && net.minecraft.client.Minecraft.getInstance().getSingleplayerServer() != null; }

        @Override
        protected void updateMessage() {
            String v = e.key().equals("lat") ? String.format(java.util.Locale.ROOT, "%.0f\u00b0N", fixedLat() ? dev.mcweather.synop.Continent.latitude(45) : edit[i])
                    : e.key().equals("outer") ? String.format(java.util.Locale.ROOT, "%.0f km", edit[i] * 0.6)
                    : e.key().equals("inner") ? String.format(java.util.Locale.ROOT, "%.0f km", edit[i] * 0.2)
                    : e.neutral() == 1 ? String.format(java.util.Locale.ROOT, "%.0f%%", edit[i] * 100)
                    : e.key().equals("lapse") ? String.format(java.util.Locale.ROOT, "%+.2f %s", dev.mcweather.Units.d(edit[i]), dev.mcweather.Units.name("K/km"))
                    : String.format(java.util.Locale.ROOT, dev.mcweather.Units.fahrenheit ? "%+.1f %s" : "%+.0f %s", dev.mcweather.Units.d(edit[i]), dev.mcweather.Units.name("K"));
            setMessage(Component.translatable("arwenweather.settings.env." + e.key()).append(": " + v));
        }

        @Override
        protected void applyValue() {
            edit[i] = Math.round((e.lo() + value * (e.hi() - e.lo())) / e.step()) * e.step();
            edit[i] = Math.round(edit[i] * 100) / 100.0;
            value = (edit[i] - e.lo()) / (e.hi() - e.lo());
            if (apply != null) apply.active = changed();
        }
    }

    /** Cloud distance in blocks, 500-block steps; saved on release. */
    private static final class DistSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
        private static final int N = (CloudSettings.DIST_MAX - CloudSettings.DIST_MIN) / CloudSettings.DIST_STEP;

        DistSlider(int x, int y) {
            super(x, y, 270, 20, Component.empty(), pos(CloudSettings.cloudDist));
            setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.cloud_dist.tip")));
            updateMessage();
        }

        private static double pos(int d) { return (d - CloudSettings.DIST_MIN) / (double) (CloudSettings.DIST_MAX - CloudSettings.DIST_MIN); }

        void set(int d) { CloudSettings.cloudDist = d; value = pos(d); updateMessage(); CloudSettings.save(); }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("arwenweather.settings.cloud_dist")
                    .append(String.format(java.util.Locale.ROOT, ": %,d ", CloudSettings.cloudDist).replace(',', ' '))
                    .append(Component.translatable("arwenweather.settings.blocks")));
        }

        @Override
        protected void applyValue() {
            int d = CloudSettings.DIST_MIN + (int) Math.round(value * N) * CloudSettings.DIST_STEP;
            value = pos(d);
            CloudSettings.cloudDist = d;
        }

        @Override
        public void onRelease(net.minecraft.client.input.MouseButtonEvent e) { super.onRelease(e); CloudSettings.save(); }
    }

    /** Blocks between the points of the local weather, finest on the right; taken over on release. */
    private static final class MicroSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
        private static final int[] V = {40, 30, 25, 20, 16, 12, 10, 8, 6, 5, 4, 3, 2};
        private int v = dev.mcweather.micro.Micro.spacing;

        MicroSlider(int x, int y) {
            super(x, y, 308, 20, Component.empty(), pos(dev.mcweather.micro.Micro.spacing));
            setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.micro_detail.tip")));
            active = dev.mcweather.micro.Micro.enabled;
            updateMessage();
        }

        private static double pos(int d) {
            int b = 0;
            for (int i = 1; i < V.length; i++) if (Math.abs(V[i] - d) < Math.abs(V[b] - d)) b = i;
            return b / (double) (V.length - 1);
        }

        @Override
        protected void updateMessage() { setMessage(Component.translatable("arwenweather.settings.micro_detail", v)); }

        @Override
        protected void applyValue() { int i = (int) Math.round(value * (V.length - 1)); value = i / (double) (V.length - 1); v = V[i]; }

        private void take() { if (v != dev.mcweather.micro.Micro.spacing) { dev.mcweather.micro.Micro.spacing = v; CloudSettings.save(); } }

        @Override
        public void onRelease(net.minecraft.client.input.MouseButtonEvent e) { super.onRelease(e); take(); }

        @Override
        public boolean keyPressed(net.minecraft.client.input.KeyEvent e) { boolean b = super.keyPressed(e); take(); return b; }
    }

    private void clouds() {
        addRenderableWidget(CycleButton.<Integer>builder(i -> Component.translatable("arwenweather.settings.cloud_res." + i), (Integer) CloudSettings.index())
                .withValues(0, 1, 2, 3, 4)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.cloud_res.tip")))
                .create(cx(-1), TOP, cw(-1), 20, Component.translatable("arwenweather.settings.cloud_res"),
                        (b, i) -> { CloudSettings.cloudScale = CloudSettings.SCALES[i]; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.cloudReuse ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.cloud_reuse.tip")))
                .create(cx(0), TOP + 2 * 24, cw(0), 20, Component.translatable("arwenweather.settings.cloud_reuse"),
                        (b, i) -> { CloudSettings.cloudReuse = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.realSky ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.real_sky.tip")))
                .create(cx(1), TOP + 2 * 24, cw(1), 20, Component.translatable("arwenweather.settings.real_sky"),
                        (b, i) -> { CloudSettings.realSky = i == 1; CloudSettings.save(); }));
        DistSlider dist = addRenderableWidget(new DistSlider(cx(0), TOP + 24));
        addRenderableWidget(Button.builder(Component.translatable("controls.reset"), b -> dist.set(CloudSettings.DIST_DEFAULT))
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.cloud_dist.reset")))
                .bounds(cx(0) + 274, TOP + 24, 34, 20).build());
    }

    private void view() {
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 0 ? CommonComponents.OPTION_ON : i == 2 ? CommonComponents.OPTION_OFF : Component.translatable("arwenweather.settings.rain_effect.nodrops"), (Integer) CloudSettings.rainMode())
                .withValues(0, 1, 2)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.rain_effect.tip")))
                .create(cx(0), TOP, cw(0), 20, Component.translatable("arwenweather.settings.rain_effect"),
                        (b, i) -> { CloudSettings.rainMode(i); CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.whiteout ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.whiteout.tip")))
                .create(cx(1), TOP, cw(1), 20, Component.translatable("arwenweather.settings.whiteout"),
                        (b, i) -> { CloudSettings.whiteout = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.farWeather ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.far_weather.tip")))
                .create(cx(0), TOP + 24, cw(0), 20, Component.translatable("arwenweather.settings.far_weather"),
                        (b, i) -> { CloudSettings.farWeather = i == 1; CloudSettings.save(); dev.mcweather.client.far.FarWeather.rescan(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.horizon ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.horizon.tip")))
                .create(cx(1), TOP + 24, cw(1), 20, Component.translatable("arwenweather.settings.horizon"),
                        (b, i) -> { CloudSettings.horizon = i == 1; CloudSettings.save(); }));
    }

    private void damage() {
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (dev.mcweather.wind.WindDamage.enabled ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.wind_damage.tip")))
                .create(cx(0), TOP, cw(0), 20, Component.translatable("arwenweather.settings.wind_damage"),
                        (b, i) -> { dev.mcweather.wind.WindDamage.enabled = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (dev.mcweather.hail.HailDamage.enabled ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.hail_damage.tip")))
                .create(cx(1), TOP, cw(1), 20, Component.translatable("arwenweather.settings.hail_damage"),
                        (b, i) -> { dev.mcweather.hail.HailDamage.enabled = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (dev.mcweather.strike.StrikeDamage.enabled ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.strike_damage.tip")))
                .create(cx(0), TOP + 24, cw(0), 20, Component.translatable("arwenweather.settings.strike_damage"),
                        (b, i) -> { dev.mcweather.strike.StrikeDamage.enabled = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 0 ? CommonComponents.OPTION_OFF : i == 1 ? CommonComponents.OPTION_ON : Component.translatable("arwenweather.settings.flooding.full"), (Integer) (!dev.mcweather.link.FloodMap.enabled ? 0 : dev.mcweather.link.FloodMap.wreck ? 2 : 1))
                .withValues(0, 1, 2)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.flooding.tip")))
                .create(cx(1), TOP + 24, cw(1), 20, Component.translatable("arwenweather.settings.flooding"),
                        (b, i) -> { dev.mcweather.link.FloodMap.enabled = i > 0; dev.mcweather.link.FloodMap.wreck = i == 2; CloudSettings.save(); }));
    }

    private void local() {
        MicroSlider detail = addRenderableWidget(new MicroSlider(cx(0), TOP + 24));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (dev.mcweather.micro.Micro.enabled ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.micro.tip")))
                .create(cx(-1), TOP, cw(-1), 20, Component.translatable("arwenweather.settings.micro"),
                        (b, i) -> { dev.mcweather.micro.Micro.enabled = i == 1; detail.active = i == 1; CloudSettings.save(); }));
    }

    private void maps() {
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.exportMaps ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.export.tip")))
                .create(cx(0), TOP, cw(0), 20, Component.translatable("arwenweather.settings.export_s"),
                        (b, i) -> { CloudSettings.exportMaps = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> i == 1 ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF, (Integer) (CloudSettings.exportSoundings ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.soundings.tip")))
                .create(cx(1), TOP, cw(1), 20, Component.translatable("arwenweather.settings.soundings_s"),
                        (b, i) -> { CloudSettings.exportSoundings = i == 1; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> Component.translatable("arwenweather.settings.export_every." + CloudSettings.EXPORT_S[i]), (Integer) CloudSettings.exportIndex())
                .withValues(0, 1, 2, 3, 4, 5, 6)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.export_every.tip")))
                .create(cx(-1), TOP + 24, cw(-1), 20, Component.translatable("arwenweather.settings.export_every"),
                        (b, i) -> { CloudSettings.exportEvery = CloudSettings.EXPORT_S[i]; CloudSettings.save(); }));
        addRenderableWidget(CycleButton.<Integer>builder(i -> Component.translatable("arwenweather.settings.map_area." + i), (Integer) (CloudSettings.exportInner ? 1 : 0))
                .withValues(0, 1)
                .withTooltip(i -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.map_area.tip")))
                .create(cx(-1), TOP + 2 * 24, cw(-1), 20, Component.translatable("arwenweather.settings.map_area"),
                        (b, i) -> { CloudSettings.exportInner = i == 1; CloudSettings.save(); }));
        addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.export_open_s"), b -> MapExporter.openFolder())
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.export_open")))
                .bounds(cx(0), TOP + 3 * 24, cw(0), 20).build());
        addRenderableWidget(Button.builder(Component.translatable("arwenweather.settings.soundings_open_s"), b -> SoundingExporter.openFolder())
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("arwenweather.settings.soundings_open")))
                .bounds(cx(1), TOP + 3 * 24, cw(1), 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float pt) {
        super.render(g, mx, my, pt);
        g.drawCenteredString(font, title, width / 2, 14, 0xFFFFFFFF);
        if (tab == 5 || tab == 6) g.drawCenteredString(font, Component.translatable("arwenweather.settings.env.note"), width / 2, 80, 0xFFB0B0B0);
        if (tab == 7) {
            String t = dev.mcweather.link.WeatherState.modelTime;
            g.drawCenteredString(font, dev.mcweather.ArwenWeather.setClockable() && !t.isEmpty() ? Component.translatable("arwenweather.settings.clock.is", t.replace('T', ' '))
                    : Component.translatable("arwenweather.settings.clock.off"), width / 2, 80, 0xFFB0B0B0);
        }
    }

    @Override
    public void onClose() { minecraft.setScreen(parent); }
}
