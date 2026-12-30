package dev.mcweather.client;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.WeatherState;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Saves every sounding picked on the weather map as a SHARPpy (SPC tabular) text file in arwen-soundings/. */
final class SoundingExporter {
    private SoundingExporter() {}

    private static WeatherState.Probe seen;
    /** The sounding written last (the map screen marks it as saved). */
    static volatile WeatherState.Probe saved;

    static Path root() { return FabricLoader.getInstance().getGameDir().resolve("arwen-soundings"); }

    static void openFolder() {
        try {
            Files.createDirectories(root());
            net.minecraft.util.Util.getPlatform().openPath(root());
        } catch (Exception e) { ArwenWeather.LOG.warn("opening {}", root(), e); }
    }

    static void tick(Minecraft mc) {
        WeatherState.Probe p = WeatherState.probe;
        if (p == seen) return;
        seen = p;
        if (!CloudSettings.exportSoundings || mc.level == null || p == null || !p.ok() || p.temp() == null || p.temp().length < 2) return;
        try {
            LocalDateTime t;
            try { t = LocalDateTime.parse(WeatherState.modelTime.substring(0, 19)); }
            catch (RuntimeException e) { t = LocalDateTime.now(); }
            String at = String.format(Locale.ROOT, "x%d_z%d", (int) Math.floor(p.x()), (int) Math.floor(p.z()));
            Files.createDirectories(root());
            Path f = root().resolve(t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + "_" + at + ".txt");
            Files.writeString(f, text(p, at, t));
            saved = p;
        } catch (Exception e) { ArwenWeather.LOG.warn("saving the sounding", e); }
    }

    /** %TITLE% / %RAW% / %END% as SHARPpy's SPC decoder reads it: hPa, m above sea level, C, C, degrees, knots. */
    static String text(WeatherState.Probe p, String at, LocalDateTime t) {
        StringBuilder b = new StringBuilder("%TITLE%\n");
        b.append(' ').append(at).append("   ").append(t.format(DateTimeFormatter.ofPattern("yyMMdd/HHmm"))).append("\n\n");
        b.append("   LEVEL       HGHT       TEMP       DWPT       WDIR       WSPD\n");
        b.append("-------------------------------------------------------------------\n%RAW%\n");
        double lastH = Double.NEGATIVE_INFINITY, lastP = Double.POSITIVE_INFINITY;
        for (int i = 0; i < p.p().length; i++) {
            double h = p.heightM()[i], pr = p.p()[i], tc = p.temp()[i], td = Math.min(p.dew()[i], tc), u = p.wx()[i], v = -p.wz()[i];
            if (!Double.isFinite(h + pr + tc + td + u + v) || h <= lastH || pr >= lastP) continue;
            lastH = h; lastP = pr;
            double dir = Math.round(Math.toDegrees(Math.atan2(-u, -v)) * 100) / 100.0;
            dir = (dir + 360) % 360;
            b.append(String.format(Locale.ROOT, "%8.2f,  %8.2f,  %8.2f,  %8.2f,  %8.2f,  %8.2f%n".replace("%n", "\n"),
                    pr, h, tc, td, dir, Math.hypot(u, v) * 1.943844));
        }
        return b.append("%END%\n").toString();
    }
}
