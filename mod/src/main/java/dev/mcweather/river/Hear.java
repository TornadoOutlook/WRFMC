package dev.mcweather.river;

/**
 * How loud running water is at a place, from the water itself: what a flow loses to friction and foam goes with the
 * cube of its speed. No Minecraft classes.
 */
public final class Hear {
    private Hear() {}

    /**
     * stream, torrent, rumble: 0..1; where each comes from: a vector in blocks east / south, shorter than 1 when it
     * is all around.
     */
    public record Sound(float stream, float torrent, float rumble, float sx, float sz, float tx, float tz, float rx, float rz) {}
    public static final Sound NONE = new Sound(0, 0, 0, 0, 0, 0, 0, 0, 0);
    static final int REACH = 320;                                    // blocks

    /**
     * n cells a side of B blocks from (x0, z0); y of the surface per cell comes from top (eighths of a block, per
     * block, NO: dry).
     */
    static Sound at(double x, double y, double z, int x0, int z0, int n, int B, float[] deep, float[] vx, float[] vz, short[] top, short NO) {
        double[] s = new double[3], ax = new double[3], az = new double[3];
        int c0 = (int) Math.floor((x - x0) / B), r0 = (int) Math.floor((z - z0) / B), near = 24 / B, far = REACH / B, step = 4;
        for (int pass = 0; pass < 2; pass++) {                       // every cell close by, one in sixteen further out
            int st = pass == 0 ? 1 : step, R = pass == 0 ? near : far; double area = (double) B * B * st * st;
            for (int r = Math.max(0, r0 - R); r <= Math.min(n - 1, r0 + R); r += st) for (int c = Math.max(0, c0 - R); c <= Math.min(n - 1, c0 + R); c += st) {
                if (pass == 1 && Math.abs(r - r0) <= near && Math.abs(c - c0) <= near) continue;
                int i = r * n + c; float d = deep[i]; if (d < 0.03f) continue;
                double v = Math.hypot(vx[i], vz[i]); if (v < 0.35) continue;
                short t = top[r * B * n * B + c * B]; double dx = x0 + (c + 0.5) * B - x, dz = z0 + (r + 0.5) * B - z, dy = t == NO ? 0 : t / 8.0 - y, q = dx * dx + dy * dy + dz * dz, e = Math.sqrt(q), v3 = v * v * v;
                for (int k = 0; k < 3; k++) {
                    double p = k == 0 ? Math.min(v, 2) * Math.min(v, 2) / (q + 6) * Math.exp(-e / 14) : k == 1 ? v3 * Math.min(1, d * 4) / (q + 30) * Math.exp(-e / 70) : v3 * Math.min(3, d) / (q + 400) * Math.exp(-e / 160);
                    p *= area; s[k] += p; ax[k] += p * dx / (e + 4); az[k] += p * dz / (e + 4);
                }
            }
        }
        float[] o = new float[9];
        for (int k = 0; k < 3; k++) { o[k] = (float) Math.max(0, Math.min(1, (10 * Math.log10(s[k] + 1e-9) - FROM[k]) / SPAN[k])); if (s[k] > 1e-9) { o[3 + 2 * k] = (float) (ax[k] / s[k]); o[4 + 2 * k] = (float) (az[k] / s[k]); } }
        return new Sound(o[0], o[1], o[2], o[3], o[4], o[5], o[6], o[7], o[8]);
    }
    /** Level (dB) from which each is heard, and how much more makes it full. */
    static final double[] FROM = {-8, 0, 0}, SPAN = {20, 27, 27};
}
