package dev.mcweather.client;

import dev.mcweather.link.WeatherState;

/** How much falling rain and snow really stands in the way of the view around the camera. */
final class RainHaze {
    private RainHaze() {}
    /**
     * Rain and snow (mm/h of water): what falls evenly all round for the same haze, and what falls at the camera
     * itself.
     */
    record Air(float rain, float snow) {}
    private static final double[] KM = {0, 0.3, 0.7, 1.3, 2.1, 3.2};

    /** Mean over eight sight lines of some 3 km. */
    static Air around(WeatherState.Snapshot s, double x, double z, double metresPerBlock, float rain, float snow) {
        double er = Math.pow(Math.max(0, rain), 0.63), es = Math.pow(Math.max(0, snow), 0.7); int n = 1;
        for (int k = 1; k < KM.length; k++) for (int a = 0; a < 8; a++) {
            double w = a * Math.PI / 4 + 0.4 * k, r = KM[k] * 1000 / metresPerBlock, px = x + r * Math.cos(w), pz = z + r * Math.sin(w);
            WeatherState.Grid g = s.at(px, pz); if (g == null) continue;
            float q = VolClouds.drawn(s, px, pz); n++;
            er += Math.pow(q * Math.max(0, ClientWeather.nz(g.sample("rain", px, pz))), 0.63); es += Math.pow(q * Math.max(0, ClientWeather.nz(g.sample("snow", px, pz))), 0.7);
        }
        return new Air((float) Math.pow(er / n, 1 / 0.63), (float) Math.pow(es / n, 1 / 0.7));
    }

    /**
     * 0.2-1: the clouds' haze is drawn thicker than the air is, for the murk of a downpour (clouds_vol.fsh); light
     * rain does without: 0.2 to 0.7 mm/h, all from 10.
     */
    static float murk(float rate) {
        float t = ClientWeather.clamp((float) (Math.log(Math.max(rate, 0.01f) / 0.7) / Math.log(10 / 0.7)));
        return 0.2f + 0.8f * t * t * (3 - 2 * t);
    }
}
