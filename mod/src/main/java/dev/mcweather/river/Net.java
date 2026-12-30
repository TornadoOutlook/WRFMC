package dev.mcweather.river;

import java.util.Arrays;

/**
 * Where water runs over a square of terrain, and the water running there. Immutable drainage, mutable flow; no
 * Minecraft classes. Rows along z (south), columns along x (east). * Drainage: Priority-Flood (Barnes, Lehman and
 * Mulla 2014) from the rim and the sea inwards gives the level each hollow spills at; every cell then hands its water
 * to the steepest of its eight neighbours on that surface (D8).
 */
public final class Net {
    public final int n; public final double L;                     // cells per side, metres per cell
    public final float[] h;                                         // ground or water surface, m
    public final boolean[] sink;
    public final int[] to, order;
    public final float[] slope, width, area, spill;                 // m/m; m; km2 above; level the ground fills to
    private final float[] inflow;
    final Hollows lakes;
    private float[] over;
    private final float[] conv;
    public final float[] s, q;                                      // m3 held, m3/s passed on (mean of the last step)

    static final int[] DC = {1, 1, 0, -1, -1, -1, 0, 1}, DR = {0, 1, 1, 1, 0, -1, -1, -1};

    public Net(int n, double cellM, float[] h, boolean[] sink, float[] areaIn) { this(n, cellM, h, sink, areaIn, null, null); }

    /**
     * areaIn: km2 draining in from outside per cell, or null; shut: rim cells the water may not leave through, or
     * null; at: where the square lies (cells east and south) if its cells are coarser than the gullies water has cut,
     * see {@link #gather}; or null.
     */
    public Net(int n, double cellM, float[] h, boolean[] sink, float[] areaIn, boolean[] shut, int[] at) {
        this.n = n; L = cellM; this.h = h; this.sink = sink;
        int m = n * n;
        to = new int[m]; order = new int[m]; slope = new float[m]; width = new float[m]; area = new float[m]; conv = new float[m];
        s = new float[m]; q = new float[m]; spill = new float[m]; inflow = new float[m];
        int[] rank = new int[m]; lakes = at == null ? null : new Hollows(n, L, h, sink);
        flood(n, h, sink, shut, lakes == null ? null : lakes.end, spill, to, order, rank);
        if (at != null) gather(rank, at[0], at[1]);
        for (int i = 0; i < m; i++) area[i] = (float) (L * L / 1e6) + (areaIn == null ? 0 : areaIn[i]);
        for (int o = m - 1; o >= 0; o--) { int i = order[o]; if (to[i] >= 0) area[to[i]] += area[i]; }
        for (int i = 0; i < m; i++) {
            // slope over a few cells downstream: single steps are the terrain's rounding
            int j = i, e = 0; while (e < 4 && to[j] >= 0) { j = to[j]; e++; }
            double sl = e == 0 ? 0.002 : (spill[i] - spill[j]) / (e * L * 1.1);
            slope[i] = (float) Math.max(0.0008, Math.min(0.5, sl));
            width[i] = (float) Math.max(2, Math.min(120, 3.2 * Math.pow(area[i], 0.4)));
            conv[i] = (float) (Math.sqrt(slope[i]) / rough(slope[i]) * Math.pow(width[i], -2.0 / 3.0));
        }
    }

    /**
     * Priority-Flood from the rim, the sea and the ends (or null) inwards: spill, receivers, order and each cell's
     * place in it.
     */
    static void flood(int n, float[] h, boolean[] sink, boolean[] shut, boolean[] end, float[] spill, int[] to, int[] order, int[] rank) {
        Arrays.fill(spill, Float.NaN); Arrays.fill(to, -1);
        int m = n * n; Arrays.fill(rank, Integer.MAX_VALUE);
        long[] hp = new long[m + 1]; int[] sz = {0};
        for (int i = 0; i < m; i++) {
            int c = i % n, r = i / n;
            if (sink[i] || end != null && end[i] || (c == 0 || r == 0 || c == n - 1 || r == n - 1) && (shut == null || !shut[i])) { spill[i] = h[i]; push(hp, sz, h[i], i); }
        }
        int k = 0;
        while (sz[0] > 0) {
            int i = (int) (pop(hp, sz) & 0xffffffffL), c = i % n, r = i / n;
            rank[i] = k; order[k++] = i;
            boolean rim = (c == 0 || r == 0 || c == n - 1 || r == n - 1) && (shut == null || !shut[i]);
            float best = 0; int bj = -1;
            for (int d = 0; d < 8; d++) {
                int cc = c + DC[d], rr = r + DR[d];
                if (cc < 0 || rr < 0 || cc >= n || rr >= n) continue;
                int j = rr * n + cc;
                if (spill[j] != spill[j]) { spill[j] = Math.max(spill[i], h[j]); push(hp, sz, spill[j], j); continue; }
                if (rank[j] == Integer.MAX_VALUE) continue;
                float g = (spill[i] - spill[j]) / ((d & 1) == 0 ? 1f : 1.4142f);
                if (bj < 0 || g > best) { best = g; bj = j; }
            }
            if (!sink[i] && (end == null || !end[i]) && !(rim && !(best > 0))) to[i] = bj;
        }
    }

    /**
     * On an even slope steepest descent sends every cell's water down in a lane of its own, side by side to the foot.
     * Real slopes are cut into gullies that draw the water beside them in, the more the more they carry.
     */
    private void gather(int[] rank, int x0, int z0) {
        int m = n * n; float[] a = new float[m], fold = new float[m];
        for (int i = 0; i < m; i++) for (int w = 5; w <= 20; w *= 2) fold[i] += (float) (0.45 * w * noise((x0 + i % n) / (double) w, (z0 + i / n) / (double) w, w));
        for (int e = 0; e < 6; e++) {
            Arrays.fill(a, 1);
            if (e > 0) for (int o = m - 1; o >= 0; o--) { int i = order[o]; if (to[i] >= 0) a[to[i]] += a[i]; }
            for (int i = 0; i < m; i++) {
                if (to[i] < 0 || sink[i]) continue;
                int c = i % n, r = i / n; float top = 0; double best = 0; int bj = -1;
                for (int pass = 0; pass < 2; pass++) for (int d = 0; d < 8; d++) {
                    int cc = c + DC[d], rr = r + DR[d]; if (cc < 0 || rr < 0 || cc >= n || rr >= n) continue;
                    int j = rr * n + cc; if (rank[j] >= rank[i]) continue;
                    float g = (spill[i] - spill[j]) / ((d & 1) == 0 ? 1f : 1.4142f); if (g <= 0) continue;
                    if (pass == 0) { top = Math.max(top, g); continue; }
                    if (g < 0.25f * top) continue;
                    double p = Math.max(0.1 * g, g + top * (fold[i] - fold[j]) / ((d & 1) == 0 ? 1 : 1.4142)) * (1 + 0.6 * Math.log(sink[j] ? 1 : a[j] - (to[i] == j && e > 0 ? a[i] : 0) + 1));
                    if (p > best) { best = p; bj = j; }
                }
                if (bj >= 0) to[i] = bj;
            }
        }
    }

    private static double noise(double x, double z, int seed) {
        int a = (int) Math.floor(x), b = (int) Math.floor(z); double u = x - a, v = z - b; u = u * u * (3 - 2 * u); v = v * v * (3 - 2 * v);
        return (hash(a, b, seed) * (1 - u) + hash(a + 1, b, seed) * u) * (1 - v) + (hash(a, b + 1, seed) * (1 - u) + hash(a + 1, b + 1, seed) * u) * v;
    }
    private static double hash(int x, int z, int s) { int h = x * 374761393 + z * 668265263 + s * 1274126177; h = (h ^ h >>> 13) * 1274126177; return ((h ^ h >>> 16) & 0xffff) / 65535.0; }

    /**
     * Manning's n: steep streams tumble over steps and boulders and are far rougher than flat ones (the shape follows
     * Jarrett 1984 for mountain streams; the numbers are tuned: 2-3 m/s on 1 %, 4-6 m/s on 10 % in flood).
     */
    public static double rough(double slope) { return Math.max(0.035, Math.min(0.16, 0.25 * Math.pow(slope, 0.38))); }

    /** Moves the water dt seconds on. in: m3/s added per cell; loss: m/s soaking into a dry bed per cell, or null. */
    public double step(double dt, float[] in, float[] loss) {
        int m = n * n; double gone = 0;
        float[] add = inflow;
        if (over == null) Arrays.fill(add, 0); else { System.arraycopy(over, 0, add, 0, m); Arrays.fill(over, 0); }
        for (int o = m - 1; o >= 0; o--) {
            int i = order[o]; double have = s[i] + (add[i] + (double) in[i]) * dt;
            if (have <= 0) { q[i] = 0; s[i] = 0; continue; }
            if (sink[i]) { gone += have; s[i] = 0; q[i] = 0; continue; }
            if (lakes != null && lakes.end[i]) { s[i] = (float) have; q[i] = 0; continue; }
            if (loss != null) have -= Math.min(have, loss[i] * width[i] * L * dt);
            double a = conv[i] * dt / Math.pow(L, 5.0 / 3.0), x = Math.min(have, a > 0 ? Math.pow(have / a, 0.6) : have);
            for (int e = 0; e < 12; e++) {
                double p = Math.cbrt(x); p *= p; double f = x + a * p * x - have, dx = f / (1 + 5.0 / 3.0 * a * p);
                x -= dx;
                if (Math.abs(dx) < 1e-4 * x + 1e-6) break;
            }
            x = Math.max(0, Math.min(have, x));
            double out = have - x;
            s[i] = (float) x; q[i] = (float) (out / dt);
            if (s[i] < 1e-3f) { s[i] = 0; }
            int j = to[i];
            if (j >= 0) add[j] += (float) (out / dt); else gone += out;
        }
        if (lakes != null) { if (over == null) over = new float[m]; lakes.step(dt, s, over); }
        return gone;
    }
    /** Water as it stands when the given inflow has gone on for long (for ground just coming into view). */
    public void steady(float[] in, boolean[] only) {
        float[] a = new float[n * n];
        for (int o = n * n - 1; o >= 0; o--) {
            int i = order[o]; a[i] += Math.max(0, in[i]);
            if (to[i] >= 0) a[to[i]] += a[i];
            if (sink[i] || only != null && !only[i]) continue;
            q[i] = a[i]; s[i] = (float) (L * Math.pow(a[i] / conv[i], 0.6));
        }
    }

    public void runs() { for (int i = 0; i < s.length; i++) q[i] = s[i] <= 0 || sink[i] || lakes != null && lakes.end[i] ? 0 : (float) (conv[i] * Math.pow(s[i] / L, 5.0 / 3.0)); }

    /**
     * Width of the running water (m): grows with the root of the flow (hydraulic geometry), 4 m at 1 m3/s, 40 m at
     * 100.
     */
    public static double across(double q) { return Math.max(1, Math.min(150, 4 * Math.sqrt(Math.max(0, q)))); }
    /** Depth in the water's own width (m), at the speed the reach has. */
    public double deep(int i) { double v = speed(i); return v <= 0.05 ? 0 : q[i] / (v * across(q[i])); }

    /** Depth (m) of the lake over a cell. */
    public double lake(int i) { double v = lakes == null ? Double.NaN : lakes.levelAt(i); return v > h[i] ? v - h[i] : 0; }
    public double depth(int i) { return lakes != null && lakes.end[i] || s[i] <= 0 ? 0 : s[i] / (L * width[i]); }
    public double speed(int i) { return lakes != null && lakes.end[i] || s[i] <= 0 ? 0 : q[i] * L / s[i]; }
    public double total() { double t = 0; for (float v : s) t += v; return t; }

    private static void push(long[] q, int[] sz, float v, int i) {
        long k = (long) Math.round((v + 20000f) * 64.0) << 32 | i;
        int a = sz[0]++;
        while (a > 0) { int b = (a - 1) >> 1; if (q[b] <= k) break; q[a] = q[b]; a = b; }
        q[a] = k;
    }
    private static long pop(long[] q, int[] sz) {
        long top = q[0], k = q[--sz[0]]; int s = sz[0], a = 0;
        while (true) {
            int b = 2 * a + 1; if (b >= s) break;
            if (b + 1 < s && q[b + 1] < q[b]) b++;
            if (q[b] >= k) break;
            q[a] = q[b]; a = b;
        }
        q[a] = k;
        return top;
    }
}
