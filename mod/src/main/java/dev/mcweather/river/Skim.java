package dev.mcweather.river;

import java.util.Arrays;

/** The speed of the water at its surface. */
final class Skim {
    final int n; final float[] vx, vz;                                   // surface velocity (m/s) per cell
    private final float[] ex, ez, th, sx, sz, st, sw;
    Skim(int n) { this.n = n; int m = n * n; vx = new float[m]; vz = new float[m]; ex = new float[m]; ez = new float[m]; th = new float[m]; sx = new float[m]; sz = new float[m]; st = new float[m]; sw = new float[m]; }

    void run(Surge g, int steps) {
        int m = n * n;
        for (int i = 0; i < m; i++) if (g.h[i] > 0.03f) { vx[i] = g.vx(i); vz[i] = g.vz(i); } else { vx[i] = vz[i] = 0; th[i] = 0; }
        for (int e = 0; e < steps; e++) {
            Arrays.fill(sx, 0); Arrays.fill(sz, 0); Arrays.fill(st, 0); Arrays.fill(sw, 0);
            for (int i = 0; i < m; i++) {
                float h = g.h[i]; if (h <= 0.03f) continue;
                boolean own = th[i] > 0; float x = own ? ex[i] : vx[i], z = own ? ez[i] : vz[i], t = own ? th[i] : h; double v = Math.sqrt(x * x + z * z);
                if (v < 1.2) continue;
                if (!own) t = (float) Math.max(h, Math.min(3 * h, Math.hypot(g.qx[i], g.qz[i]) / v));
                float keep = (float) Math.exp(-g.dx / (25 * t + 4));
                double c = i % n + x / v, r = i / n + z / v; int c0 = (int) Math.floor(c), r0 = (int) Math.floor(r); double a = c - c0, b = r - r0;
                for (int k = 0; k < 4; k++) {
                    int cc = c0 + (k & 1), rr = r0 + (k >> 1); if (cc < 0 || rr < 0 || cc >= n || rr >= n) continue;
                    float w = (float) (((k & 1) == 0 ? 1 - a : a) * (k < 2 ? 1 - b : b)); if (w < 0.02f) continue;
                    int j = rr * n + cc; if (g.h[j] <= 0.15f || g.h[j] < 1.2f * t) continue;
                    sx[j] += w * x * keep; sz[j] += w * z * keep; st[j] += w * t; sw[j] += w;
                }
            }
            for (int j = 0; j < m; j++) {
                if (sw[j] <= 0) { th[j] = 0; continue; }
                float f = (float) Math.sqrt(Math.min(1, sw[j])) / sw[j], x = sx[j] * f, z = sz[j] * f;
                float a = x * x + z * z, b = vx[j] * vx[j] + vz[j] * vz[j];
                if (a > b) { ex[j] = x; ez[j] = z; } else if (a > 0.3f * b) { ex[j] = vx[j]; ez[j] = vz[j]; } else { th[j] = 0; continue; }
                th[j] = st[j] / sw[j] * 1.06f;
            }
        }
        for (int i = 0; i < m; i++) if (th[i] > 0) { vx[i] = ex[i]; vz[i] = ez[i]; }
    }
}
