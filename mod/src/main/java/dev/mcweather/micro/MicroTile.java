package dev.mcweather.micro;

import java.util.Arrays;

/**
 * What the ground does to the weather on a scale the model cannot see, worked out once for a square of fine terrain.
 */
public final class MicroTile {
    /**
     * The wider terrain a finer tile lies in. h: height (m above sea) for places outside the tile, NaN = unknown;
     * level: how high the ground there would fill before spilling over, so that a basin reaching past the tile's rim
     * does not drain through it.
     */
    public interface Far { float h(double x, double z); float level(double x, double z); }

    static final int H = 0, GX = 1, GZ = 2, SVF = 3, POOL = 4, REL = 5, WATER = 6, CANOPY = 7, AX = 8, AZ = 9, F = 10;
    static final int AZ_FAR = 16, AZ_NEAR = 8;
    private static final double FAR_M = 6000, NEAR_M = 900;

    public final int n; public final double dx, x0, z0;            // blocks
    final double hm;                                                // metres per block
    final float[] p;                                                // F values per cell
    final int m;                                                    // horizons on every second cell
    final float[] level;
    final byte[] far, near;
    private final float[] wind;
    public final long buildMs;

    /** h: ground or water surface (m); water: 0..1; canopy: 0..1 or null; modelDx: the model grid's cell (blocks). */
    public MicroTile(int n, double dx, double x0, double z0, double hm, float[] h, float[] water, float[] canopy, double modelDx, Far out) {
        long t0 = System.nanoTime();
        this.n = n; this.dx = dx; this.x0 = x0; this.z0 = z0; this.hm = hm;
        p = new float[n * n * F];
        double cell = dx * hm;                                      // m
        // slope over at least ~30 m, so that single block steps are no cliffs
        int s = Math.max(1, (int) Math.round(15 / cell));
        float[] sm = s > 1 ? box(h, n, s / 2) : h;
        int r1 = Math.max(1, (int) Math.round(150 / cell)), r2 = Math.max(2, (int) Math.round(500 / cell));
        float[] m1 = box(h, n, r1), m2 = box(h, n, r2), fill = fill(h, n, out, dx, x0, z0);
        level = out == null ? fill : null;
        m = (n + 1) / 2;
        far = new byte[m * m * AZ_FAR]; near = new byte[m * m * AZ_NEAR];
        horizons(h, out);
        float[] svf = new float[m * m];
        for (int i = 0; i < m * m; i++) {
            double q = 0;
            for (int a = 0; a < AZ_FAR; a++) { double c = Math.cos(Math.toRadians((far[i * AZ_FAR + a] & 255) * 0.5)); q += c * c; }
            svf[i] = (float) (q / AZ_FAR);
        }
        float[] pool = new float[n * n];
        for (int r = 0; r < n; r++) for (int c = 0; c < n; c++) {
            int i = r * n + c, k = i * F;
            int w = Math.max(0, c - s), e = Math.min(n - 1, c + s), u = Math.max(0, r - s), d = Math.min(n - 1, r + s);
            float gx = (float) ((sm[r * n + e] - sm[r * n + w]) / ((e - w) * cell)), gz = (float) ((sm[d * n + c] - sm[u * n + c]) / ((d - u) * cell));
            float sv = half(svf, r, c);
            p[k + H] = h[i]; p[k + GX] = gx; p[k + GZ] = gz; p[k + SVF] = sv;
            // relief: above (+) or below (-) the surroundings, m; the near and the wider ring, whichever says more
            float a = h[i] - m1[i], b = h[i] - m2[i];
            p[k + REL] = Math.abs(a) * 1.8f > Math.abs(b) ? a * 1.8f : b;
            double closed = 21 * (1 - Math.exp(-Math.max(0, fill[i] - h[i]) / 60.0));
            double open = 6 * (1 - Math.exp(-Math.max(0, -p[k + REL]) / 40.0));
            pool[i] = (float) (Math.min(20, Math.max(closed, open) + 0.35 * Math.min(closed, open)) * Math.min(1, 0.25 + sv));
            axis(k, r, c);
            if (canopy != null) p[k + CANOPY] = canopy[i];
        }
        if (canopy != null && dx < 12) {
            float[] cs = box(canopy, n, Math.max(1, (int) Math.round(12 / dx)));
            for (int i = 0; i < n * n; i++) p[i * F + CANOPY] = cs[i];
        }
        int mr = Math.max(1, (int) Math.round(4 * modelDx / dx));
        float[] pm = box(pool, n, mr);
        // water reaches a little way inland: strong within ~150 m of the shore, weak out to ~600 m
        float[] w1 = box(box(water, n, Math.max(1, (int) Math.round(75 / cell))), n, Math.max(1, (int) Math.round(75 / cell)));
        float[] w2 = box(water, n, Math.max(1, (int) Math.round(500 / cell))), wm = box(water, n, Math.max(1, (int) Math.round(0.5 * modelDx / dx)));
        for (int i = 0; i < n * n; i++) {
            // the slopes above a cold pool are the night's mild belt, by a few K at most
            float cold = pool[i] - pm[i];
            p[i * F + POOL] = cold >= 0 ? cold : (float) (3 * Math.tanh(cold / 3));
            float w = Math.max(water[i], 0.65f * w1[i] + 0.35f * w2[i]);
            p[i * F + WATER] = w * (1 - wm[i]);
        }
        wind = windMeans(Math.max(2, (int) Math.round(2 * modelDx / dx)));
        buildMs = (System.nanoTime() - t0) / 1_000_000;
    }

    // Wind

    double factor(float[] f, double x, double z, double wood, double[] u) {
        double ux = u[0], uz = u[1], q = Math.hypot(f[AX], f[AZ]);
        if (q > 0.02) {
            double a = 0.5 * Math.atan2(f[AZ], f[AX]), cx = Math.cos(a), cz = Math.sin(a), al = ux * cx + uz * cz, ac = -ux * cz + uz * cx;
            al *= 1 + 0.2 * q; ac *= 1 - 0.75 * q;
            u[0] = ux = al * cx - ac * cz; u[1] = uz = al * cz + ac * cx;
        }
        double hz = Math.tan(Math.toRadians(Math.min(80, horizon(false, x, z, -ux, -uz))));
        double lee = 1 - 0.7 * MicroSky.smooth(0.08, 0.75, hz) * (1 - 0.5 * q), rise = Math.max(0, f[REL]) / 60;
        return Math.max(0.2, Math.min(1.45, lee * (1 + 0.6 * rise / (1 + rise)) * (1 - 0.55 * wood)));
    }

    /** No more than 1.6 times the area's wind on a crest. */
    static double cap(double k) { return k <= 1 ? Math.max(0.15, k) : 1 + 0.6 * Math.tanh((k - 1) / 0.6); }

    /** What factor() and the canyons leave of the wind (east, south) on average around a place. */
    double windMean(double x, double z, double east, double south) {
        double fa = Math.atan2(south, east) / (2 * Math.PI) * AZ_NEAR; if (fa < 0) fa += AZ_NEAR;
        int a0 = (int) fa % AZ_NEAR, a1 = (a0 + 1) % AZ_NEAR; double wa = fa - Math.floor(fa);
        double fx = ((x - x0) / dx - 0.5) / 2, fz = ((z - z0) / dx - 0.5) / 2;
        int c = Math.max(0, Math.min(m - 2, (int) Math.floor(fx))), r = Math.max(0, Math.min(m - 2, (int) Math.floor(fz)));
        double ax = Math.max(0, Math.min(1, fx - c)), az = Math.max(0, Math.min(1, fz - r));
        int i = (r * m + c) * AZ_NEAR, j = i + AZ_NEAR, k = i + m * AZ_NEAR, l = k + AZ_NEAR;
        double u = (1 - az) * ((1 - ax) * wind[i + a0] + ax * wind[j + a0]) + az * ((1 - ax) * wind[k + a0] + ax * wind[l + a0]);
        double v = (1 - az) * ((1 - ax) * wind[i + a1] + ax * wind[j + a1]) + az * ((1 - ax) * wind[k + a1] + ax * wind[l + a1]);
        return u + (v - u) * wa;
    }

    private float[] windMeans(int r) {
        float[] o = new float[m * m * AZ_NEAR], k = new float[m * m], s = new float[m * m], g = new float[m * m], f = new float[F];
        double[] u = new double[2]; int rm = Math.max(1, r / 2);
        for (int a = 0; a < AZ_NEAR; a++) {
            double e = Math.cos(2 * Math.PI * a / AZ_NEAR), t = Math.sin(2 * Math.PI * a / AZ_NEAR);
            for (int j = 0; j < m; j++) for (int i = 0; i < m; i++) {
                int q = Math.min(n - 1, 2 * j) * n + Math.min(n - 1, 2 * i);
                System.arraycopy(p, q * F, f, 0, F);
                u[0] = e; u[1] = t;
                k[j * m + i] = (float) factor(f, x0 + (2 * i + 0.5) * dx, z0 + (2 * j + 0.5) * dx, f[CANOPY], u);
                s[j * m + i] = (float) Math.hypot(u[0], u[1]);
            }
            for (int i = 0; i < g.length; i++) g[i] = k[i] * s[i];
            float[] w = box(box(g, m, rm), m, rm).clone();
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < g.length; i++) g[i] = (float) cap(k[i] * s[i] / w[i]);
                float[] b = box(box(g, m, rm), m, rm);
                for (int i = 0; i < g.length; i++) w[i] *= b[i];
            }
            for (int i = 0; i < g.length; i++) o[i * AZ_NEAR + a] = w[i];
        }
        return o;
    }

    public long bytes() { return 4L * p.length + (level == null ? 0 : 4L * level.length) + far.length + near.length + 4L * wind.length; }

    /** Direction of a valley or canyon: the pair of opposite horizons that is lowest against the highest one. */
    private void axis(int k, int r, int c) {
        int i = (Math.min(m - 1, r / 2) * m + Math.min(m - 1, c / 2)) * AZ_FAR;
        double cs = 0, sn = 0;
        for (int a = 0; a < AZ_FAR / 2; a++) {
            // walls on both sides count, a single slope does not
            double w = Math.min(far[i + a] & 255, far[i + a + AZ_FAR / 2] & 255) * 0.5;
            double t = 2 * a * 2 * Math.PI / AZ_FAR;
            cs += w * Math.cos(t); sn += w * Math.sin(t);
        }
        double q = Math.hypot(cs, sn) / 45;                          // ~1 between walls of ~25 degrees
        if (q < 1e-3) return;
        double str = Math.min(1, Math.max(0, q - 0.15) / 0.7), t = Math.atan2(sn, cs) + Math.PI;
        p[k + AX] = (float) (str * Math.cos(t)); p[k + AZ] = (float) (str * Math.sin(t));
    }

    private void horizons(float[] h, Far out) {
        int steps = 0; double[] ds = new double[64];
        for (double d = dx; d * hm < FAR_M && steps < 64; d = Math.max(d + dx, d * 1.28)) ds[steps++] = d;
        double[] ca = new double[AZ_FAR], sa = new double[AZ_FAR];
        for (int a = 0; a < AZ_FAR; a++) { ca[a] = Math.cos(2 * Math.PI * a / AZ_FAR); sa[a] = Math.sin(2 * Math.PI * a / AZ_FAR); }
        for (int r = 0; r < m; r++) for (int c = 0; c < m; c++) {
            int rr = Math.min(n - 1, 2 * r), cc = Math.min(n - 1, 2 * c);
            float h0 = h[rr * n + cc];
            for (int a = 0; a < AZ_FAR; a++) {
                double best = 0, bn = 0;
                for (int q = 0; q < steps; q++) {
                    double d = ds[q], fc = cc + ca[a] * d / dx, fr = rr + sa[a] * d / dx;
                    int ci = (int) Math.round(fc), ri = (int) Math.round(fr);
                    float v;
                    if (ci >= 0 && ri >= 0 && ci < n && ri < n) v = h[ri * n + ci];
                    else {
                        v = out == null ? Float.NaN : out.h(x0 + (fc + 0.5) * dx, z0 + (fr + 0.5) * dx);
                        if (v != v) break;
                    }
                    double dm = d * hm, t = (v - h0) / dm;
                    if (t > best) best = t;
                    // the wind's shelter fades with distance: far walls are the model's business
                    if (dm < NEAR_M) { double tn = t * (1 - dm / NEAR_M); if (tn > bn) bn = tn; }
                }
                far[(r * m + c) * AZ_FAR + a] = angle(best);
                if ((a & 1) == 0) near[(r * m + c) * AZ_NEAR + a / 2] = angle(bn);
            }
        }
    }

    private static byte angle(double t) { return t <= 0 ? 0 : (byte) Math.min(180, Math.round(Math.toDegrees(Math.atan(t)) * 2)); }

    private float half(float[] f, int r, int c) {
        int r0 = Math.min(m - 1, r / 2), c0 = Math.min(m - 1, c / 2), r1 = Math.min(m - 1, (r + 1) / 2), c1 = Math.min(m - 1, (c + 1) / 2);
        return 0.25f * (f[r0 * m + c0] + f[r0 * m + c1] + f[r1 * m + c0] + f[r1 * m + c1]);
    }

    /** Elevation angle of the horizon (degrees) towards the direction (east, south); far = true: for the sun. */
    float horizon(boolean sun, double x, double z, double east, double south) {
        byte[] b = sun ? far : near; int na = sun ? AZ_FAR : AZ_NEAR;
        double fa = Math.atan2(south, east) / (2 * Math.PI) * na; if (fa < 0) fa += na;
        int a0 = (int) fa % na, a1 = (a0 + 1) % na; float wa = (float) (fa - Math.floor(fa));
        double fx = ((x - x0) / dx - 0.5) / 2, fz = ((z - z0) / dx - 0.5) / 2;
        int c = Math.max(0, Math.min(m - 2, (int) Math.floor(fx))), r = Math.max(0, Math.min(m - 2, (int) Math.floor(fz)));
        float ax = (float) Math.max(0, Math.min(1, fx - c)), az = (float) Math.max(0, Math.min(1, fz - r));
        int i = (r * m + c) * na, j = i + na, k = i + m * na, l = k + na;
        float u = (1 - az) * ((1 - ax) * (b[i + a0] & 255) + ax * (b[j + a0] & 255)) + az * ((1 - ax) * (b[k + a0] & 255) + ax * (b[l + a0] & 255));
        float v = (1 - az) * ((1 - ax) * (b[i + a1] & 255) + ax * (b[j + a1] & 255)) + az * ((1 - ax) * (b[k + a1] & 255) + ax * (b[l + a1] & 255));
        return 0.5f * (u + (v - u) * wa);
    }

    /** All fields at a place, bilinear, into o[F]. */
    void read(double x, double z, float[] o) {
        double fx = (x - x0) / dx - 0.5, fz = (z - z0) / dx - 0.5;
        int c = Math.max(0, Math.min(n - 2, (int) Math.floor(fx))), r = Math.max(0, Math.min(n - 2, (int) Math.floor(fz)));
        float ax = (float) Math.max(0, Math.min(1, fx - c)), az = (float) Math.max(0, Math.min(1, fz - r));
        float a = (1 - ax) * (1 - az), b = ax * (1 - az), d = (1 - ax) * az, e = ax * az;
        int i = (r * n + c) * F, j = i + F, k = i + n * F, l = k + F;
        for (int q = 0; q < F; q++) o[q] = a * p[i + q] + b * p[j + q] + d * p[k + q] + e * p[l + q];
    }

    /** 1 well inside, fading to 0 over the outer tenth (where the coarser tile takes over), 0 outside. */
    float weight(double x, double z) {
        double s = n * dx, e = Math.min(Math.min(x - x0, x0 + s - x), Math.min(z - z0, z0 + s - z)) / (0.1 * s);
        return (float) Math.max(0, Math.min(1, e));
    }

    /** Mean over (2r+1)^2 cells, clipped at the rim. */
    static float[] box(float[] f, int n, int r) {
        if (r < 1) return f;
        float[] t = new float[n * n], o = new float[n * n];
        for (int j = 0; j < n; j++) {
            double s = 0; int a = 0, b = -1;
            for (int i = 0; i < n; i++) {
                while (b < Math.min(n - 1, i + r)) s += f[j * n + ++b];
                while (a < i - r) s -= f[j * n + a++];
                t[j * n + i] = (float) (s / (b - a + 1));
            }
        }
        double[] s = new double[n]; int a = 0, b = -1;
        for (int j = 0; j < n; j++) {
            while (b < Math.min(n - 1, j + r)) { b++; for (int i = 0; i < n; i++) s[i] += t[b * n + i]; }
            while (a < j - r) { for (int i = 0; i < n; i++) s[i] -= t[a * n + i]; a++; }
            for (int i = 0; i < n; i++) o[j * n + i] = (float) (s[i] / (b - a + 1));
        }
        return o;
    }

    /** Level the ground would fill to before spilling over the rim of the tile (priority flood). */
    static float[] fill(float[] h, int n, Far out, double dx, double x0, double z0) {
        float[] w = new float[n * n]; Arrays.fill(w, Float.NaN);
        long[] q = new long[n * n + 1]; int[] sz = {0};
        for (int i = 0; i < n; i++) for (int e : new int[]{i, (n - 1) * n + i, i * n, i * n + n - 1})
            if (w[e] != w[e]) {
                float l = out == null ? Float.NaN : out.level(x0 + (e % n + 0.5) * dx, z0 + (e / n + 0.5) * dx);
                w[e] = l > h[e] ? l : h[e]; push(q, sz, w[e], e);
            }
        while (sz[0] > 0) {
            int i = (int) (pop(q, sz) & 0xffffffffL), c = i % n, r = i / n;
            for (int d = 0; d < 4; d++) {
                int cc = c + (d == 0 ? 1 : d == 1 ? -1 : 0), rr = r + (d == 2 ? 1 : d == 3 ? -1 : 0);
                if (cc < 0 || rr < 0 || cc >= n || rr >= n) continue;
                int j = rr * n + cc;
                if (w[j] == w[j]) continue;
                w[j] = Math.max(w[i], h[j]); push(q, sz, w[j], j);
            }
        }
        return w;
    }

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
