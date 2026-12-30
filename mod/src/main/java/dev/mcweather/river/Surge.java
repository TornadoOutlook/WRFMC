package dev.mcweather.river;

import java.util.Arrays;

/**
 * Flood water over the blocks themselves: the full shallow-water equations (mass and momentum) on cells of B x B
 * blocks, one block taken as one metre both ways. That is the player's own scale: a river of 150 m3/s is then as
 * wide, deep and fast as a real one is to a person standing in it, and it runs on real seconds, whatever the speed of
 * the model clock. Staggered, momentum-conserving upwind scheme of Stelling and Duinmeijer (2003), made for floods
 * and dam breaks over dry ground: the water has weight and way on.
 */
final class Surge {
    static final int T = 16;                                        // cells per side of a tile that sleeps while dry
    static final double G = 9.81, MAN = 0.04, FILM = 0.004, VMAX = 14, CFL = 0.45;
    final int n, tn; final double dx;                                // cells a side, tiles a side, m per cell
    final float[] z, h, qx, qz;
    final float[] ux, uz;                                            // velocity (m/s) over the same faces
    final float[] calm;
    final boolean[] sink;
    private final boolean[] awake, next;
    private final float[] nx, nz, wx, wz;
    double time;

    Surge(int n, double dx, float[] z, boolean[] sink) {
        this.n = n; this.dx = dx; this.z = z; this.sink = sink; int m = n * n; tn = (n + T - 1) / T;
        h = new float[m]; qx = new float[m]; qz = new float[m]; nx = new float[m]; nz = new float[m]; ux = new float[m]; uz = new float[m]; wx = new float[m]; wz = new float[m]; calm = new float[m]; awake = new boolean[tn * tn]; next = new boolean[tn * tn];
    }

    void wake() {
        Arrays.fill(awake, false);
        for (int i = 0; i < h.length; i++) {
            if (h[i] > 0) { awake[i / n / T * tn + i % n / T] = true; if (calm[i] == 0) calm[i] = h[i]; }
            ux[i] = i % n == 0 ? 0 : vel(qx[i], i - 1, i); uz[i] = i < n ? 0 : vel(qz[i], i - n, i);
        }
    }

    private float vel(float q, int a, int b) { double d = deep(a, b); return d < FILM ? 0 : (float) Math.max(-VMAX, Math.min(VMAX, q / d)); }
    /** Depth of the water over the face between two cells. */
    private double deep(int a, int b) { return Math.max(z[a] + h[a], z[b] + h[b]) - Math.max(z[a], z[b]); }

    /** Returns seconds done. */
    double step(double max, float[] src, double soak) {
        float top = 0.5f;
        System.arraycopy(awake, 0, next, 0, awake.length);
        for (int t = 0; t < awake.length; t++) {
            int r0 = t / tn * T, c0 = t % tn * T; boolean on = false;
            for (int r = r0; r < Math.min(n, r0 + T); r++) for (int i = r * n + c0, e = r * n + Math.min(n, c0 + T); i < e; i++) { float w = (float) Math.sqrt(G * h[i]) + Math.max(Math.abs(ux[i]), Math.abs(uz[i])); if (h[i] > FILM && w > top) top = w; if (h[i] > FILM || src[i] > 0) on = true; }
            if (on) for (int b = -1; b <= 1; b++) for (int a = -1; a <= 1; a++) { int rr = t / tn + b, cc = t % tn + a; if (rr >= 0 && cc >= 0 && rr < tn && cc < tn) next[rr * tn + cc] = true; }
        }
        System.arraycopy(next, 0, awake, 0, awake.length);
        double dt = Math.min(Math.min(max, 0.5), CFL * dx / top);
        // flow over each face
        for (int t = 0; t < awake.length; t++) {
            if (!awake[t]) continue;
            int r0 = t / tn * T, c0 = t % tn * T;
            for (int r = r0; r < Math.min(n, r0 + T); r++) for (int c = c0; c < Math.min(n, c0 + T); c++) {
                int i = r * n + c;
                nx[i] = c == 0 ? 0 : face(i - 1, i, 1, n, c > 1, c < n - 1, r > 0, r < n - 1, ux, wx, uz, qx, qz, dt);
                nz[i] = r == 0 ? 0 : face(i - n, i, n, 1, r > 1, r < n - 1, c > 0, c < n - 1, uz, wz, ux, qz, qx, dt);
            }
        }
        // no cell gives more than it holds
        double k = dt / dx;
        for (int t = 0; t < awake.length; t++) {
            if (!awake[t]) continue;
            int r0 = t / tn * T, c0 = t % tn * T;
            for (int r = r0; r < Math.min(n, r0 + T); r++) for (int c = c0; c < Math.min(n, c0 + T); c++) {
                int i = r * n + c; float e = c < n - 1 ? nx[i + 1] : 0, s = r < n - 1 ? nz[i + n] : 0;
                double out = (Math.max(0, e) + Math.max(0, s) + Math.max(0, -nx[i]) + Math.max(0, -nz[i])) * k;
                if (out <= h[i] || out <= 0) continue;
                float f = (float) (h[i] / out);
                if (e > 0) nx[i + 1] = e * f; if (s > 0) nz[i + n] = s * f; if (nx[i] < 0) nx[i] *= f; if (nz[i] < 0) nz[i] *= f;
            }
        }
        for (int t = 0; t < awake.length; t++) {
            if (!awake[t]) continue;
            int r0 = t / tn * T, c0 = t % tn * T; boolean wet = false;
            for (int r = r0; r < Math.min(n, r0 + T); r++) for (int c = c0; c < Math.min(n, c0 + T); c++) {
                int i = r * n + c; float e = c < n - 1 ? nx[i + 1] : 0, s = r < n - 1 ? nz[i + n] : 0;
                double d = h[i] + k * (nx[i] + nz[i] - e - s) + src[i] * dt / (dx * dx);
                if (sink[i]) d = 0;
                else if (c == 0 || r == 0 || c == n - 1 || r == n - 1) d -= Math.min(d, dt / dx * d * Math.min(4, Math.cbrt(d * d) / MAN * 0.2));
                if (d > 0 && soak > 0 && Math.abs(nx[i]) + Math.abs(nz[i]) + Math.abs(e) + Math.abs(s) < 0.1 * d) d -= soak * dt;
                h[i] = d > 1e-5 ? (float) d : 0; wet |= h[i] > 0; qx[i] = nx[i]; qz[i] = nz[i]; ux[i] = wx[i]; uz[i] = wz[i];
                calm[i] += (h[i] - calm[i]) * (float) (dt / 12);
            }
            if (!wet && !next[t]) awake[t] = false;
        }
        // tiles dry for good fall asleep
        for (int t = 0; t < awake.length; t++) {
            if (!awake[t]) continue;
            int r0 = t / tn * T, c0 = t % tn * T; boolean wet = false;
            for (int r = r0; r < Math.min(n, r0 + T) && !wet; r++) for (int i = r * n + c0, e = r * n + Math.min(n, c0 + T); i < e; i++) if (h[i] > 0 || src[i] > 0) { wet = true; break; }
            if (!wet) { awake[t] = false; for (int r = r0; r < Math.min(n, r0 + T); r++) for (int i = r * n + c0, e = r * n + Math.min(n, c0 + T); i < e; i++) qx[i] = qz[i] = nx[i] = nz[i] = ux[i] = uz[i] = wx[i] = wz[i] = calm[i] = 0; }
        }
        time += dt; return dt;
    }

    private float face(int a, int b, int d, int t, boolean lo, boolean hi, boolean up, boolean dn, float[] u, float[] w, float[] o, float[] q, float[] p, double dt) {
        float ea = z[a] + h[a], eb = z[b] + h[b]; double hf = deep(a, b); w[b] = 0;
        if (hf < FILM || h[a] <= 0 && h[b] <= 0 || (ea > eb ? h[a] : h[b]) <= 0) return 0;
        double u0 = u[b], hm = Math.max(0.5 * (h[a] + h[b]), Math.max(0.5 * hf, 0.02)), adv = 0;
        // what the water moving in from the sides brings along: only the difference to the speed here counts
        double qa = 0.5 * ((lo ? q[a] : q[b]) + q[b]), qb = 0.5 * (q[b] + (hi ? q[b + d] : q[b]));
        if (qa > 0 && lo) adv += qa * (u0 - u[a]);
        if (qb < 0 && hi) adv += qb * (u[b + d] - u0);
        // across: flow over the corners at either end of the face
        double pa = 0.5 * (p[a] + p[b]); if (pa > 0 && up) adv += pa * (u0 - u[b - t]);
        if (dn) { double pb = 0.5 * (p[a + t] + p[b + t]); if (pb < 0) adv += pb * (u[b + t] - u0); }
        double lim = Math.abs(u0) + VMAX, ac = Math.max(-lim, Math.min(lim, adv / (hm * dx) * dt));
        double g = Math.max(-1, Math.min(1, (eb - ea) / dx)), f = Math.cbrt(hf); f = hf * f;
        double c = 0.25 * (o[a] + o[b] + (dn ? o[a + t] + o[b + t] : 0)), full = Math.sqrt(u0 * u0 + c * c);
        double v = (u0 - ac - G * dt * g) / (1 + G * dt * MAN * MAN * full / f), all = Math.sqrt(v * v + c * c);
        if (all > VMAX) v *= VMAX / all; w[b] = (float) v; return (float) (v * hf);
    }

    /**
     * A whole river let in at one cell would well up there and burst away on all sides: strong inflows come in over
     * the width of the bed.
     */
    static void spread(float[] src, boolean[] sink, float[] z, int n) {
        int[] big = new int[64]; int k = 0;
        for (int i = 0; i < src.length && k < big.length; i++) if (src[i] > 10) big[k++] = i;
        float[] q = new float[k]; for (int e = 0; e < k; e++) { q[e] = src[big[e]]; src[big[e]] = 0; }
        for (int e = 0; e < k; e++) {
            int i = big[e], c = i % n, r = i / n, w = q[e] > 250 ? 3 : q[e] > 90 ? 2 : 1; float sum = 0;
            for (int pass = 0; pass < 2; pass++) for (int b = -w; b <= w; b++) for (int a = -w; a <= w; a++) {
                int cc = c + a, rr = r + b, j = rr * n + cc; if (cc < 0 || rr < 0 || cc >= n || rr >= n || sink[j] || a * a + b * b > (w + 0.5) * (w + 0.5) || z[j] > z[i] + 0.8f) continue;
                if (pass == 0) sum++; else src[j] += q[e] / sum;
            }
            if (sum == 0) src[i] += q[e];
        }
    }

    static final float HALF = 0.45f;
    /**
     * Blocks make a gentle slope a stair of dead flat treads. A stream spreads over the whole of each, and thins out
     * to nothing before the edge.
     */
    static float[] relief(float[] z, int n, float[] swell, int reach) {
        float[] s = blur(blur(z, n, reach), n, reach), f = new float[z.length];
        for (int i = 0; i < f.length; i++) { float d = s[i] - z[i], a = 1 - Math.max(0, Math.min(1, (Math.abs(d) - 0.9f) / 0.8f)); f[i] = Math.max(-HALF, Math.min(HALF, (d + swell[i]) * a)); }
        return f;
    }
    private static float[] blur(float[] a, int n, int k) {
        float[] b = new float[a.length], o = new float[a.length]; float w = 1f / (2 * k + 1);
        for (int r = 0; r < n; r++) { double s = 0; for (int e = -k; e <= k; e++) s += a[r * n + Math.max(0, e)]; for (int c = 0; c < n; c++) { b[r * n + c] = (float) (s * w); s += a[r * n + Math.min(n - 1, c + k + 1)] - a[r * n + Math.max(0, c - k)]; } }
        for (int c = 0; c < n; c++) { double s = 0; for (int e = -k; e <= k; e++) s += b[Math.max(0, e) * n + c]; for (int r = 0; r < n; r++) { o[r * n + c] = (float) (s * w); s += b[Math.min(n - 1, r + k + 1) * n + c] - b[Math.max(0, r - k) * n + c]; } }
        return o;
    }

    /** Velocity (m/s) in a cell: that over its faces. */
    float vx(int i) { return speed(ux[i], i % n < n - 1 ? ux[i + 1] : 0, h[i]); }
    float vz(int i) { return speed(uz[i], i / n < n - 1 ? uz[i + n] : 0, h[i]); }
    private static float speed(float a, float b, float h) { if (h < 0.02f) return 0; return a * b > 0 ? 0.5f * (a + b) : 0.5f * (Math.abs(a) > Math.abs(b) ? a : b); }
    /** 0..1: how much of the water here has only just arrived. */
    float front(int i) { return h[i] < 0.15f ? 0 : Math.max(0, Math.min(1, 1.6f * (h[i] - calm[i]) / h[i])); }
    double volume() { double v = 0; for (float d : h) v += d; return v * dx * dx; }
}
