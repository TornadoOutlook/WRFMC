package dev.mcweather.synop;

/**
 * The continents of a world. Version 1 is one plan for all seeds: mountains in the west, dry high plains in their
 * lee, a warm sea in the south.
 */
public final class Land {
    public static final double L = 8192e3;
    public static final int N = 512;
    private static final double DX = L / N;
    /** m above the sea (negative: depth), 0..1: land, distance inland, lee and desert, cold current, mountain range. */
    public final float[] elev = new float[N * N], lnd = new float[N * N], inner = new float[N * N], dry = new float[N * N], cool = new float[N * N], ridge = new float[N * N];
    public final long seed;
    public static final int NEWEST = 2;
    public final int version;

    static double[] rand(long seed, long stream, int n) {
        double[] o = new double[n];
        long base = seed * 0x9E3779B97F4A7C15L + stream * 0xD1342543DE82EF95L;
        for (int i = 0; i < n; i++) {
            long z = base + (i + 1L) * 0x9E3779B97F4A7C15L;
            z = (z ^ z >>> 30) * 0xBF58476D1CE4E5B9L; z = (z ^ z >>> 27) * 0x94D049BB133111EBL; z ^= z >>> 31;
            o[i] = ((z >>> 12) + 0.5) / 0x1p52;
        }
        return o;
    }

    private static void ifft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int b = n >> 1;
            for (; (j & b) != 0; b >>= 1) j ^= b;
            j ^= b;
            if (i < j) { double t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double a = 2 * Math.PI / len;
            for (int k = 0; k < len / 2; k++) {
                double c = Math.cos(a * k), s = Math.sin(a * k);
                for (int i = k; i < n; i += len) {
                    int q = i + len / 2;
                    double x = re[q] * c - im[q] * s, y = re[q] * s + im[q] * c;
                    re[q] = re[i] - x; im[q] = im[i] - y; re[i] += x; im[i] += y;
                }
            }
        }
    }

    /**
     * Random field of unit variance with wave numbers lo..hi, power law p (numpy's irfft2 of the same half spectrum).
     */
    private static double[] noise(long seed, int stream, double lo, double hi, double p) {
        int h = N / 2 + 1; double[] q = rand(seed, stream, 2 * N * h);
        double[][] re = new double[h][N], im = new double[h][N];
        for (int k = 0; k < N; k++) for (int l = 0; l < h; l++) {
            int m = k < N / 2 ? k : k - N; double kk = k == 0 && l == 0 ? 1 : Math.sqrt((double) m * m + (double) l * l);
            if (kk < lo || kk > hi) continue;
            int i = k * h + l; double a = Math.pow(kk, p) * Math.sqrt(-2 * Math.log(q[i])), f = 2 * Math.PI * q[N * h + i];
            re[l][k] = a * Math.cos(f); im[l][k] = a * Math.sin(f);
        }
        for (int l = 0; l < h; l++) ifft(re[l], im[l]);
        double[] o = new double[N * N], r = new double[N], s = new double[N]; double sum = 0, sq = 0;
        for (int k = 0; k < N; k++) {
            for (int l = 0; l < h; l++) { r[l] = re[l][k]; s[l] = l == 0 || l == N / 2 ? 0 : im[l][k]; }
            for (int l = h; l < N; l++) { r[l] = r[N - l]; s[l] = -s[N - l]; }
            ifft(r, s);
            for (int i = 0; i < N; i++) { o[k * N + i] = r[i]; sum += r[i]; sq += r[i] * r[i]; }
        }
        double mean = sum / o.length, sd = Math.sqrt(sq / o.length - mean * mean);
        for (int i = 0; i < o.length; i++) o[i] /= sd;
        return o;
    }

    private static double w(double km) { double l = L / 1e3; return km + l / 2 - Math.floor((km + l / 2) / l) * l - l / 2; }
    private static double bump(double x, double y, double a, double b) { double p = w(x) / a, q = w(y) / b; return Math.exp(-p * p - q * q); }
    private static double far(double x, double y, double a, double b) { double p = w(x) / a, q = w(y) / b; return 1 - Math.sqrt(p * p + q * q); }
    private static double sq(double a) { return a * a; }
    private static double g2(double p, double a) { return Math.exp(-sq(p / a)); }
    private static double sm(double a, double b, double v) { double t = clip((v - a) / (b - a), 0, 1); return t * t * (3 - 2 * t); }
    private static double clip(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    /**
     * Version 2: sliders of the world creation screen in whole %, 100 = as the seed has it; land is the share of the
     * surface, 0 = as the seed has it.
     */
    public static final String[] SLIDERS = {"land", "size", "mountains", "islands", "lakes", "basins", "volcanoes", "plains", "peaks", "rugged"};
    public static final int[] LO = {0, 40, 0, 0, 0, 0, 0, 0, 0, 0}, HI = {85, 250, 200, 200, 300, 200, 200, 200, 200, 250}, STD = {0, 100, 100, 100, 100, 100, 100, 100, 100, 100};
    public final int[] p;
    /**
     * From how many km north and south of the middle on the climate goes by latitude, to poles and tropics
     * (Steer.northSouth).
     */
    public volatile int north = FROM, south = FROM;
    public static final int FROM = 1600;
    /** Share of the climate by latitude at y metres north; Land.far of the sidecar. */
    double far(double y) {
        int a = y > 0 ? north : south; double s = clip((Math.abs(y) - a * 1e3) / (a == FROM ? 800e3 : 500e3), 0, 1);
        return s * s * (3 - 2 * s);
    }

    public static int[] clamp(int[] p) {
        int[] o = STD.clone(); if (p != null && (p.length == o.length || p.length == 9)) for (int i = 0; i < p.length; i++) o[i] = Math.max(LO[i], Math.min(HI[i], p[i]));
        return o;
    }

    public Land(long seed, int version, int[] sliders) {
        this.seed = seed; this.version = version; p = version >= 2 ? clamp(sliders) : STD;
        if (version >= 2) plates(); else plan();
    }

    private void plan() {
        double[] j = rand(seed, 9, 16); for (int i = 0; i < j.length; i++) j[i] = 2 * j[i] - 1;
        double[] n1 = noise(seed, 1, 3, 90, -1.9), n3 = noise(seed, 3, 4, 100, -1.3), rag = noise(seed, 5, 24, 200, -1.5),
                crest = noise(seed, 6, 14, 120, -1.1), along = noise(seed, 7, 3, 12, -1.0), table = noise(seed, 8, 4, 18, -1.4);
        for (int k = 0; k < N; k++) for (int i = 0; i < N; i++) {
            int o = k * N + i; double x = w(i * DX / 1e3), y = w(k * DX / 1e3), rg = rag[o];
            double rdg = Math.exp(-Math.abs(crest[o]) / 0.45);
            // coasts: a large continent and a smaller one, a warm gulf in the south, great lakes, all with ragged
            // edges
            double s = Math.max(far(x - (100 + 150 * j[0]), y - (500 + 100 * j[1]), 2350, 2000), 0.8 * far(x - (4150 + 200 * j[2]), y - (-500 + 500 * j[3]), 950, 1500));
            s = s + 0.16 * n1[o] + 0.35 * bump(x + 1050, y - 300, 450, 1500) - 1.5 * bump(x - (350 + 200 * j[4]), y - (-1750 + 60 * j[5]), 950, 520) + 0.45 * bump(x, y + 250, 800, 550);
            s = s + 0.035 * rg * g2(s, 0.35);
            double lake = bump(x - (850 + 200 * j[8]), y - (850 + 150 * j[9]), 420, 170); if (s > 0.1 && lake * (1 + 0.9 * rg) > 0.95) s = -0.012;
            boolean main = s > 0;
            double ax = x - 900 - 150 * j[10], an = Math.atan2(y + 2350, ax);
            double isl = 1.15 * g2(Math.hypot(ax, y + 2350) - 850, 70) * g2(an - 0.25, 1.1) * sm(-0.2, 0.6, Math.sin(9 * an + 3 * j[11])) * (0.75 + 0.35 * rg);
            for (int q = 0; q < 7; q++) isl = Math.max(isl, (1 - 0.09 * q) * bump(x - (-2300 - 150 * q + 200 * j[12]), y - (-1900 + 95 * q + 200 * j[13]), 55, 55) * (1 + 0.2 * rg));
            if (!main && isl > 0.55) s = 0.10 * (isl - 0.55);
            double d = x - (-1050 + 120 * j[6] + 170 * Math.sin(2 * Math.PI * (y / 2700 + j[7])));
            double ns = 1 / (1 + Math.exp(-(y + 1500) / 150)) / (1 + Math.exp((y - 2300) / 200));
            double hi = 0.55 + 0.45 * sm(-1.0, 1.0, along[o]), wid = 190 + 90 * sm(-1.2, 1.2, table[o]);
            double hills = 60 + 260 * sm(0.0, 0.5, s) + 90 * n3[o];
            double m = ns * (g2(d, wid) * hi * (900 + 3000 * rdg) + 0.6 * g2(d + 520, 110) * hi * (500 + 2600 * rdg)
                    + 1500 * (d < 0 ? g2(d, 420) : Math.pow(clip(1 - d / 900, 0, 1), 1.2)) * (0.85 + 0.15 * hi));
            m += g2(x - (1350 + 100 * j[14]) - 0.45 * (y - 200), 150) * g2(y - 200, 900) * (150 + 1300 * rdg) * hi;
            if (Math.abs(w(x - 4150)) < 1400) m += g2(w(x - 4250 - 200 * j[2]) + 0.3 * y, 200) * (500 + 2600 * rdg) * hi;
            m += 700 * sm(0.5, 1.6, table[o]) * sm(0.15, 0.5, s) * (1 - bump(x, y + 250, 750, 600));
            m = m + rdg * 0.30 * Math.max(m - 300, 0) + (main ? 0 : 1500 * clip(isl - 0.55, 0, 1) / 0.45 * (1 + rdg));
            double shore = 1 - Math.exp(-Math.max(s, 0) / 0.05);
            elev[o] = (float) Math.min(s > 0 ? 5 + shore * Math.max(m + hills, 20) : -Math.min(4000, 60 + 9000 * -s), 4200);
            double l = 1 / (1 + Math.exp(-s / 0.015)); lnd[o] = (float) l;
            dry[o] = (float) (l * ns * Math.exp(-sq(d < 0 ? d / 500 : Math.max(d - 250, 0) / 330)) * clip(1.15 - (y + 200) / 3200, 0.35, 1.1));
            inner[o] = (float) (l * clip(Math.max(s, 0) / 0.35, 0, 1));
            cool[o] = (float) ((1 - l) / (1 + Math.exp((d + 250) / 120)) * Math.exp(-sq((x + 1700) / 800) - sq((y - 300) / 1300)));
            ridge[o] = (float) (l * ns * Math.exp(-sq(d / 260)));
        }
    }

    /** Three periodic running means over 2 r + 1 cells in both directions. */
    private static double[] blur(double[] a, int r) {
        double[] b = new double[N * N]; double f = 1.0 / (2 * r + 1); a = a.clone();
        for (int t = 0; t < 3; t++) {
            for (int i = 0; i < N; i++) {
                double c = 0; for (int k = -r; k <= r; k++) c += a[(k & N - 1) * N + i];
                for (int k = 0; k < N; k++) { b[k * N + i] = c * f; c += a[(k + r + 1 & N - 1) * N + i] - a[(k - r & N - 1) * N + i]; }
            }
            for (int k = 0; k < N; k++) {
                int o = k * N; double c = 0; for (int i = -r; i <= r; i++) c += b[o + (i & N - 1)];
                for (int i = 0; i < N; i++) { a[o + i] = c * f; c += b[o + (i + r + 1 & N - 1)] - b[o + (i - r & N - 1)]; }
            }
        }
        return a;
    }

    private static void cone(double[] m, double[] rdg, double x, double y, double rad, double top, double rough) {
        double km = DX / 1e3; int w = (int) (3 * rad / km) + 1, i = (int) (x / km), j = (int) (y / km);
        for (int b = j - w; b <= j + w; b++) for (int a = i - w; a <= i + w; a++) {
            int o = (b & N - 1) * N + (a & N - 1); m[o] += top * Math.exp(-(sq(a * km - x) + sq(b * km - y)) / (rad * rad)) * (1 - rough + 1.3 * rough * rdg[o]);
        }
    }

    /** The value dx km east and dy km north of cell (k, i). */
    private static double ro(double[] a, int k, int i, double dx, double dy) {
        double km = DX / 1e3; return a[(k + (int) Math.rint(dy / km) & N - 1) * N + (i + (int) Math.rint(dx / km) & N - 1)];
    }

    /** Version 2 (class Land2 of land.py, which explains the steps). */
    private void plates() {
        final double km = DX / 1e3, l = L / 1e3; final int nn = N * N;
        final double lp = p[0] / 100.0, sz = p[1] / 100.0, mo = p[2] / 100.0, isn = p[3] / 100.0, lk = p[4] / 100.0, ba = p[5] / 100.0, vo = p[6] / 100.0, pn = p[7] / 100.0, pk = p[8] / 100.0;
        double[][] spec = {{11, 2, 40, -1.6}, {12, 2, 40, -1.6}, {5, 24, 200, -1.5}, {6, 14, 120, -1.1}, {7, 3, 12, -1.0}, {8, 4, 18, -1.4},
                {1, Math.max(1.0, 1 / sz), 4 / sz, -1.2}, {2, 5, 90, -1.7}, {9, 2, 7, -0.8}, {10, 2, 14, -1.2}, {3, 4, 100, -1.3}, {13, 1, 7, -1.0}, {14, 2, 9, -1.0}};
        double[][] f = java.util.Arrays.stream(spec).parallel().map(p -> noise(seed, (int) p[0], p[1], p[2], p[3])).toArray(double[][]::new);
        double[] wx = f[0], wy = f[1], rag = f[2], crest = f[3], along = f[4], table = f[5], n1 = f[6], n2 = f[7], n9 = f[8], n10 = f[9], n3 = f[10], n13 = f[11], n14 = f[12];
        double[] r = rand(seed, 29, 160); int n = Math.min(20, Math.max(3, (int) ((7 + (int) (r[0] * 7)) / Math.pow(sz, 0.7) + 0.5))); double share = lp >= 0.05 ? lp : 0.27 + 0.15 * r[1], big = r[2];
        double[] px = new double[n], py = new double[n], vx = new double[n], vy = new double[n], cr = new double[n];
        for (int i = 0; i < n; i++) {
            px[i] = l * r[10 + i]; py[i] = l * r[30 + i]; double an = 2 * Math.PI * r[50 + i], sp = 0.3 + 0.7 * r[70 + i];
            vx[i] = sp * Math.cos(an); vy[i] = sp * Math.sin(an); cr[i] = 2 * r[90 + i] - 1;
        }
        double[][] pf = new double[n][n], po = new double[n][n];
        for (int i = 0; i < n; i++) for (int q = 0; q < i; q++) {
            double ex = w(px[q] - px[i]), ey = w(py[q] - py[i]), conv = ((vx[i] - vx[q]) * ex + (vy[i] - vy[q]) * ey) / (Math.sqrt(ex * ex + ey * ey) + 1e-9);
            if (conv > 0.05) { pf[i][q] = Math.min(1, conv / 0.7); po[i][q] = 0.5 + 0.5 * Math.signum(cr[i] - cr[q]); }
        }
        final double vw = 260 * Math.sqrt(sz), pan = clip((sz - 2.0) / 0.5, 0, 1) * clip(1 - isn / 0.3, 0, 1);
        double[] band = new double[nn], wide = new double[nn], h = new double[nn];
        java.util.stream.IntStream.range(0, N).parallel().forEach(k -> {
            double[] d = new double[n], a = new double[n], b = new double[n];
            for (int c = 0; c < N; c++) {
                int o = k * N + c; double x = c * km + 170 * wx[o], y = k * km + 170 * wy[o], mn = 1e30, sa = 0, sb = 0, bd = 0, wd = 0, cs = 0;
                for (int i = 0; i < n; i++) { d[i] = Math.sqrt(sq(w(x - px[i])) + sq(w(y - py[i]))); mn = Math.min(mn, d[i]); }
                for (int i = 0; i < n; i++) { sa += a[i] = Math.exp(-(d[i] - mn) / 75); sb += b[i] = Math.exp(-(d[i] - mn) / vw); }
                for (int i = 0; i < n; i++) { a[i] /= sa; b[i] /= sb; cs += b[i] * cr[i]; }
                for (int i = 0; i < n; i++) for (int q = 0; q < i; q++) if (pf[i][q] > 0) {
                    bd += 4 * a[i] * a[q] * pf[i][q] * (0.5 + a[i] * po[i][q] + a[q] * (1 - po[i][q])); wd += 4 * b[i] * b[q] * pf[i][q];
                }
                band[o] = Math.min(bd, 1.2); wide[o] = Math.min(wd, 1.2);
                h[o] = 0.80 * cs + (0.60 + 0.35 * big) * n1[o] + (0.27 - 0.13 * big) * (0.5 + 0.5 * isn) * n2[o] + 0.35 * band[o] + 0.035 * rag[o];
                if (pan > 0) h[o] += 0.9 * pan * (Math.cos(2 * Math.PI * (c * km / l - r[130])) + Math.cos(2 * Math.PI * (k * km / l - r[131])));
            }
        });
        double[] so = h.clone(); java.util.Arrays.parallelSort(so); double t = so[(int) ((1 - share) * nn)];
        double[] s = new double[nn], el = new double[nn], land = new double[nn], high = new double[nn], flat = new double[nn], sea = new double[nn], hi = new double[nn];
        double[] z = rand(seed, 30, 512), va = rand(seed, 31, 3600), mt = new double[nn], rd = new double[nn], fl = new double[nn], il = new double[nn]; boolean[] mn = new boolean[nn];
        int hot = Math.min(8, (int) ((2 + (int) (3 * r[3])) * (0.5 * isn + 0.5 * vo) + 0.5));
        java.util.stream.IntStream.range(0, N).parallel().forEach(k -> {
            for (int c = 0; c < N; c++) {
                int o = k * N + c; double x = c * km, y = k * km, v = 0.45 * (h[o] - t), rg = rag[o], rdg = Math.exp(-Math.abs(crest[o]) / 0.45); boolean main = v > 0;
                double isl = main ? 0 : Math.sqrt(isn) * band[o] * sm(-0.4, 0.8, along[o]) * (0.75 + 0.4 * rg);
                if (!main) for (int i = 0; i < hot; i++) {
                    double hx = l * z[i], hy = l * z[8 + i], a = 2 * Math.PI * z[16 + i];
                    for (int q = 0; q < 7; q++) isl = Math.max(isl, (1 - 0.09 * q) * g2(w(x - hx - 150 * q * Math.cos(a)), 55) * g2(w(y - hy - 150 * q * Math.sin(a)), 55) * (1 + 0.2 * rg));
                }
                if (!main && isl > 0.55) v = 0.10 * (isl - 0.55);
                double g = hi[o] = 0.55 + 0.45 * sm(-1.0, 1.0, along[o]);
                if (lk > 0 && v > 0.10 && table[o] < -1.3 + 0.3 * lk && rg > Math.max(0, 2.0 - 0.7 * lk) + 0.5 * wide[o]) v = -0.012;
                double old = sm(0.7, 1.3, n9[o]) * g2(n10[o], 0.22);
                double m = mo * (band[o] * g * (900 + 3200 * rdg) + 1300 * wide[o] * (1 - 0.35 * r[4]) * (0.75 + 0.25 * g) + old * (150 + 1300 * rdg) * g + 700 * sm(0.5, 1.6, table[o]) * sm(0.1, 0.4, v));
                double low = 1 - Math.min(1, 1.5 * band[o]), fp = pn > 0 ? low * sm(1.6 - 0.8 * pn, 2.2 - 0.8 * pn, n13[o]) : 0;
                mt[o] = m * (1 - 0.85 * fp) - 550 * ba * low * sm(0.6, 1.5, n14[o]) * sm(0.08, 0.25, v);
                s[o] = v; rd[o] = rdg; fl[o] = fp; il[o] = isl; mn[o] = main;
            }
        });
        // volcanoes along the ranges and alone on the plains, and lone massifs
        for (int i = 0; i < (int) (600 * vo); i++) {
            double x = l * va[3 * i], y = l * va[3 * i + 1]; int o = (int) (y / km) * N + (int) (x / km);
            if (band[o] > 0.55 && mn[o]) cone(mt, rd, x, y, 24 + 14 * va[3 * i + 2], 900 + 1500 * va[3 * i + 2], 0);
        }
        for (int i = 0; i < (int) (6 * vo); i++) cone(mt, rd, l * z[24 + i], l * z[36 + i], 24 + 16 * z[48 + i], 1500 + 1800 * z[60 + i], 0);
        for (int i = 0; i < (int) (10 * pk); i++) cone(mt, rd, l * z[432 + i], l * z[452 + i], 30 + 45 * z[472 + i], 1100 + 1700 * z[492 + i], 0.6);
        java.util.stream.IntStream.range(0, N).parallel().forEach(k -> {
            for (int o = k * N; o < k * N + N; o++) {
                double v = s[o], m = mt[o], rdg = rd[o];
                m = m + rdg * 0.30 * Math.max(m - 300, 0) + (mn[o] ? 0 : 1500 * clip(il[o] - 0.55, 0, 1) / 0.45 * (1 + rdg));
                double hills = 60 + (260 * sm(0.0, 0.4, v) + 90 * n3[o]) * (1 - 0.6 * fl[o]), shore = 1 - Math.exp(-Math.max(v, 0) / 0.04);
                double e = v > 0 ? 5 + shore * Math.max(m + hills, 20) : -Math.min(4000, 60 + 9000 * -v); if (e > 3000) e = 3000 + 1400 * (1 - Math.exp(-(e - 3000) / 1400));
                el[o] = e; land[o] = e > 0 ? 1 : 0; sea[o] = 1 - land[o]; high[o] = clip((e - 700) / 900, 0, 1); flat[o] = clip((e - 450) / 500, 0, 1);
            }
        });
        double[] hb = blur(high, 6), sb = blur(sea, 10), nb = blur(land, 8), wb = blur(land, 24), fb = blur(flat, 6);
        double best = -1e30; int at = 0;
        for (int k = 0; k < N; k++) for (int i = 0; i < N; i++) {
            int o = k * N + i;
            double sc = Math.max(ro(hb, k, i, -600, 0), ro(hb, k, i, -900, 0)) + 0.5 * ro(hb, k, i, -750, 450) + 0.5 * ro(hb, k, i, -750, -350)
                    + Math.max(ro(sb, k, i, 0, -750), ro(sb, k, i, 200, -1050)) + 0.7 * ro(sb, k, i, 500, -800) + 0.6 * ro(nb, k, i, 0, 500) + 0.5 * ro(nb, k, i, 500, 100)
                    - 2.0 * fb[o] - 9 * clip(0.98 - nb[o], 0, 1) + 1.5 * Math.min(wb[o], 0.7) - (el[o] < 40 ? 9 : 0);
            if (sc > best) { best = sc; at = o; }
        }
        int iy = at / N, ix = at % N; double[] ln = new double[nn], ls = new double[nn], ga = new double[nn], hum = new double[nn], west = new double[nn], east = new double[nn], south = new double[nn];
        for (int k = 0; k < N; k++) for (int i = 0; i < N; i++) {
            int o = k * N + i, a = (k + iy & N - 1) * N + (i + ix & N - 1); double u = 1 / (1 + Math.exp(-s[a] / 0.012));
            elev[o] = (float) el[a]; lnd[o] = (float) u; ln[o] = u; ridge[o] = (float) (u * clip(band[a] * hi[a], 0, 1));
            ls[o] = Math.exp(-km * u * (1.0 / 1500 + sq(Math.max(el[a], 0) / 1800) / 250)); ga[o] = 1 - Math.exp(-km * (1 - u) / 350);
        }
        // humidity carried by the winds, twice around the world; and how far a coast lies to the east (cold currents
        // run along west coasts)
        double[] shade = new double[nn], q = new double[N], p = new double[N];
        for (int k = 0; k < N; k++) {
            double a = 1, b = 1, c = 0;
            for (int i = 0; i < 2 * N; i++) {
                int o = k * N + i % N, u = k * N + N - 1 - i % N;
                a = (a + (1 - a) * ga[o]) * ls[o]; west[o] = a; b = (b + (1 - b) * ga[u]) * ls[u]; east[u] = b; c = Math.max(c * Math.exp(-km / 550), ln[u]); shade[u] = c;
            }
        }
        java.util.Arrays.fill(q, 1);
        for (int k = 0; k < 2 * N; k++) for (int i = 0, o = k % N * N; i < N; i++, o++) {
            if (i == 0) { if (k % 2 == 1) { System.arraycopy(q, 0, p, 1, N - 1); p[0] = q[N - 1]; } else System.arraycopy(q, 0, p, 0, N); }
            q[i] = south[o] = (p[i] + (1 - p[i]) * ga[o]) * ls[o];
        }
        double[] cl = new double[nn];
        for (int k = 0; k < N; k++) { double tr = 1 - sm(-1900, -1100, w(k * km)); for (int i = 0; i < N; i++) {
            int o = k * N + i; hum[o] = 1 - (1 - 0.7 * ((1 - tr) * west[o] + tr * east[o])) * (1 - 0.95 * south[o]); cl[o] = (1 - ln[o]) * Math.max(shade[o] - 0.2, 0) / 0.8;
        } }
        double[] hu = blur(hum, 4), cb = blur(cl, 3), in = blur(ln, 12);
        for (int k = 0; k < N; k++) for (int i = 0; i < N; i++) {
            int o = k * N + i; double y = w(k * km);
            dry[o] = (float) clip(ln[o] * (1 - sm(0.28, 0.72, hu[o])) * clip(1.15 - (y + 200) / 3200, 0.35, 1.1), 0, 1.1);
            cool[o] = (float) (cb[o] * (1 - ln[o]) * g2(y - 300, 1300)); inner[o] = (float) (ln[o] * clip(2.2 * (in[o] - 0.5), 0, 1));
        }
    }

    /** Height without corners: a cubic B-spline through the cells around, which also evens out single peaks. */
    public double smooth(double x, double y) {
        double gx = x / DX, gy = y / DX; int i = (int) Math.floor(gx), k = (int) Math.floor(gy); double f = gx - i, g = gy - k, o = 0;
        for (int b = -1; b <= 2; b++) { double r = 0; for (int a = -1; a <= 2; a++) r += spline(f, a) * elev[(k + b & N - 1) * N + (i + a & N - 1)]; o += spline(g, b) * r; }
        return o;
    }
    private static double spline(double f, int a) {
        double t = Math.abs(f - a); return t < 1 ? (4 - 6 * t * t + 3 * t * t * t) / 6 : t < 2 ? (2 - t) * (2 - t) * (2 - t) / 6 : 0;
    }

    /** One of the fields at a world point, x east and y north in metres. */
    public double at(float[] a, double x, double y) {
        double gx = x / DX, gy = y / DX; int i = (int) Math.floor(gx), k = (int) Math.floor(gy); double f = gx - i, g = gy - k;
        int i0 = Math.floorMod(i, N), i1 = Math.floorMod(i + 1, N), k0 = Math.floorMod(k, N), k1 = Math.floorMod(k + 1, N);
        return (1 - f) * (1 - g) * a[k0 * N + i0] + f * (1 - g) * a[k0 * N + i1] + (1 - f) * g * a[k1 * N + i0] + f * g * a[k1 * N + i1];
    }
}
