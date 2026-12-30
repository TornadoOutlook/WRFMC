package dev.mcweather.river;

import java.util.*;

/** No Minecraft classes. */
final class Hollows {
    static final double DEEP = 3, BIG = 1e5, SOAK = 5 / 3.6e6;       // m; m3: smaller hollows count as full; m/s a lake loses
    final boolean[] end;
    final int[] of;                                                  // lake of each cell, -1 none
    private final int[] bottom, out; private final double[] full;    // per lake: its cell; cell beyond the rim; m3 it holds
    private final float[][] ground; private final double[][] cum; private final double A;
    final double[] level;                                            // m, NaN while empty

    Hollows(int n, double L, float[] h, boolean[] sink) {
        int m = n * n; end = new boolean[m]; of = new int[m]; Arrays.fill(of, -1); A = L * L;
        List<Integer> bs = new ArrayList<>(), os = new ArrayList<>(); List<Double> vs = new ArrayList<>();
        int[] seen = new int[m], q = new int[m], to = new int[m], order = new int[m], rank = new int[m]; float[] spill = new float[m];
        // a hollow inside a hollow only shows once the outer one drains to its own bottom
        for (int round = 1; round <= 8; round++) {
            Net.flood(n, h, sink, null, end, spill, to, order, rank); boolean more = false;
            for (int s = 0; s < m; s++) {
                if (seen[s] == round || sink[s] || spill[s] - h[s] < 0.01f) continue;
                int a = 0, b = 0, low = s; q[b++] = s; seen[s] = round; double v = 0;
                while (a < b) {
                    int i = q[a++], c = i % n, r = i / n; v += (spill[i] - h[i]) * A; if (h[i] < h[low]) low = i;
                    for (int d = 0; d < 8; d++) {
                        int cc = c + Net.DC[d], rr = r + Net.DR[d], j = rr * n + cc;
                        if (cc < 0 || rr < 0 || cc >= n || rr >= n || seen[j] == round || sink[j] || spill[j] - h[j] < 0.01f || spill[j] != spill[i]) continue;
                        seen[j] = round; q[b++] = j;
                    }
                }
                if (v < BIG || spill[low] - h[low] < DEEP) continue;
                int id = bs.size(), o = low; while (o >= 0 && spill[o] >= spill[low]) o = to[o];
                for (int e = 0; e < b; e++) of[q[e]] = id;
                end[low] = true; bs.add(low); os.add(o); vs.add(v); more = true;
            }
            if (!more) break;
        }
        int k = bs.size(); bottom = new int[k]; out = new int[k]; full = new double[k]; ground = new float[k][]; cum = new double[k][]; level = new double[k]; Arrays.fill(level, Double.NaN);
        int[] many = new int[k]; for (int i = 0; i < m; i++) if (of[i] >= 0) many[of[i]]++;
        for (int e = 0; e < k; e++) { bottom[e] = bs.get(e); out[e] = os.get(e); full[e] = vs.get(e); ground[e] = new float[many[e]]; cum[e] = new double[many[e]]; }
        for (int i = 0; i < m; i++) if (of[i] >= 0) ground[of[i]][--many[of[i]]] = h[i];
        for (int e = 0; e < k; e++) { Arrays.sort(ground[e]); double s = 0; for (int i = 0; i < ground[e].length; i++) cum[e][i] = s += ground[e][i]; }
    }
    int count() { return bottom.length; }

    /**
     * The lakes dt seconds on: what soaks away, how high they stand, and into add (m3/s, for the next step) what runs
     * over.
     */
    void step(double dt, float[] s, float[] add) {
        for (int e = 0; e < bottom.length; e++) {
            int b = bottom[e]; if (s[b] <= 0) { level[e] = Double.NaN; continue; }
            float[] g = ground[e]; int k = wet(e, s[b]);
            double v = Math.max(0, s[b] - SOAK * k * A * dt), over = v - full[e];
            if (over > 0) { v = full[e]; if (out[e] >= 0) add[out[e]] += (float) (over / dt); }
            s[b] = (float) v; k = wet(e, v);
            level[e] = v < 100 || g.length == 0 ? Double.NaN : (v / A + cum[e][k - 1]) / k;
        }
    }
    /** How many of its cells, lowest first, lie under a lake of v m3. */
    private int wet(int e, double v) {
        float[] g = ground[e]; int lo = 1, hi = Math.max(1, g.length); double u = v / A;
        while (lo < hi) { int k = (lo + hi + 1) / 2; if (k * (double) g[k - 1] - cum[e][k - 1] <= u) lo = k; else hi = k - 1; }
        return lo;
    }
    /** Level (m) of the lake a cell belongs to, whether the cell is under water or not; NaN: none. */
    double levelAt(int i) { int e = of[i]; return e < 0 ? Double.NaN : level[e]; }
}
