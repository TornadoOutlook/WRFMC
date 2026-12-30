package dev.mcweather.micro;

import dev.mcweather.link.WeatherState;

import static dev.mcweather.micro.MicroTile.*;

/**
 * One per model snapshot, immutable; {@link #apply} turns the model's weather at a place into the weather on that
 * very ground. No Minecraft classes.
 */
public final class MicroSky {
    /** The weather at a place. Filled with the model's values, then changed by apply. */
    public static final class Local {
        public float t, td, rh, wx, wz, gust, rain, snow, cover, elev, tsk;   // C, C, %, m/s, mm/h, 0..1, m, C
        public float h = Float.NaN;                                          // the ground the values are for (m)
        public float dAlt, dPool, dSun, dSky, dWater, dWood, slopeWind, factor = 1, canyon, svf = 1;
        void clear() { h = Float.NaN; dAlt = dPool = dSun = dSky = dWater = dWood = slopeWind = canyon = 0; factor = svf = 1; }
        public float dT() { return dAlt + dPool + dSun + dSky + dWater + dWood; }
        public float speed() { return (float) Math.hypot(wx, wz); }
    }

    private static final ThreadLocal<float[]> POINT = ThreadLocal.withInitial(() -> new float[F]);
    final double sinH, sunE, sunS;
    final float direct, night;                                               // W/m2 on a surface facing it; 0..1 since sunset
    private final Lapse in, out;
    private final Pool pool;

    public MicroSky(WeatherState.Snapshot s, double latDeg, int dayOfYear, double hour, MicroSky old) {
        double[] sun = sun(latDeg, dayOfYear, hour);
        sinH = sun[0]; sunE = sun[1]; sunS = sun[2];
        direct = sinH <= 0 ? 0 : (float) (1100 * Math.pow(0.7, Math.pow(1 / Math.max(0.03, sinH), 0.68)));
        night = (float) clamp((0.05 - sinH) / 0.1);
        in = s.inner() == null ? null : new Lapse(s.inner(), night);
        out = s.outer() == null ? null : new Lapse(s.outer(), night);
        pool = new Pool(s, old == null ? null : old.pool, night, hoursDark(latDeg, dayOfYear, hour), hour);
    }

    /** {sine of the height, east, south} for local solar time in hours. */
    static double[] sun(double lat, int doy, double hour) {
        double d = decl(doy), f = Math.toRadians(lat), w = Math.toRadians(15 * (hour - 12));
        double up = Math.sin(f) * Math.sin(d) + Math.cos(f) * Math.cos(d) * Math.cos(w);
        double e = -Math.cos(d) * Math.sin(w), n = Math.cos(f) * Math.sin(d) - Math.sin(f) * Math.cos(d) * Math.cos(w), l = Math.max(1e-6, Math.hypot(e, n));
        return new double[]{up, e / l, -n / l};
    }
    private static double decl(int doy) { return Math.toRadians(23.44) * Math.sin(2 * Math.PI * (doy - 81) / 365.25); }
    private static double hoursDark(double lat, int doy, double hour) {
        double c = -Math.tan(Math.toRadians(lat)) * Math.tan(decl(doy)), half = c <= -1 ? 12 : c >= 1 ? 0 : Math.toDegrees(Math.acos(c)) / 15;
        double d = ((hour - 12 - half) % 24 + 24) % 24;
        return d < 24 - 2 * half ? d : 0;
    }

    static double clamp(double v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
    static double smooth(double a, double b, double x) { double t = clamp((x - a) / (b - a)); return t * t * (3 - 2 * t); }

    /**
     * Change of the model's own temperature and dew point with height (K/m, + = colder above), fitted over patches of
     * the grid.
     */
    static final class Lapse {
        private static final int B = 8;
        final WeatherState.Grid g; final float[] t = new float[B * B], d = new float[B * B];
        Lapse(WeatherState.Grid g, float night) {
            this.g = g;
            float[] e = g.fields().get("elev"), a = g.fields().get("t2"), b = g.fields().get("td2");
            // until the ground is rough enough to tell: well mixed by day, stable at night
            float t0 = 0.0075f - 0.0035f * night, d0 = 0.0035f;
            java.util.Arrays.fill(t, t0); java.util.Arrays.fill(d, d0);
            if (e == null || a == null || b == null) return;
            int n = g.n(), w = n / B;
            for (int q = 0; q < B * B; q++) {
                int r0 = Math.max(0, (q / B) * w - w / 2), r1 = Math.min(n, r0 + 2 * w), c0 = Math.max(0, (q % B) * w - w / 2), c1 = Math.min(n, c0 + 2 * w);
                double k = 0, se = 0, sa = 0, sb = 0, ee = 0, ea = 0, eb = 0;
                for (int r = r0; r < r1; r += 2) for (int c = c0; c < c1; c += 2) {
                    int i = r * n + c;
                    if (!(Float.isFinite(e[i]) && Float.isFinite(a[i]) && Float.isFinite(b[i]))) continue;
                    k++; se += e[i]; sa += a[i]; sb += b[i]; ee += (double) e[i] * e[i]; ea += (double) e[i] * a[i]; eb += (double) e[i] * b[i];
                }
                if (k < 30) continue;
                double var = ee / k - se / k * se / k, wt = var / (var + 80 * 80);
                if (var < 1) continue;
                double st = -(ea / k - se / k * sa / k) / var, sd = -(eb / k - se / k * sb / k) / var;
                t[q] = (float) (t0 + wt * (Math.max(-0.003, Math.min(0.0098, st)) - t0));
                d[q] = (float) (d0 + wt * (Math.max(-0.002, Math.min(0.009, sd)) - d0));
            }
        }
        float at(float[] f, double x, double z) {
            double s = g.n() * g.dx() / B;
            return bilinear(f, B, (x - g.x0()) / s - 0.5, (z - g.z0()) / s - 0.5);
        }
    }

    private static float bilinear(float[] f, int n, double fx, double fz) {
        int c = Math.max(0, Math.min(n - 2, (int) Math.floor(fx))), r = Math.max(0, Math.min(n - 2, (int) Math.floor(fz)));
        float ax = (float) clamp(fx - c), az = (float) clamp(fz - r);
        return (1 - az) * ((1 - ax) * f[r * n + c] + ax * f[r * n + c + 1]) + az * ((1 - ax) * f[(r + 1) * n + c] + ax * f[(r + 1) * n + c + 1]);
    }

    /**
     * How far cold air has collected (0..1) on a coarse map of the domain. Fills over hours on clear calm nights; sun
     * and wind clear it out faster. It remembers, so a passing cloud or a gust does not make the hollow jump.
     */
    static final class Pool {
        private static final int B = 24;
        final double x0, z0, s, time, hour; final float[] v = new float[B * B];
        Pool(WeatherState.Snapshot snap, Pool old, float night, double dark, double hour) {
            this.hour = hour;
            WeatherState.Grid o = snap.outer() != null ? snap.outer() : snap.inner();
            x0 = o.x0(); z0 = o.z0(); s = o.n() * o.dx() / B; time = snap.modelSeconds();
            double dt = old == null ? -1 : (time - old.time) / 3600;
            double skip = old == null ? 0 : Math.abs(((hour - old.hour - dt) % 24 + 36) % 24 - 12);
            boolean fresh = dt < 0 || dt > 3 || skip > 0.75;
            for (int i = 0; i < B * B; i++) {
                double x = x0 + (i % B + 0.5) * s, z = z0 + (i / B + 0.5) * s;
                WeatherState.Grid g = snap.at(x, z); if (g == null) g = o;
                double u = g.sample("wx", x, z), w = g.sample("wz", x, z), c = g.sample("cover", x, z);
                double sp = Math.hypot(u, w); if (!(sp < 200)) sp = 5; if (!(c >= 0)) c = 0.5;
                double target = night * calm(sp) * (1 - 0.85 * clamp(c));
                if (fresh) { v[i] = (float) (target * (1 - Math.exp(-Math.max(0.5, dark) / 2.5))); continue; }
                float b = old.at(x, z);
                v[i] = (float) (target + (b - target) * Math.exp(-dt / (target > b ? 2.5 : 0.8)));
            }
        }
        float at(double x, double z) { return bilinear(v, B, (x - x0) / s - 0.5, (z - z0) / s - 0.5); }
    }

    /** Stirring by the wind: 0.6 at 3 m/s, 0.2 at 5, gone at 7. */
    static double calm(double v) { return Math.exp(-(v / 4.0) * (v / 4.0)); }

    static double es(double t) { return Math.exp(17.625 * t / (243.04 + t)); }

    /** Fraction falling as snow by the wet-bulb-like temperature, half at +0.8 C. */
    private static double snowy(double t, double td) { return 1 / (1 + Math.exp(2.2 * (t - 0.35 * Math.max(0, t - td) - 0.8))); }

    public float pool(double x, double z) { return pool.at(x, z); }
    public float lapse(WeatherState.Grid g, double x, double z) { Lapse l = in != null && in.g.id() == g.id() ? in : out; return l == null ? 0.0065f : l.at(l.t, x, z); }

    public void apply(MicroTile tile, WeatherState.Grid g, double x, double z, float canopy, boolean shelter, Local o) {
        float[] f = POINT.get();
        tile.read(x, z, f);
        float h = f[H], el = o.elev, wood = canopy == canopy ? canopy : f[CANOPY];
        if (!(h == h) || !(o.t == o.t)) return;
        double dz = el == el ? Math.max(-1500, Math.min(1500, h - el)) : 0, v = Math.hypot(o.wx, o.wz);
        if (!(v < 200)) v = 0;
        double clear = 1 - 0.9 * clamp(o.cover == o.cover ? o.cover : 0.5), nc = night * clear * calm(v), pl = pool.at(x, z);
        Lapse lp = in != null && in.g.id() == g.id() ? in : out;
        float t0 = o.t, td0 = o.td;

        // height above the model's own ground
        o.dAlt = (float) (-(lp == null ? 0.0065 : lp.at(lp.t, x, z)) * dz);
        // cold air in hollows and basins, and the milder slopes and tops above it
        o.dPool = (float) (-f[POOL] * pl);
        // sun: the slope against level ground, and the shadow of the hills around
        double lit = 0, flat = direct * Math.max(0, sinH);
        if (sinH > 0) {
            double hz = tile.horizon(true, x, z, sunE, sunS), a = Math.toDegrees(Math.asin(Math.min(1, sinH)));
            lit = smooth(hz - 1.0, hz + 1.0, a);
            if (hz <= 0.25) lit = 1;
            double cosH = Math.sqrt(Math.max(0, 1 - sinH * sinH)), l = Math.sqrt(1 + f[GX] * f[GX] + f[GZ] * f[GZ]);
            double on = direct * lit * Math.max(0, (sinH - cosH * (sunE * f[GX] + sunS * f[GZ])) / l);
            o.dSun = (float) (6.0 * (on - flat) / 1000 * clear / (1 + v / 8));
        }
        // walls around: less sky to cool to at night, trapped heat in the sun
        double shut = 1 - f[SVF];
        o.dSky = (float) (2.5 * shut * nc + 3.0 * shut * lit * Math.min(1, flat / 700) * clear);
        // water: cool by day, mild at night; frozen over it is just ground
        double day = Math.min(1, flat / 700), liquid = smooth(-6, 0, t0), w = f[WATER] * liquid;
        o.dWater = (float) (w * clear * (2.5 * night - 3.0 * day));
        // under trees: up to 4 K cooler at midday, 1 K milder at night
        o.dWood = (float) (wood * clear * (1.1 * night - 4.1 * day));
        float loc = Math.max(-20, Math.min(8, o.dPool + o.dSun + o.dSky + o.dWater + o.dWood));
        float t = t0 + o.dAlt + loc;

        if (td0 == td0) {
            double td = td0 - (lp == null ? 0.0035 : lp.at(lp.d, x, z)) * dz
                    + 0.55 * Math.min(0, o.dPool)
                    + 1.5 * w + 0.8 * wood * day + 1.0 * shut * Math.max(0, 1 - lit) * day * clear;
            if (td > t) td = Math.max(t, Math.min(td, td0 <= t0 ? t : td));
            o.td = (float) td;
            if (o.rh == o.rh) o.rh = (float) Math.max(1, Math.min(100, o.rh * es(o.td) / es(td0) * es(t0) / es(t)));
        }
        o.t = t; o.h = h; o.svf = f[SVF];
        if (o.tsk == o.tsk) o.tsk += o.dAlt + 1.3f * loc;

        wind(tile, x, z, f, v, pl, day * clear, wood, shelter, o);
        fall(dz, t0, td0, o);
    }

    private void wind(MicroTile tile, double x, double z, float[] f, double v, double pl, double sun, float wood, boolean shelter, Local o) {
        if (!(o.wx == o.wx) || !(o.wz == o.wz)) return;
        double ux = o.wx, uz = o.wz;
        // a canyon turns the wind along itself
        double q = Math.hypot(f[AX], f[AZ]), k = 1;
        if (shelter && v > 0.1) {
            double[] u = {ux, uz};
            k = tile.factor(f, x, z, wood, u);
            double left = Math.hypot(u[0], u[1]), kn = MicroTile.cap(k * left / v / tile.windMean(x, z, ux, uz));   // share of the area's mean
            k = kn; if (q > 0.02) o.canyon = (float) q;
            if (left > 1e-6) { ux = u[0] / left * v * k; uz = u[1] / left * v * k; }
        } else if (q > 0.02 && v > 0.1) {
            double a = 0.5 * Math.atan2(f[AZ], f[AX]), cx = Math.cos(a), cz = Math.sin(a), al = ux * cx + uz * cz, ac = -ux * cz + uz * cx;
            al *= 1 + 0.2 * q; ac *= 1 - 0.75 * q;
            ux = al * cx - ac * cz; uz = al * cz + ac * cx;
            o.canyon = (float) q;
        }
        o.factor = (float) k;
        // the slope's own wind: cold air running down at night, warm air up by day; only when little else blows
        double sl = Math.hypot(f[GX], f[GZ]);
        if (sl > 0.01) {
            double run = 1 - 0.7 * clamp(f[REL] / 50);
            double st = Math.exp(-(v / 5) * (v / 5)), a = (1.5 * sun * Math.min(1, sl / 0.3) - 2.8 * pl * Math.min(1, sl / 0.25) * run) * st;
            ux += a * f[GX] / sl; uz += a * f[GZ] / sl;
            o.slopeWind = (float) a;
        }
        o.wx = (float) ux; o.wz = (float) uz;
        if (o.gust == o.gust) {
            // gusts lose less behind a hill than the mean wind does
            o.gust = (float) Math.max(Math.hypot(ux, uz), o.gust * (k >= 1 ? k : Math.pow(k, 0.75)));
        }
    }

    /** More on the heights, and rain turns to snow where this ground is colder than the model's. */
    private static void fall(double dz, float t0, float td0, Local o) {
        double r = Math.max(0, o.rain == o.rain ? o.rain : 0), s = Math.max(0, o.snow == o.snow ? o.snow : 0), p = r + s;
        if (p <= 0) return;
        double c = Math.max(-0.4, Math.min(0.4, 0.3 * dz / 1000)), sf = s / p;
        double m = p * (1 + c) / (1 - c);
        if (td0 == td0) sf = clamp(sf + snowy(o.t, o.td) - snowy(t0, td0));
        o.snow = (float) (m * sf); o.rain = (float) (m * (1 - sf));
    }

    /**
     * How much of the model's snow cover lies on this ground. Only slow things count (height, wind-swept tops, filled
     * hollows, the season's sun on the slope), so it does not come and go with the hour.
     */
    static float cover(MicroTile tile, double x, double z, double el, double lat) {
        float[] f = POINT.get();
        tile.read(x, z, f);
        double dz = el == el ? f[H] - el : 0, sl = Math.hypot(f[GX], f[GZ]);
        double m = Math.exp(Math.max(-400, Math.min(400, dz)) / 700);
        m *= f[REL] > 0 ? 1 - 0.5 * Math.min(1, f[REL] / 60) : 1 + 0.4 * Math.min(1, -f[REL] / 60);
        m *= 1 + Math.max(-0.45, Math.min(0.3, (lat >= 0 ? 0.6 : -0.6) * f[GZ]));
        m *= 1 - 0.8 * smooth(1.0, 2.0, sl);
        return (float) Math.max(0.25, Math.min(2, m));
    }
}
