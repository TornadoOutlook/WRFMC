package dev.mcweather.client;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The highs and lows worth a letter on a pressure chart. */
final class Centres {
    private Centres() {}
    /**
     * hPa a centre must stand out: a low is this much deeper than the pass one crosses to a deeper low, a high as
     * much above its pass.
     */
    static final float STAND_OUT = 3f;
    record At(int cell, boolean low) {}

    /** f: n x n pressures (hPa). */
    static List<At> find(float[] f, int n) {
        List<At> o = new ArrayList<>();
        for (boolean low : new boolean[]{true, false}) for (int c : flood(f, n, low ? 1 : -1)) if (low ? f[c] < 1010 : f[c] > 1016) o.add(new At(c, low));
        return o;
    }

    /** Fills the field from its lowest value up. */
    private static List<Integer> flood(float[] f, int n, float sign) {
        long[] order = new long[n * n]; int m = 0;
        for (int i = 0; i < n * n; i++) if (Float.isFinite(f[i])) order[m++] = ((long) Math.round(sign * f[i] * 1000) + (1L << 30)) << 32 | i;
        Arrays.sort(order, 0, m);
        int[] of = new int[n * n]; Arrays.fill(of, -1);
        List<Integer> out = new ArrayList<>();
        for (int k = 0; k < m; k++) {
            int i = (int) order[k], r = -1, x = i % n, y = i / n;
            for (int b = Math.max(0, y - 1); b <= Math.min(n - 1, y + 1); b++) for (int a = Math.max(0, x - 1); a <= Math.min(n - 1, x + 1); a++) {
                int j = b * n + a; if (j == i || of[j] < 0) continue;
                int q = root(of, j); if (q == r) continue;
                if (r < 0) { r = q; continue; }
                int deep = sign * f[q] < sign * f[r] ? q : r, end = deep == q ? r : q;
                if (sign * (f[i] - f[end]) >= STAND_OUT) add(out, end, n);
                of[end] = deep; r = deep;
            }
            of[i] = r < 0 ? i : r;
        }
        if (m > 0 && sign * (f[(int) order[m - 1]] - f[(int) order[0]]) >= STAND_OUT) add(out, (int) order[0], n);
        return out;
    }
    private static void add(List<Integer> o, int c, int n) { int x = c % n, y = c / n, e = n / 24; if (x >= e && y >= e && x < n - e && y < n - e) o.add(c); }
    private static int root(int[] of, int i) { while (of[i] != i) { of[i] = of[of[i]]; i = of[i]; } return i; }
}
