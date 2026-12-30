package dev.mcweather.synop;

/**
 * Terrain Diffusion's rough map for a world of type "ArWen": height, temperature and rain of the continent (Land),
 * one value per 7.68 km. The mod's own network then adds the detail as in every other world. Channels as
 * SyntheticMapFactory.sample returns them: signed root of the height, mean temperature (C), its seasonal spread (0.01
 * K), rain (mm a year), seasonality of the rain (%).
 */
public final class Steer {
    private Steer() {}
    static final double PIX = 7680;
    /** K warmer (+) or colder than the middle of the map. */
    static double northSouth(Land l, double lat, double y) {
        double old = -8 * Math.sin(2 * Math.PI * y / Land.L);
        double s = l.far(y); if (s == 0) return old;
        return (1 - s) * old + s * (byLatitude(lat + y / 111.2e3) - (31 - 0.62 * Math.max(0, lat - 15)));
    }
    private static double byLatitude(double p) {
        p = p + 90 - 360 * Math.floor((p + 90) / 360); p = Math.abs(p <= 180 ? p - 90 : 270 - p); double t = 31 - 0.62 * (p - 15), n = Math.max(0, p - 50); t = Math.max(-18, t - 0.012 * n * n);
        return t - 1.5 * Math.log1p(Math.exp((t - 26.5) / 1.5));
    }

    /**
     * Mean sea-level temperature (C) of a year. The world repeats every 8192 km, so it does too; near the middle 0.6
     * K per degree.
     */
    public static double seaLevelT(Land l, double lat, double x, double y) {
        return 31 - 0.62 * Math.max(0, lat - 15) + northSouth(l, lat, y) + 2 * l.at(l.dry, x, y) - 4 * l.at(l.cool, x, y);
    }

    public static double rainYear(Land l, double x, double y) {
        double dry = l.at(l.dry, x, y), wet = 700 + 500 * Math.max(-0.5, Math.min(1, (-y - 100e3) / 1000e3));
        double land = Math.max(90, wet * (1 - 0.95 * Math.min(1, dry)) + 450 * l.at(l.ridge, x, y)), f = l.at(l.lnd, x, y);
        return f * land + (1 - f) * (1000 - 600 * l.at(l.cool, x, y));
    }

    /** The sea and its shore stay where they are. */
    public static void rugged(Land l, double k, float[] h, int i1, int j1, int i2, int j2) {
        int w = j2 - j1;
        for (int i = i1; i < i2; i++) for (int j = j1; j < j2; j++) {
            int o = (i - i1) * w + j - j1; double e = h[o]; if (e <= 0) continue;
            double t = Math.min(1, e / 150), v = e + (k - 1) * (e - Math.max(0, l.smooth((j + 0.5) * 30, -(i + 0.5) * 30))) * t * t * (3 - 2 * t), low = 0.3 * e;
            if (v < 2 * low) v = low + low * Math.exp((v - 2 * low) / low);
            if (k > 1 && v > 5000) v = 5000 + 1500 * (1 - Math.exp(-(v - 5000) / 1500));
            h[o] = (float) v;
        }
    }

    static double plain(double e) { return e >= 15 ? e : 5.3 + 9.7 * Math.exp((e - 15) / 9.7); }

    /** Lakes, the sea and the shore itself are as planned. As rugged(). */
    public static void dryLand(Land l, float[] h, int i1, int j1, int i2, int j2) {
        int w = j2 - j1;
        for (int i = i1; i < i2; i++) for (int j = j1; j < j2; j++) {
            int o = (i - i1) * w + j - j1; double e = h[o]; if (!(e < 15)) continue;
            double u = (j + 0.5) * 30, v = -(i + 0.5) * 30;
            double x = u + 2400 * Math.sin(v / 3100 + 1.7 * Math.sin(u / 4700)) + 800 * Math.sin(v / 830 + 1.9 * Math.sin(u / 1190)) + 250 * Math.sin(v / 260 + u / 410);
            double y = v + 2400 * Math.sin(u / 3500 + 1.7 * Math.sin(v / 4300)) + 800 * Math.sin(u / 910 + 1.9 * Math.sin(v / 1070)) + 250 * Math.sin(u / 230 - v / 370), t = Math.max(0, Math.min(1, (Math.min(l.smooth(x, y), l.at(l.elev, x, y)) - 6) / 8)); if (t == 0) continue;
            h[o] = (float) (e + t * t * (3 - 2 * t) * (plain(e) - e));
        }
    }

    /** r: [5][rows][cols], first column x1 and row y1 (row = south). */
    public static void apply(Land l, double lat, float[][][] r, int x1, int y1) {
        int h = r[0].length, w = r[0][0].length;
        for (int a = 0; a < h; a++) for (int b = 0; b < w; b++) {
            double x = (x1 + b + 0.5) * PIX, y = -(y1 + a + 0.5) * PIX, e = l.at(l.elev, x, y), p = rainYear(l, x, y);
            double own = Math.max(-1, Math.min(1.5, (r[3][a][b] - 700) / 700));              // the mod's own noise: patches of wetter and drier land
            p *= Math.exp(0.25 * own);
            double lapse = Math.max(-9.8, Math.min(-4, -6.5 + 0.0015 * p)) / 1000, in = l.at(l.inner, x, y), dry = l.at(l.dry, x, y), f = l.at(l.lnd, x, y);
            r[0][a][b] = (float) (Math.signum(e) * Math.sqrt(Math.abs(e)));
            r[1][a][b] = (float) Math.max(-15, Math.min(35, seaLevelT(l, lat, x, y) + lapse * Math.max(0, e)));
            r[2][a][b] = (float) (350 + 150 * f + 400 * in);
            r[3][a][b] = (float) p;
            r[4][a][b] = (float) (35 + 35 * Math.min(1, dry));
        }
    }
}
