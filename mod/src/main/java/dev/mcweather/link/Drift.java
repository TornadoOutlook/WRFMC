package dev.mcweather.link;

import dev.mcweather.wind.Lee;

/**
 * Gentle slopes keep their flow attached and only get the mild lee of the Lee factor. Obstacles one or two blocks
 * wide (trunks, posts) are ignored: the lateral minimum over three columns. - windward drift: in front of a
 * near-vertical face (a block or more within one) up to 0.5 H, gone by 4 H. - cornice lip: a little extra snow on an
 * exposed edge with a steep drop just downwind. - supply: a drift fills hour by hour with what the wind drives past,
 * as far as the loose snow over the fetch allows; open ground and crests lose loose snow (scour), so big drifts need
 * a big storm.
 */
public final class Drift {
    private Drift() {}

    public static final int REACH = 48, AHEAD = 8, SIDE = 3, PAD = REACH + 2 + SIDE, W = 16 + 2 * PAD;
    static final double LEE_LEN = 10, WIND_LEN = 4, WIND_DEPTH = 0.5, LIP = 0.4, MAX_H = 6;
    static final double FETCH = 150, CM_PER_BLOCK = 48, SCOUR_OPEN = 0.3, BARE = 0.5;
    public static final int MAX_LAYERS = 32;

    /** Drift strength 0..1 from the drift wind (m/s) and the air temperature (C). */
    public static float strength(double u, double t2) {
        double ut = t2 > -1 ? 9.9 : 7.7, full = 22;
        if (u <= ut) return 0;
        return (float) Math.min(1, (Math.pow(u, 4) - Math.pow(ut, 4)) / (Math.pow(full, 4) - Math.pow(ut, 4)));
    }

    /**
     * Snow a wind of u m/s drives past per block of width (blocks^2 of lying snow an hour): u^3.8 / 233847 kg a metre
     * and second (Tabler 1991), at 300 kg/m3, from the wind that starts it. 10 m/s: 0.7, 13 m/s: 1.8, 20 m/s: 9.
     */
    public static double flux(double u, double t2) {
        return u <= (t2 > -1 ? 9.9 : 7.7) ? 0 : Math.pow(u, 3.8) / 233847 * 3600 / 300 / (CM_PER_BLOCK / 100);
    }

    /** The most a lee can get per block of its width (blocks^2) from loose snow (cm) over the fetch, times str. */
    public static double supply(float loose, float str) {
        return loose / CM_PER_BLOCK * str * FETCH;
    }

    /** Loose snow that the wind can move (cm): what fell in the last days. */
    public static float loose(float depth, float fresh, float t2) { return Math.min(depth, fresh); }

    public static final class Chunk {
        public final float[] eq = new float[256], obst = new float[256], lip = new float[256], lat = new float[25];
        /**
         * 1 on a narrow top (wall, fence, pillar: a drop of 2+ blocks on both sides along x or z): the wind clears
         * it.
         */
        public final float[] top = new float[256];
        public boolean complete = true, far = true;
        /** Server tick from which another attempt makes sense. */
        public int tried;
    }

    private static double lee(double X) {
        if (X <= 0.5) return 0.5;
        if (X <= 2) return 0.5 + 0.4 * (X - 0.5) / 1.5;
        return Math.max(0, 0.9 * (LEE_LEN - X) / (LEE_LEN - 2));
    }

    /** h: snow-free ground (block y above the top solid block, Lee.UNKNOWN when not loaded); wind towards (ux, uz). */
    public static Chunk shape(Lee.Heights h, int x0, int z0, double ux, double uz) {
        Chunk c = new Chunk();
        double l = Math.hypot(ux, uz);
        ux /= l; uz /= l;
        int[] g = new int[W * W];
        boolean[] known = new boolean[W * W];
        for (int j = 0; j < W; j++) for (int i = 0; i < W; i++) {
            int v = h.at(x0 - PAD + i, z0 - PAD + j);
            known[j * W + i] = v != Lee.UNKNOWN;
            g[j * W + i] = v;
        }
        boolean[] miss = {false};
        Lee.Heights hk = (x, z) -> {
            int v = h.at(x, z);
            if (v != Lee.UNKNOWN) return v;
            miss[0] = true;
            return Lee.LAND.at(x, z);
        };
        for (int j = 0; j < 5; j++) for (int i = 0; i < 5; i++)
            c.lat[j * 5 + i] = Lee.factor(hk, x0 + 4 * i + 0.5, z0 + 4 * j + 0.5, ux, uz);
        if (miss[0]) c.far = false;

        double px = -uz, pz = ux;
        int[] o = new int[REACH + 1], a = new int[AHEAD + 1];
        int n = 16 + 2 * SIDE; float[] fe = new float[n * n], fo = new float[n * n];
        for (int f = 0; f < n * n; f++) {
            int x = x0 + f % n - SIDE, z = z0 + f / n - SIDE;
            int g0 = g[(z - z0 + PAD) * W + (x - x0 + PAD)];
            if (g0 == Lee.UNKNOWN) { c.complete = false; continue; }
            // lateral minimum (3 columns across the wind) along the wind: upwind o[s], downwind a[s]
            o[0] = g0; a[0] = g0;
            for (int s = 1; s <= REACH; s++) o[s] = across(g, known, x0, z0, x + 0.5 - ux * s, z + 0.5 - uz * s, px, pz, g0, c);
            for (int s = 1; s <= AHEAD; s++) a[s] = across(g, known, x0, z0, x + 0.5 + ux * s, z + 0.5 + uz * s, px, pz, g0, c);
            double eq = 0, ob = 0;
            for (int s = 1; s <= REACH; s++) {
                double H = o[s] - g0;
                if (H < 1) continue;
                int below = Math.min(o[s - 1], s >= 2 ? o[s - 2] : g0);
                if (o[s] - below < 1) continue;
                double He = Math.min(MAX_H, H), d = He * lee(s / He);
                if (d > eq) { eq = d; ob = He; }
            }
            for (int s = 1; s <= AHEAD; s++) {
                double H = a[s] - g0;
                if (H < 1 || a[s] - a[s - 1] < 1) { if (a[s] > g0) break; continue; }
                double He = Math.min(MAX_H, H), d = He * (WIND_DEPTH + 0.25 / He) * Math.max(0, 1 - (s - 1) / (WIND_LEN * He));
                if (d > eq) { eq = d; ob = He; }
                break;
            }
            fe[f] = (float) eq; fo[f] = (float) ob;
            if (x < x0 || z < z0 || x > x0 + 15 || z > z0 + 15) continue;
            int q = (z - z0) << 4 | x - x0;
            if (eq < 0.25 && (a[1] <= g0 - 2 || a[2] <= g0 - 2)) c.lip[q] = 1;
            if (narrow(g, x - x0 + PAD, z - z0 + PAD, g0, c)) { c.top[q] = 1; c.lip[q] = 0; }
        }
        // a drift runs out past the end of what makes it, and is lower there: mean across the wind over ground of the
        // same height
        for (int q = 0; q < 256; q++) {
            if (c.top[q] > 0) continue;
            int x = q & 15, z = q >> 4, g0 = g[(z + PAD) * W + x + PAD]; double e = 0, w = 0, ob = 0;
            for (int s = -SIDE; s <= SIDE; s++) {
                int i = Math.max(-SIDE, Math.min(15 + SIDE, (int) Math.floor(x + 0.5 + px * s))), j = Math.max(-SIDE, Math.min(15 + SIDE, (int) Math.floor(z + 0.5 + pz * s)));
                int v = g[(j + PAD) * W + i + PAD]; if (v == Lee.UNKNOWN || Math.abs(v - g0) > 1) continue;
                double k = 1.0 / (1 + s * s * 0.35); int f = (j + SIDE) * n + i + SIDE; e += k * fe[f]; w += k; ob = Math.max(ob, fo[f]);
            }
            if (w > 0) { c.eq[q] = (float) (e / w); c.obst[q] = c.eq[q] > 0.02 ? (float) ob : 0; if (c.eq[q] > 0.25) c.lip[q] = 0; }
        }
        return c;
    }

    /** Whether snow laid by one shape would look different by the other. */
    public static boolean differ(Chunk a, Chunk b) {
        for (int i = 0; i < 25; i++) if (Math.abs(a.lat[i] - b.lat[i]) > 0.04f) return true;
        for (int q = 0; q < 256; q++) if (Math.abs(a.eq[q] - b.eq[q]) > 0.1f || Math.abs(a.obst[q] - b.obst[q]) > 0.5f || a.lip[q] != b.lip[q] || a.top[q] != b.top[q]) return true;
        return false;
    }

    private static boolean narrow(int[] g, int i, int j, int g0, Chunk c) {
        if (i < 1 || j < 1 || i >= W - 1 || j >= W - 1) return false;
        int e = g[j * W + i + 1], w = g[j * W + i - 1], n = g[(j - 1) * W + i], so = g[(j + 1) * W + i];
        if (e == Lee.UNKNOWN || w == Lee.UNKNOWN || n == Lee.UNKNOWN || so == Lee.UNKNOWN) c.complete = false;
        boolean xs = e != Lee.UNKNOWN && w != Lee.UNKNOWN && e <= g0 - 2 && w <= g0 - 2;
        boolean zs = n != Lee.UNKNOWN && so != Lee.UNKNOWN && n <= g0 - 2 && so <= g0 - 2;
        return xs || zs;
    }

    private static int across(int[] g, boolean[] known, int x0, int z0, double x, double z, double px, double pz, int g0, Chunk c) {
        int m = Integer.MAX_VALUE;
        for (int p = -1; p <= 1; p++) {
            int i = (int) Math.floor(x + px * p) - x0 + PAD, j = (int) Math.floor(z + pz * p) - z0 + PAD;
            if (i < 0 || j < 0 || i >= W || j >= W) continue;
            if (!known[j * W + i]) { c.complete = false; return g0; }
            m = Math.min(m, g[j * W + i]);
        }
        return m == Integer.MAX_VALUE ? g0 : m;
    }

    /** Lee factor of column q from the lattice (bilinear). */
    public static float leeAt(Chunk c, int q) {
        double fx = (q & 15) / 4.0, fz = (q >> 4) / 4.0;
        int i = Math.min(3, (int) fx), j = Math.min(3, (int) fz);
        float ax = (float) (fx - i), az = (float) (fz - j);
        float[] l = c.lat;
        return (1 - az) * ((1 - ax) * l[j * 5 + i] + ax * l[j * 5 + i + 1]) + az * ((1 - ax) * l[j * 5 + i + 5] + ax * l[j * 5 + i + 6]);
    }

    /**
     * Snow layers on a column. depth, loose in cm; str 0..1 of the present drift wind; lee its Lee factor (1 open,
     * below 1 lee, above 1 crest); eqNow its drift depth here (no scour in a drift); top: a narrow top.
     */
    public static int layers(float depth, float loose, float str, float lee, float eqNow, float top,
                             int nh, float[] eq, float[] obst, float[] lip, float[] supply) {
        if (depth <= 0) return 0;
        double d = depth;
        if (top > 0 && str > 0) {
            d = depth * (1 - str);
            return d < 1 ? 0 : Math.min(MAX_LAYERS, 1 + (int) Math.floor(d / 6.0));
        }
        double gone = 0;
        for (int i = 0; i < nh; i++) gone += supply[i];
        d *= 1 - BARE * Math.min(1, gone / supply(depth, 1));
        if (str > 0) {
            if (lee < 1) d *= 1 + str * (1 - lee);
            else if (eqNow <= 0) d -= loose * str * Math.min(1, SCOUR_OPEN + 2 * (lee - 1));
        }
        d = Math.max(0.15 * depth, d);
        int n = d < 1 ? 0 : 1 + (int) Math.floor(d / 6.0);
        double lipAdd = 0;
        for (int i = 0; i < nh; i++) {
            double fill = obst[i] > 0 ? Math.min(1, supply[i] / (3.5 * obst[i] * obst[i])) : 0;
            n += (int) Math.round(fill * Math.max(0, 8 * eq[i] - n));
            lipAdd = Math.max(lipAdd, 8 * LIP * lip[i] * Math.min(1, supply[i] / 2));
        }
        n += (int) Math.round(lipAdd);
        return Math.min(MAX_LAYERS, n);
    }
}
