package dev.mcweather.river;

/**
 * What becomes of rain and melting snow before it is in a stream, on the weather model's own cell size. Per square
 * metre (mm of water): plants and hollows hold the first few mm; then the soil sucks water in (Green and Ampt): dry
 * ground takes a short cloudburst whole, the more has gone in the slower it gets, down to the soil's own rate;
 * frozen, hardly any. What it cannot take runs off within a quarter of an hour; what sinks through comes out of the
 * hillside over days and keeps a stream alive. Snow falling gives nothing.
 */
public final class Ground {
    public final int n;
    public final float[] w, run, base, debt, held;
    private final float[] keep;                                     // mm held by plants and hollows before anything runs
    private final float[] last;
    public final float[] ks, cap;                                   // mm/h; mm
    static final double TAU_RUN = 900, TAU_BASE = 1.5 * 86400.0, DRY = 6 * 86400.0, DEGREE = 5.0 / 24;   // s; s; s; mm/h per K

    public Ground(int n, float[] steep) { this(n, steep, null); }

    /**
     * steep: 0 flat .. 1 mountain side, per cell: thin rocky soil. rate: mm/h the soil passes on when wet, or null
     * (11).
     */
    public Ground(int n, float[] steep, float[] rate) {
        this.n = n; int m = n * n;
        w = new float[m]; run = new float[m]; base = new float[m]; debt = new float[m]; held = new float[m]; keep = new float[m]; last = new float[m]; ks = new float[m]; cap = new float[m];
        java.util.Arrays.fill(w, 0.3f); java.util.Arrays.fill(last, Float.NaN);
        for (int i = 0; i < m; i++) { ks[i] = (rate == null ? 11 : rate[i]) * (1 - 0.75f * steep[i]); keep[i] = 5 - 3.5f * steep[i]; cap[i] = 100 - 70 * steep[i]; }
    }

    /**
     * Green-Ampt: mm/h a soil can take. k: its rate when wet (mm/h), w: how full (0..1, 0.3 when dry), cap: mm it
     * holds.
     */
    public static double takes(double k, double w, double cap) {
        double in = Math.max(1, (w - 0.3) * cap), suck = 0.6 * cap * (1 - w);
        return k * (1 + suck / in);
    }

    /** One cell, dt seconds. rain mm/h (liquid), t C, snow mm of water lying (NaN unknown). Returns runoff, mm/h. */
    public double step(int i, double dt, double rain, double t, double snow, boolean frozen) {
        double H = dt / 3600, melt = 0;
        if (snow == snow) {
            if (last[i] == last[i] && snow < last[i]) debt[i] = (float) Math.max(0, debt[i] - (last[i] - snow));
            last[i] = (float) snow;
            double left = Math.max(0, snow - debt[i]);
            if (left > 5 && w[i] < 0.8f) w[i] += (float) ((0.8f - w[i]) * Math.min(1, dt / 21600));
            if (left > 0 && t > 0) {
                melt = Math.min(left, (DEGREE * t + 0.0125 * rain * t) * H);
                debt[i] += (float) melt;
            } else if (left <= 0) debt[i] = (float) Math.min(debt[i], snow);
        }
        double fall = Math.max(0, rain) * H, stay = Math.min(fall, keep[i] - held[i]);
        held[i] += (float) stay; held[i] -= (float) (held[i] * Math.min(1, dt / 21600));
        double water = fall - stay + melt, k = frozen && melt <= 0 ? ks[i] * 0.1 : ks[i];
        if (water <= 0 && run[i] <= 0 && base[i] <= 0) { w[i] -= (float) (w[i] * Math.min(1, dt / DRY)); return 0; }
        double in = Math.min(water, Math.min((1 - w[i]) * cap[i] + 0.15 * k * H, takes(k, w[i], cap[i]) * H));
        double soil = w[i] * cap[i] + in, through = Math.min(soil, Math.max(0, w[i] - 0.55) / 0.45 * 0.5 * k * H);
        soil -= through;
        double over = Math.max(0, soil - cap[i]); soil -= over;
        w[i] = (float) (soil / cap[i]);
        w[i] -= (float) (w[i] * Math.min(1, dt / DRY));
        double r = run[i] + water - in + over, b = base[i] + through;
        double or = r * (1 - Math.exp(-dt / TAU_RUN)), ob = b * (1 - Math.exp(-dt / TAU_BASE));
        run[i] = (float) (r - or); base[i] = (float) (b - ob);
        if (run[i] < 1e-4f) run[i] = 0; if (base[i] < 1e-4f) base[i] = 0;
        return (or + ob) / H;
    }
}
