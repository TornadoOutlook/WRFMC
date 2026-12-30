package dev.mcweather.station;

/**
 * The feels-like temperature of weather reports: wind chill in the cold (JAG/TI 2001), heat index in the heat
 * (Rothfusz, US National Weather Service), the air temperature in between. Both fade in, else the curve jumps by some
 * degrees where a report switches over.
 */
public final class FeelsLike {
    private FeelsLike() {}

    /**
     * t: air (°C), rh: humidity (%), wind: 10 m wind (m/s). NaN without a temperature; a missing humidity or wind
     * counts as none.
     */
    public static float of(float t, float rh, float wind) {
        if (!Float.isFinite(t)) return Float.NaN;
        double f = t, v = Float.isFinite(wind) ? wind * 3.6 : 0;
        if (t < 16 && v > 4.8) f += ramp((16 - t) / 6) * ramp((v - 4.8) / 3) * Math.min(0, chill(t, v) - t);
        if (t > 21 && Float.isFinite(rh)) f += ramp((t - 21) / 6) * (heat(t, Math.max(0, Math.min(100, rh))) - t);
        return (float) f;
    }

    static double chill(double t, double kmh) { double p = Math.pow(kmh, 0.16); return 13.12 + 0.6215 * t - 11.37 * p + 0.3965 * t * p; }

    static double heat(double c, double rh) {
        double t = c * 1.8 + 32, h = 0.5 * (t + 61 + (t - 68) * 1.2 + rh * 0.094); h = 0.5 * (h + t);
        double m = ramp((h - 79) / 4), s = h;
        if (m > 0) {
            h = -42.379 + 2.04901523 * t + 10.14333127 * rh - 0.22475541 * t * rh - 6.83783e-3 * t * t - 5.481717e-2 * rh * rh
                    + 1.22874e-3 * t * t * rh + 8.5282e-4 * t * rh * rh - 1.99e-6 * t * t * rh * rh;
            if (rh < 13 && t < 112) h -= (13 - rh) / 4 * Math.sqrt(Math.max(0, 17 - Math.abs(t - 95)) / 17);
            else if (rh > 85 && t < 87) h += (rh - 85) / 10 * (87 - t) / 5;
            h = s + m * (h - s);
        }
        return (h - 32) / 1.8;
    }

    private static double ramp(double x) { return Math.max(0, Math.min(1, x)); }
}
