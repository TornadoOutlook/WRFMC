package dev.mcweather.station;

/**
 * What a real instrument shows on top of the model's smooth values: turbulence, plumes and gusts outdoors, stirring
 * air and a flickering fire indoors, sensor noise. A pure function of place and day time, so reading twice gives the
 * same value.
 */
final class StationNoise {
    private StationNoise() {}

    /** Indoor state: air changes per hour and fire strength 0-1. */
    record In(double ach, double fire) {}

    /**
     * Adds the fluctuations in place. v as in {@link StationLog#NAMES}; ticks of day time; sun 0-1 after cloud; in =
     * null in the open. Quantities that are 0 (wind indoors, no rain) stay 0.
     */
    static void apply(float[] v, long seed, long ticks, double sun, In in) {
        double s = ticks * 3.6, wind = Math.max(0, v[4]), t0 = v[0], td0 = v[1], out0 = v[11];
        double amp = 0.12 + 0.55 * sun / (1 + wind / 12) + 0.10 * Math.exp(-wind / 2);
        double air = amp * (0.8 * n(1, s, 2700) + 0.7 * n(2, s, 700) + 0.6 * n(seed + 3, s, 190) + 0.4 * n(seed + 4, s, 80));
        double damp = (0.15 + 0.35 * sun) * (0.9 * n(5, s, 3300) + 0.7 * n(6, s, 800) + 0.5 * n(seed + 7, s, 160));
        double dt = air, dd = damp;
        if (in != null) {
            double diff = t0 - out0, leak = Math.min(1, in.ach / 4);
            // the room lags what happens outside; a draught or a fire makes its air uneven
            double a = 0.10 + 0.010 * Math.min(40, Math.abs(diff)) * (0.5 + leak) + 0.16 * in.fire;
            dt = a * (0.8 * n(seed + 11, s, 2400) + 0.8 * n(seed + 12, s, 620) + 0.55 * n(seed + 13, s, 170) + 0.35 * n(seed + 14, s, 80));
            double puff = Math.max(0, n(seed + 15, s, 420) - 0.75);
            dt -= 0.045 * diff * leak * puff;
            dd = 0.10 * n(seed + 16, s, 1900) + (0.10 + 0.15 * leak) * n(seed + 17, s, 480) + 0.08 * n(seed + 18, s, 110);
        }
        double t = t0 + dt + 0.04 * n(seed + 21, s, 72), td = Math.min(t, td0 + dd);
        if (finite(t0) && finite(td0)) {
            v[0] = (float) t; v[1] = (float) td;
            // relative to the model's own humidity, so fog stays at 100 %
            double k = es(td) / es(td0) * es(t0) / es(t);
            if (finite(v[2])) v[2] = v[2] >= 99.5f ? Math.min(100, v[2]) : (float) Math.max(1, Math.min(100, v[2] * k));
            if (v[2] >= 99.5f) v[1] = v[0];
        }
        v[11] = in == null ? v[0] : (float) (out0 + air);
        if (finite(v[3])) v[3] += (float) (0.05 * n(8, s, 1500) + 0.03 * n(seed + 22, s, 90));
        // means over about a minute: some 12 % turbulence, direction unsteady when it is weak
        double g = 0.09 * n(9, s, 900) + 0.10 * n(seed + 23, s, 200) + 0.06 * n(seed + 24, s, 80);
        if (v[4] > 0) v[4] *= (float) Math.max(0.2, 1 + g);
        if (finite(v[5])) {
            double sw = Math.min(40, 4 + 14 / Math.max(0.4, wind)) * (0.7 * n(10, s, 1100) + 0.7 * n(seed + 25, s, 210) + 0.4 * n(seed + 26, s, 80));
            v[5] = (float) (((v[5] + sw) % 360 + 360) % 360);
        }
        if (v[6] > 0) v[6] = Math.max(v[4], v[6] * (float) Math.max(0.3, 1 + 0.6 * g + 0.10 * n(seed + 27, s, 75)));
        double r = 1 + 0.14 * n(seed + 28, s, 240) + 0.10 * n(seed + 29, s, 80);
        if (v[7] > 0) v[7] *= (float) Math.max(0.3, r);
        if (v[8] > 0) v[8] *= (float) Math.max(0.3, r);
    }

    private static boolean finite(double x) { return !Double.isNaN(x) && !Double.isInfinite(x); }

    private static double es(double t) { return 6.112 * Math.exp(17.62 * t / (243.12 + t)); }

    /** Smooth random curve through time (seconds), about unit spread, one knot every period. */
    static double n(long seed, double s, double period) {
        double x = s / period + (hash(seed, 0x5bd1L) & 1023) / 1024.0;
        long i = (long) Math.floor(x);
        double f = x - i, a = g(seed, i - 1), b = g(seed, i), c = g(seed, i + 1), d = g(seed, i + 2);
        return b + 0.5 * f * (c - a + f * (2 * a - 5 * b + 4 * c - d + f * (3 * (b - c) + d - a)));
    }

    /** Near-normal value with spread 1.1 (three uniforms), within +-3.3. */
    private static double g(long seed, long i) {
        long h = hash(seed, i);
        double u = (h & 0xFFFFF) + (h >>> 20 & 0xFFFFF) + (h >>> 40 & 0xFFFFF);
        return (u / 0x100000 - 1.5) * 2.2;
    }

    private static long hash(long a, long b) {
        long h = a * 0x9E3779B97F4A7C15L ^ (b + 0x632BE59BD9B4E019L) * 0xC2B2AE3D27D4EB4FL;
        h = (h ^ h >>> 30) * 0xBF58476D1CE4E5B9L; h = (h ^ h >>> 27) * 0x94D049BB133111EBL;
        return h ^ h >>> 31;
    }
}
