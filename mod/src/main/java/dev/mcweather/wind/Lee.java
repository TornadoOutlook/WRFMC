package dev.mcweather.wind;

import dev.mcweather.link.WorldScale;

/**
 * Terrain shelter: how much of the open-ground wind reaches a spot, from the ground upwind of it (sub-grid terrain
 * only; the weather model already has the big mountains).
 */
public final class Lee {
    private Lee() {}

    /** Ground height (block y, no trees) or UNKNOWN. */
    public interface Heights { int at(int x, int z); /** Terrain only: nothing stands on it that would have to be filtered out. */ default boolean bare() { return false; } }
    public static final int UNKNOWN = Integer.MIN_VALUE;

    /** The land without its chunks: the flood map's terrain near the player, the weather model's beyond. Any thread. */
    public static final Heights LAND = new Heights() {
        public int at(int x, int z) {
            double g = dev.mcweather.link.FloodMap.ground(x + 0.5, z + 0.5);
            if (g != g) {
                dev.mcweather.link.WeatherState.Grid t = dev.mcweather.link.WeatherState.terrain;
                if (t == null || x < t.x0() || z < t.z0() || x >= t.x0() + t.n() * t.dx() || z >= t.z0() + t.n() * t.dx()) return UNKNOWN;
                g = t.sample("h", x + 0.5, z + 0.5);
            }
            return g == g ? (int) Math.round(g / WorldScale.k) + WorldScale.sea() : UNKNOWN;
        }
        public boolean bare() { return true; }
    };

    static final double RANGE_M = 1200, FADE_M = 600;
    /** Blocks up and down the wind that factor() looks at, at most. */
    public static final int MAX_BLOCKS = 128;
    private static final double[] SEP_X = {0, 2, 4, 6, 10, 15, 20, 30}, SEP_R = {0.2, 0.22, 0.35, 0.5, 0.68, 0.82, 0.9, 1};
    private static final double[] ATT_X = {0, 3, 8, 15}, ATT_R = {0.8, 0.88, 0.96, 1};

    /** Upwind sample distances in blocks for the current world scale. */
    private static int[] dist;
    private static double distH = -1;

    public static int rangeBlocks() { return (int) Math.max(4, Math.min(MAX_BLOCKS, RANGE_M / WorldScale.h)); }

    private static int[] distances() {
        if (distH == WorldScale.h && dist != null) return dist;
        int r = rangeBlocks();
        java.util.ArrayList<Integer> l = new java.util.ArrayList<>();
        double d = 1;
        while (d <= r) {
            int i = (int) Math.round(d);
            if (l.isEmpty() || l.get(l.size() - 1) < i) l.add(i);
            d = d < 8 ? d + 1 : d * 1.08;
        }
        if (l.get(l.size() - 1) < r) l.add(r);
        dist = l.stream().mapToInt(Integer::intValue).toArray();
        distH = WorldScale.h;
        return dist;
    }

    private static double table(double[] xs, double[] ys, double x) {
        if (x <= xs[0]) return ys[0];
        for (int i = 1; i < xs.length; i++)
            if (x < xs[i]) return ys[i - 1] + (ys[i] - ys[i - 1]) * (x - xs[i - 1]) / (xs[i] - xs[i - 1]);
        return ys[ys.length - 1];
    }

    private static double smooth(double a, double b, double x) {
        double t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    /** Ground with tree trunks and posts filtered out: lowest of a 5-point cross. */
    public static int ground(Heights h, int x, int z) {
        int m = h.at(x, z);
        if (m == UNKNOWN || h.bare()) return m;
        int[] o = {2, 0, -2, 0, 0, 2, 0, -2};
        for (int i = 0; i < 8; i += 2) {
            int v = h.at(x + o[i], z + o[i + 1]);
            if (v != UNKNOWN && v < m) m = v;
        }
        return m;
    }

    /**
     * Shelter factor at (x, z) for wind blowing towards (ux, uz) (need not be unit length). Unknown ground upwind is
     * treated as open.
     */
    public static float factor(Heights h, double x, double z, double ux, double uz) {
        double l = Math.hypot(ux, uz);
        if (!(l > 1e-6)) return 1;
        ux /= l; uz /= l;
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        int h0 = ground(h, bx, bz);
        if (h0 == UNKNOWN) return 1;
        int[] d = distances();
        int n = d.length;
        double[] hm = new double[n + 1], dm = new double[n + 1];
        boolean[] ok = new boolean[n + 1];
        ok[0] = true;
        double k = WorldScale.k, hs = WorldScale.h;
        for (int i = 0; i < n; i++) {
            int g = ground(h, (int) Math.floor(x - ux * d[i]), (int) Math.floor(z - uz * d[i]));
            ok[i + 1] = g != UNKNOWN;
            hm[i + 1] = ok[i + 1] ? (g - h0) * k : 0;
            dm[i + 1] = d[i] * hs;
        }
        double minH = Math.max(10, 0.9 * k), base = Math.max(Math.max(3 * hs, 20), 5 * k);
        double shelter = 1, lift = 0;
        double steep = 0;
        for (int j = 1; j <= n; j++) {
            if (!ok[j]) continue;
            for (int i = 0; i < j; i++) {
                if (!ok[i] || dm[j] - dm[i] < base) continue;
                double s = (hm[j] - hm[i]) / (dm[j] - dm[i]);
                if (s > steep) steep = s;
            }
            double fade = 1 - smooth(FADE_M, RANGE_M, dm[j]);
            if (fade <= 0) break;
            double H = hm[j];
            if (H >= minH) {
                double X = dm[j] / H, sig = smooth(0.3, 0.6, steep);
                // attached flow: the deficit scales with the slope (about 0.8 x slope, as the crest speed-up), at
                // most 20 %
                double att = 1 - Math.min(0.2, 0.8 * steep) * (1 - table(ATT_X, ATT_R, X)) / 0.2;
                double r = sig * table(SEP_X, SEP_R, X) + (1 - sig) * att;
                r = 1 - (1 - r) * fade;
                if (r < shelter) shelter = r;
            } else if (-H >= minH && dm[j] >= base) {
                lift = Math.max(lift, Math.min(0.5, -H / dm[j]) * fade);
            }
        }
        if (lift > 0) {
            double ahead = 0;
            for (int i = 0; i < n; i++) {
                double dd = d[i] * hs;
                if (dd < base) continue;
                double fade = 1 - smooth(FADE_M, RANGE_M, dd);
                if (fade <= 0) break;
                int g = ground(h, (int) Math.floor(x + ux * d[i]), (int) Math.floor(z + uz * d[i]));
                if (g == UNKNOWN) continue;
                ahead = Math.max(ahead, (g - h0) * k / dd * fade);
            }
            lift = Math.max(0, lift - ahead);
        }
        double f = shelter * (1 + Math.min(0.35, 0.8 * lift));
        return (float) Math.max(0.2, Math.min(1.35, f));
    }

    /** Factor for damage: peaks are gusts, and gusts lose less in a wake than the mean wind does. */
    public static float gust(float f) { return f >= 1 ? f : (float) Math.pow(f, 0.75); }
}
