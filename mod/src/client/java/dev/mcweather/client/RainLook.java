package dev.mcweather.client;

import org.joml.Matrix4f;

import java.nio.ByteBuffer;

/**
 * What the rain of the moment looks like, as numbers for core/rain: how many drops, how big, how fast, how long they
 * smear.
 */
public record RainLook(float fall, float size, float opacity, float exposure, float curtain, float veil, float spray,
                       int near, int mid, int far, int veils, int splashes, int sprays, int drips, float drip, float through) {
    /** Upper ends of the layers' quad numbers. */
    public int quads() { return near + mid + far + veils + splashes + sprays + drips; }

    static final double[] BOX = {10, 28, 64, 96, 24, 56};
    static final int BYTES = 64 + 6 * 16 + 2 * 16 + 16 + 24 * 16;

    private static float ss(float a, float b, float x) {
        float t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    /**
     * rain mm/h, wind m/s at the player, gust 0-1, amount 0-1 (fades, particle setting), drip 0-1: how much the
     * leaves drip.
     */
    public static RainLook of(float rain, float wind, float gust, float amount, float drip) {
        float r = Math.max(rain, 0.02f);
        // median drop of a Marshall-Palmer spectrum (mm) and its terminal speed (Atlas); drizzle falls at 2-4 m/s
        float d0 = 0.9f * (float) Math.pow(Math.max(r, 0.05f), 0.21);
        float vt = Math.max(2.6f, Math.min(9.3f, 9.65f - 10.3f * (float) Math.exp(-0.84f * d0)));
        // drops in the air: many more in heavy rain (N ~ R^0.6 for those big enough to see)
        float n = Math.min(1.3f, (float) Math.pow(r / 40f, 0.5)) * amount;
        float gale = ss(9f, 26f, wind);
        float cur = Math.min(0.9f, 0.15f + 0.35f * ss(4f, 25f, r) + 0.5f * gale + 0.3f * gust * ss(5f, 15f, wind));
        return new RainLook(vt, 0.0022f + 0.00125f * d0, 0.44f + 0.36f * ss(3f, 45f, r), 1f / 52f, cur,
                Math.min(1.3f, 0.9f * ss(2f, 40f, r) + 0.6f * gale * ss(2f, 15f, r)) * amount,
                ss(8f, 24f, wind) * ss(4f, 25f, r) * amount,
                (int) (9000 * n), (int) (26000 * n), (int) (42000 * n), (int) (900 * ss(1.5f, 25f, r)),
                (int) (2600 * Math.min(1f, (float) Math.pow(r / 30f, 0.7)) * amount), (int) (320 * ss(8f, 24f, wind) * ss(4f, 25f, r)),
                drip > 0.02f ? 484 * 8 : 0, drip, 0.04f + 0.20f * ss(8f, 50f, r) + 0.15f * gale);
    }

    private static double mod(double a, double b) { return a - Math.floor(a / b) * b; }

    public ByteBuffer fill(ByteBuffer b, Matrix4f vp, double cx, double cy, double cz, float[] camVel, int height, float wx, float wz,
                           double dx, double dy, double dz, double time, float lr, float lg, float lb, float night) {
        int at = b.position();
        vp.get(at, b); b.position(at + 64);
        v(b, wx, fall, wz, exposure);
        v(b, camVel[0], camVel[1], camVel[2], 0.5f * height * (float) Math.sqrt(vp.m01() * vp.m01() + vp.m11() * vp.m11() + vp.m21() * vp.m21()));
        v(b, (float) mod(cx, 128), (float) mod(cz, 128), (float) cy, (float) mod(time, 512));
        v(b, size, opacity, curtain, 0f);
        v(b, lr, lg, lb, night);
        v(b, spray, veil, (float) mod(dx, 4096), (float) mod(dz, 4096));
        int c = near; b.putInt(c); c += mid; b.putInt(c); c += far; b.putInt(c); c += veils; b.putInt(c);
        c += splashes; b.putInt(c); c += sprays; b.putInt(c); c += drips; b.putInt(c).putInt(0);
        v(b, drip, through, 0f, 0f);
        for (double box : BOX)
            for (int s = 0; s < 4; s++)
                v(b, (float) mod(cx - dx, box), (float) mod(cy + dy * (0.76 + 0.16 * s), box), (float) mod(cz - dz, box), 0f);
        return b;
    }

    private static void v(ByteBuffer b, float x, float y, float z, float w) { b.putFloat(x).putFloat(y).putFloat(z).putFloat(w); }
}
