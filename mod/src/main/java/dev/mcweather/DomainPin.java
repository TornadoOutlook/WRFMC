package dev.mcweather;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;

final class DomainPin {
    private DomainPin() {}

    private static volatile double[] at;

    static boolean on() { return at != null; }
    /** Block x, z, or null while following. */
    static double[] at() { return at; }

    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_domain.txt"); }

    static void load(MinecraftServer s) {
        at = null;
        try {
            Path f = file(s);
            if (!Files.exists(f)) return;
            String[] p = Files.readString(f).trim().split("\\s+");
            double x = Double.parseDouble(p[0]), z = Double.parseDouble(p[1]);
            if (Double.isFinite(x) && Double.isFinite(z)) at = new double[]{x, z};
            ArwenWeather.LOG.info(text());
        } catch (Exception e) { ArwenWeather.LOG.warn("fixed domain not read", e); }
    }

    static void set(MinecraftServer s, double x, double z) {
        at = new double[]{x, z};
        try { Files.writeString(file(s), x + " " + z + "\n"); }
        catch (Exception e) { ArwenWeather.LOG.warn("fixed domain not saved", e); }
    }

    static void clear(MinecraftServer s) {
        at = null;
        try { Files.deleteIfExists(file(s)); }
        catch (Exception e) { ArwenWeather.LOG.warn("fixed domain not removed", e); }
    }

    static String text() {
        double[] a = at;
        return a == null ? "the weather domain follows you" : String.format("the weather domain is fixed over x %d, z %d", (int) Math.floor(a[0]), (int) Math.floor(a[1]));
    }
}
