package dev.mcweather.link;

/**
 * Hail at the ground: largest stone diameter (mm) and fall rate (mm/h of water). The one source for the falling hail,
 * the stones on the ground, the hail cover (HailMap) and the damage. From the sidecar's own hail fields ("hail",
 * "hailr") when it sends them; else a cautious guess from the radar and rain (small hail only, below every damage
 * threshold). /arwen hail sets it everywhere for a while (tests).
 */
public final class Hail {
    private Hail() {}

    public record At(float mm, float rate) {
        public boolean any() { return mm > 0 && rate > 0; }
    }
    public static final At NONE = new At(0, 0);

    /** Ice density (g/cm3); a stone's fall speed (m/s) is about 14 sqrt(D in cm). */
    public static final double RHO_ICE = 0.9;

    private static volatile float ovMm, ovRate;
    private static volatile long ovUntil;

    /** /arwen hail: mm stones at rate mm/h for s wall seconds, everywhere (0 s ends it). */
    public static void override(float mm, float rate, int seconds) {
        ovMm = mm; ovRate = rate;
        ovUntil = seconds <= 0 ? 0 : System.currentTimeMillis() + seconds * 1000L;
    }

    public static boolean overridden() { return System.currentTimeMillis() < ovUntil; }

    public static At at(WeatherState.Snapshot s, double x, double z) {
        if (System.currentTimeMillis() < ovUntil) return new At(ovMm, ovRate);
        if (s == null) return NONE;
        WeatherState.Grid g = s.at(x, z);
        if (g == null) return NONE;
        float d = g.sample("hail", x, z), r = g.sample("hailr", x, z);
        if (g.fields().containsKey("hail")) {
            return Float.isFinite(d) && Float.isFinite(r) && d >= 0.5f && r > 0.01f ? new At(d, r) : NONE;
        }
        float dbz = g.sample("dbz", x, z), rain = g.sample("rain", x, z), t2 = g.sample("t2", x, z) - 273.15f;
        if (!(dbz >= 52f) || !(rain > 15f)) return NONE;
        float f = Math.min(1f, (dbz - 52f) / 10f);
        float mm = 5f + 6f * f;
        if (t2 > 26f) mm -= (t2 - 26f) * 0.6f;
        if (mm < 4f) return NONE;
        return new At(mm, rain * 0.1f * (0.3f + 0.7f * f));
    }

    /** Fall speed (m/s) of a stone of d mm. */
    public static double vt(double dMm) { return 14.0 * Math.sqrt(Math.max(0.05, dMm / 10.0)); }

    /** Mass (kg) of a stone of d mm. */
    public static double mass(double dMm) { double c = dMm / 10.0; return RHO_ICE * Math.PI / 6 * c * c * c / 1000.0; }

    /** Stone sizes are drawn as Dmax (0.4 + 0.6 u^2), u uniform: the mean of (0.4 + 0.6 u^2)^3. */
    public static final double MEAN_CUBE = 0.064 + 0.096 + 0.0864 + 0.216 / 7;

    /** One stone's diameter (mm) for a hail of largest stone dMax. */
    public static double draw(double dMax, double u) { return dMax * (0.4 + 0.6 * u * u); }

    /** Stones per m2 per s for a hail of largest stone dMax mm falling at rate mm/h of water. */
    public static double numberFlux(At h) {
        if (!h.any()) return 0;
        return h.rate / 3600.0 / (mass(h.mm) * MEAN_CUBE);
    }
}
