package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import java.util.ArrayList;
import java.util.List;

/**
 * Koeppen-Geiger climate zones on the maps: numbers 1-30, letters and colours of Beck et al. 2018; 0 is sea. Worked
 * out by the sidecar (koppen.py).
 */
final class Koppen {
    private Koppen() {}
    static final int SEA = 0xFF6E8CA5;
    static final String[] CODE = {"", "Af", "Am", "Aw", "BWh", "BWk", "BSh", "BSk", "Csa", "Csb", "Csc", "Cwa", "Cwb", "Cwc", "Cfa", "Cfb", "Cfc",
            "Dsa", "Dsb", "Dsc", "Dsd", "Dwa", "Dwb", "Dwc", "Dwd", "Dfa", "Dfb", "Dfc", "Dfd", "ET", "EF"};
    static final String[] NAME = {"sea", "tropical rainforest", "tropical monsoon", "tropical savanna", "hot desert", "cold desert", "hot steppe", "cold steppe",
            "dry hot summer", "dry warm summer", "dry cold summer", "temperate, dry winter, hot summer", "temperate, dry winter, warm summer", "temperate, dry winter, cold summer",
            "humid, hot summer", "humid, warm summer", "humid, cold summer", "cold, dry hot summer", "cold, dry warm summer", "cold, dry short summer", "cold, dry summer, severe winter",
            "cold, dry winter, hot summer", "cold, dry winter, warm summer", "cold, dry winter, short summer", "cold, dry severe winter", "cold, humid, hot summer", "cold, humid, warm summer",
            "boreal, short summer", "boreal, severe winter", "tundra", "ice cap"};
    private static final int[] COL = {SEA, 0xFF0000FF, 0xFF0078FF, 0xFF46AAFA, 0xFFFF0000, 0xFFFF9696, 0xFFF5A500, 0xFFFFDC64, 0xFFFFFF00, 0xFFC8C800, 0xFF969600,
            0xFF96FF96, 0xFF64C864, 0xFF329632, 0xFFC8FF50, 0xFF64FF50, 0xFF32C800, 0xFFFF00FF, 0xFFC800C8, 0xFF963296, 0xFF966496, 0xFFAAAFFF, 0xFF5A78DC, 0xFF4B50B4,
            0xFF320087, 0xFF00FFFF, 0xFF37C8FF, 0xFF007D7D, 0xFF00465F, 0xFFB2B2B2, 0xFF666666};

    static boolean is(WeatherMapScreen.Layer l) { return l == WeatherMapScreen.Layer.KOPPEN || l == WeatherMapScreen.Layer.S_KOPPEN; }
    static int colour(float v) { int i = (int) v; return Float.isNaN(v) || i < 0 || i >= COL.length ? 0xFF101014 : COL[i]; }
    static String text(float v) { int i = (int) v; return Float.isNaN(v) || i < 0 || i >= COL.length ? "–" : i == 0 ? "sea" : CODE[i] + " (" + NAME[i] + ")"; }

    /**
     * The zone that has the most weight among the four cells around: numbers cannot be blended, and single cells
     * would be large squares on the wide maps.
     */
    static float at(WeatherState.Grid g, double x, double z) {
        float[] f = g == null ? null : g.fields().get("koppen");
        if (f == null || !g.contains(x, z)) return Float.NaN;
        int n = g.n(); double a = Math.max(0, Math.min(n - 1, (x - g.x0()) / g.dx() - 0.5)), b = Math.max(0, Math.min(n - 1, (z - g.z0()) / g.dx() - 0.5));
        int i = Math.min(n - 2, (int) a), j = Math.min(n - 2, (int) b); double u = a - i, v = b - j; int best = 0; double most = -1;
        float land = g.fields().containsKey("land") ? g.sample("land", x, z) : Float.NaN;
        if (land <= 0) return 0;
        for (int q = 0; q < 4; q++) {
            int c = (int) f[(j + (q >> 1)) * n + i + (q & 1)]; double w = 0;
            if (c == 0 && land > 0) continue;
            for (int r = 0; r < 4; r++) if ((int) f[(j + (r >> 1)) * n + i + (r & 1)] == c) w += ((r & 1) == 1 ? u : 1 - u) * ((r >> 1) == 1 ? v : 1 - v);
            if (w > most) { most = w; best = c; }
        }
        return best;
    }

    /** The local map's zones: on the domain's own ground, sent once with it. */
    static float here(double x, double z) { return at(WeatherState.terrain, x, z); }
    static boolean local() { WeatherState.Grid g = WeatherState.terrain; return g != null && g.fields().containsKey("koppen"); }

    /** Zones on the map (without the sea), for the legend. */
    static List<Integer> present(WeatherMapScreen.Layer l, WeatherState.Grid syn) {
        WeatherState.Grid g = l == WeatherMapScreen.Layer.KOPPEN ? WeatherState.terrain : syn; float[] f = g == null ? null : g.fields().get("koppen");
        List<Integer> o = new ArrayList<>(); if (f == null) return o;
        int[] c = new int[COL.length]; for (float v : f) { int i = (int) v; if (i >= 0 && i < c.length) c[i]++; }
        for (int i = 1; i < c.length; i++) if (c[i] * 2000L > f.length) o.add(i);
        return o;
    }
}
