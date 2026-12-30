package dev.mcweather.client;

import dev.mcweather.link.WorldScale;
import dev.mcweather.synop.Continent;

final class Latitudes {
    private Latitudes() {}
    static final int STEP = 5;
    private static final double M = 111.2e3;

    /** Degrees counted on northwards over the pole, and below 0 southwards. */
    static double at(double z) { return Continent.latitude(dev.mcweather.micro.Micro.lat) - z * WorldScale.h / M; }
    static double z(double degrees) { return (Continent.latitude(dev.mcweather.micro.Micro.lat) - degrees) * M / WorldScale.h; }

    static String name(double degrees, int digits) {
        double p = ((degrees + 90) % 360 + 360) % 360; p = p <= 180 ? p - 90 : 270 - p;
        String v = String.format(java.util.Locale.ROOT, "%." + digits + "f", Math.abs(p));
        return v + "\u00b0" + (Double.parseDouble(v) == 0 ? "" : p > 0 ? "N" : "S");
    }
    /** The marks between two z, from north to south. */
    static double[] marks(double north, double south) {
        int a = (int) Math.floor(at(north) / STEP), b = (int) Math.ceil(at(south) / STEP);
        return java.util.stream.IntStream.rangeClosed(b, a).mapToDouble(i -> (double) i * STEP).map(v -> -v).sorted().map(v -> -v).toArray();
    }
}
