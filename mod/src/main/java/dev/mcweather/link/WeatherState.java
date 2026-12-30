package dev.mcweather.link;

import java.util.Map;

/**
 * Latest model output. In singleplayer the integrated server and the client share this JVM, so the client reads
 * {@link #latest} directly. (Dedicated servers would need a payload; not done yet.)
 */
public final class WeatherState {
    /** One domain's 2-D fields; row r is world z = z0 + (r + 0.5) * dx, column c is x = x0 + (c + 0.5) * dx. */
    public record Grid(int id, int n, double dx, double x0, double z0, Map<String, float[]> fields, Vol vol) {
        public boolean contains(double x, double z) {
            return x >= x0 && z >= z0 && x < x0 + n * dx && z < z0 + n * dx;
        }

        /** Bilinear sample; NaN when outside or when a neighbour is NaN (cloud base/top). */
        public float sample(String name, double x, double z) {
            float[] f = fields.get(name);
            if (f == null) return Float.NaN;
            double fx = (x - x0) / dx - 0.5, fz = (z - z0) / dx - 0.5;
            int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
            c = Math.max(0, Math.min(n - 2, c)); r = Math.max(0, Math.min(n - 2, r));
            double ax = fx - c, az = fz - r;                  // after the clamp, so the rim holds the last cell's value
            ax = Math.max(0, Math.min(1, ax)); az = Math.max(0, Math.min(1, az));
            float a = f[r * n + c], b = f[r * n + c + 1], cc = f[(r + 1) * n + c], d = f[(r + 1) * n + c + 1];
            return (float) ((1 - az) * ((1 - ax) * a + ax * b) + az * ((1 - ax) * cc + ax * d));
        }
    }

    /** Rows as in {@link Grid}. */
    public record Vol(int nv, double a, double c, double lwcMax, byte[] data) {}

    public record Snapshot(double modelSeconds, double seaY, double k, Grid outer, Grid inner, long receivedNanos) {
        /** Finest grid covering (x, z), or null. */
        public Grid at(double x, double z) {
            if (inner != null && inner.contains(x, z)) return inner;
            if (outer != null && outer.contains(x, z)) return outer;
            return null;
        }
    }

    public static volatile Snapshot latest;
    public static volatile Grid terrain;
    /** Set before terrain. */
    public record Biomes(byte[] at, String[] names) {}
    public static volatile Biomes terrainBiomes;
    /**
     * Outer synoptic model's sea-level pressure (hPa) on a wide grid around the player; null until the sidecar sends
     * it.
     */
    public static volatile Grid synoptic;
    /** The same for the whole synoptic world (8192 km). */
    public static volatile Grid world;
    /** Goes up when the model starts on another weather (restart, date, time, settings; not a moved domain). */
    public static volatile int weatherNo;
    public static volatile String status = "not connected";
    public static volatile String mode = "day1h";
    public static volatile double achieved = Double.NaN;
    /** Speed the sidecar is asked to run at (model s per real s); NaN until a TIME frame arrives. */
    public static volatile double targetSpeed = Double.NaN;
    /**
     * Model speed over the last ~3 s of wall time, from the model clock (the sidecar's "achieved" averages ~200
     * steps, minutes). NaN until two TIME frames arrived. lastTimeNanos/lastTicks: the newest frame, for stall decay.
     */
    public static volatile double rateNow = Double.NaN;
    public static volatile long lastTimeNanos;
    public static volatile String modelTime = "";
    /**
     * Profile pulled from the model at a map click: y in blocks, heightM above sea in m, p hPa, temp/dew C, wind m/s
     * (+x east, +z south), cloud (qc+qi) and precip (qr+qs+qg) g/kg. ok=false carries msg.
     */
    public record Probe(int id, double x, double z, boolean ok, String msg, int grid, double dxM, double groundY,
                        float[] y, float[] heightM, float[] p, float[] temp, float[] dew, float[] rh,
                        float[] wx, float[] wz, float[] cloud, float[] precip) {
        /** A point with only a status line (waiting, or an error). */
        public static Probe note(int id, double x, double z, String msg) {
            return new Probe(id, x, z, false, msg, 0, 0, 0, null, null, null, null, null, null, null, null, null, null);
        }
    }
    public static volatile Probe probe;
    public static volatile int probeWanted;

    /** Vertical profile above the player: y in blocks, t in C, wind in m/s (+x east, +z south). */
    public record Column(float[] y, float[] t, float[] wx, float[] wz) {
        /** Linear interpolation at block height y; NaN outside the profile. */
        public float at(float[] f, double yy) {
            if (yy < y[0]) return f[0];
            for (int k = 1; k < y.length; k++)
                if (yy <= y[k]) { double a = (yy - y[k - 1]) / (y[k] - y[k - 1]); return (float) (f[k - 1] + a * (f[k] - f[k - 1])); }
            return Float.NaN;
        }
    }
    public static volatile Column column;

    private WeatherState() {}
}
