package dev.mcweather.wind;

import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;

/** Model wind near the ground, with the extra force of rotating air. */
public final class WindField {
    private WindField() {}

    public static final float GUST_MAX = 55f;

    /** 1 in straight wind, up to 1.5 where the air spins hard. */
    public static float spin(WeatherState.Grid g, double x, double z) {
        double d = g.dx(), m = 2 * d * WorldScale.h;
        if (x - d < g.x0() || z - d < g.z0() || x + d >= g.x0() + g.n() * d || z + d >= g.z0() + g.n() * d) return 1f;
        double vo = (g.sample("wz", x + d, z) - g.sample("wz", x - d, z) - g.sample("wx", x, z + d) + g.sample("wx", x, z - d)) / m;
        return factor(Math.abs(vo), d * WorldScale.h);
    }

    /**
     * A finer grid resolves sharper shear everywhere, so "strong" starts at a higher value there (0.010 1/s at 600 m,
     * 0.025 at 200 m).
     */
    static float factor(double vo, double dxM) {
        double t = 0.010 * Math.pow(600.0 / Math.max(50, dxM), 0.83);
        double f = (vo - t) / t;
        return f > 0 ? 1f + 0.5f * (float) Math.min(1, f) : 1f;
    }

    /** {mean x, mean z, gust speed, spin factor} at a block position, or null without usable wind. */
    public static float[] at(WeatherState.Snapshot s, double x, double z) {
        WeatherState.Grid g = s == null ? null : s.at(x, z);
        if (g == null) return null;
        float u = g.sample("wx", x, z), w = g.sample("wz", x, z);
        if (!Float.isFinite(u) || !Float.isFinite(w)) return null;
        float sp = (float) Math.hypot(u, w), gu = g.sample("gust", x, z);
        if (!Float.isFinite(gu) || gu < sp) gu = sp;
        return new float[]{u, w, Math.min(gu, GUST_MAX), spin(g, x, z)};
    }
}
