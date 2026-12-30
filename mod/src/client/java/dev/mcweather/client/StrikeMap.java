package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Exported lightning map: all flashes of the last model hour over the whole model domain, coloured by age like the
 * Lightning tab, over a dimmed radar.
 */
final class StrikeMap {
    private StrikeMap() {}

    static final double WINDOW_S = 3600, GAP_S = 1800;
    private static final int CAP = 60000;
    /** One flash: blocks, kA (signed for ground strikes), model seconds. */
    record Hit(boolean cloud, double x, double z, float kA, double t) {}

    private static final double[] AGE_MIN = {1, 5, 10, 20, 40, 60};
    private static final int[] AGE_COL = {0xFFFFFF, 0xFFF040, 0xFFA020, 0xFF3020, 0xC02090, 0x7088B0};
    private static final String[] AGE_LBL = {"< 1", "1–5", "5–10", "10–20", "20–40", "40–60"};

    private static final Deque<Hit> ALL = new ArrayDeque<>();
    private static final SplittableRandom RNG = new SplittableRandom();
    private static WeatherState.Snapshot seen;
    private static int glows;
    private static double camX, camZ;

    static void logged(StrikeLog.Strike k) {
        boolean ic = k.kind() == StrikeLog.Kind.IC;
        ALL.addLast(new Hit(ic, k.x(), k.z(), k.kA(), k.modelS()));
        if (ic && Math.hypot(k.x() - camX, k.z() - camZ) >= ClientLightning.FAR_M / WorldScale.h) glows++;
    }

    static void moved(double by) {
        if (by < 0 || by >= WINDOW_S) { ALL.clear(); glows = 0; return; }
        List<Hit> old = new ArrayList<>(ALL); ALL.clear();
        for (Hit h : old) ALL.addLast(new Hit(h.cloud, h.x, h.z, h.kA, h.t - by));
    }

    /** Client thread, every tick: draws the flashes the game does not make up itself for each new model frame. */
    static void tick(WeatherState.Snapshot s, double pX, double pZ, double speed) {
        camX = pX; camZ = pZ;
        if (s == null) { seen = null; ALL.clear(); glows = 0; return; }
        if (s == seen) return;
        double dt = seen == null ? 0 : s.modelSeconds() - seen.modelSeconds();
        if (dt < 0 || dt > GAP_S) { ALL.clear(); glows = 0; dt = 0; }
        seen = s;
        double t = s.modelSeconds();
        while (!ALL.isEmpty() && ALL.peekFirst().t < t - WINDOW_S) ALL.removeFirst();
        if (dt > 0) { draw(s, s.outer(), s.inner(), pX, pZ, speed, dt); draw(s, s.inner(), null, pX, pZ, speed, dt); }
        while (ALL.size() > CAP) ALL.removeFirst();
    }

    private static void draw(WeatherState.Snapshot s, WeatherState.Grid g, WeatherState.Grid finer, double pX, double pZ, double speed, double dt) {
        float[] f = g == null ? null : g.fields().get("ltg");
        if (f == null) return;
        double km = g.dx() * WorldScale.h / 1000, per = ClientLightning.RATE * km * km * dt / 60;
        double near = ClientLightning.FAR_M / WorldScale.h, see = ClientLightning.SEE_M / WorldScale.h;
        for (int r = 0; r < g.n(); r++) for (int c = 0; c < g.n(); c++) {
            float l = f[r * g.n() + c];
            if (!(l > 0)) continue;
            double x = g.x0() + (c + 0.5) * g.dx(), z = g.z0() + (r + 0.5) * g.dx();
            if (finer != null && finer.contains(x, z)) continue;
            double lam = l * per;
            // near the player the game draws them; only what its tick rate cannot keep up with at high speed is
            // missing
            double away = Math.hypot(x - pX, z - pZ);
            if (away < near) lam *= 1 - ClientLightning.shown(l, speed);
            for (double left = lam - expo(); left > 0; left -= expo()) {
                boolean ic = RNG.nextDouble() < ClientLightning.IC_FRACTION;
                if (ic && glows > 0 && away >= near && away < see) { glows--; continue; }
                boolean pos = RNG.nextDouble() < StrikeLog.POS_SHARE;
                ALL.addLast(new Hit(ic, x + (RNG.nextDouble() - 0.5) * g.dx(), z + (RNG.nextDouble() - 0.5) * g.dx(),
                        ic ? StrikeLog.cloudKA(RNG.nextGaussian()) : StrikeLog.groundKA(pos, RNG.nextGaussian()), s.modelSeconds() - RNG.nextDouble() * dt));
            }
        }
    }
    private static double expo() { return -Math.log(1 - RNG.nextDouble()); }

    /** Client thread: all flashes of the last model hour. */
    static List<Hit> recent() { return new ArrayList<>(ALL); }

    /** Dimmed radar over the shape of the land (light from the north-west). */
    static int[] ground(WeatherState.Snapshot s, double x0, double z0, double span, int res) {
        int[] o = new int[res * res];
        double px = span / res, e = 2 * px;
        for (int r = 0; r < res; r++) for (int c = 0; c < res; c++) {
            double x = x0 + (c + 0.5) * px, z = z0 + (r + 0.5) * px;
            WeatherState.Grid g = s.at(x, z);
            if (g == null) { o[r * res + c] = 0xFF101014; continue; }
            float h = g.sample("elev", x, z), a = g.sample("elev", x - e, z - e), b = g.sample("elev", x + e, z + e);
            // slope as metres of height per map pixel at the usual 134 km domain
            double sh = h == h ? Math.max(0.55, Math.min(1.5, 1 - (b - a) / (4 * px * WorldScale.h) * 3.1)) : 1;
            int bg = h <= 0.5f ? 0xFF121E32 : 0xFF000000 | (int) (34 * sh) << 16 | (int) (41 * sh) << 8 | (int) (51 * sh);
            float d = g.sample("dbz", x, z);
            if (d >= 5f) {
                int k = WeatherMapScreen.colour(WeatherMapScreen.Layer.RADAR, d), R = k >> 16 & 255, G = k >> 8 & 255, B = k & 255;
                double m = (R + G + B) / 3.0 * 0.35;
                bg = WeatherMapScreen.over(0xBF000000 | (int) (m + R * 0.25) << 16 | (int) (m + G * 0.25) << 8 | (int) (m + B * 0.25), bg);
            }
            o[r * res + c] = bg;
        }
        return o;
    }

    static void hits(Graphics2D g, List<Hit> hits, double now, double x0, double z0, double px, int top, int res) {
        List<Hit> o = new ArrayList<>(hits);
        o.sort(java.util.Comparator.comparing(Hit::cloud).reversed().thenComparingDouble(Hit::t));
        double k = Math.max(0.4, Math.min(1, Math.sqrt(1200.0 / Math.max(1, o.size()))));
        for (Hit h : o) {
            double x = (h.x - x0) * px, y = (h.z - z0) * px;
            if (x < 0 || y < 0 || x >= res || y >= res) continue;
            double m = Math.max(0, now - h.t) / 60;
            int i = 0; while (i < AGE_MIN.length - 1 && m >= AGE_MIN[i]) i++;
            symbol(g, h.cloud, x, top + y, h.kA, AGE_COL[i], k);
        }
    }

    /**
     * Ground strike: a plus with a dark rim, in a box when positive; in the cloud: a hollow diamond, a dot when
     * small. Grows with the current.
     */
    private static void symbol(Graphics2D g, boolean cloud, double x, double y, float kA, int col, double k) {
        double r = (2 + Math.min(3.0, Math.abs(kA) / 40.0)) * k;
        if (cloud && k < 0.7) {
            g.setColor(new Color(col));
            g.fill(new Rectangle2D.Double(x - r * 0.7, y - r * 0.7, r * 1.4, r * 1.4));
            return;
        }
        for (int pass = 0; pass < 2; pass++) {
            double q = pass == 0 ? r + 1 : r;
            g.setColor(pass == 0 ? Color.BLACK : new Color(col));
            if (cloud) {
                var p = new java.awt.geom.Path2D.Double();
                p.moveTo(x - r - 1, y); p.lineTo(x, y - r - 1); p.lineTo(x + r + 1, y); p.lineTo(x, y + r + 1); p.closePath();
                g.setStroke(new BasicStroke(pass == 0 ? 3f : 1.2f));
                g.draw(p);
                continue;
            }
            g.setStroke(new BasicStroke(pass == 0 ? 3f : 1.3f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
            g.draw(new Line2D.Double(x - q, y, x + q, y)); g.draw(new Line2D.Double(x, y - q, x, y + q));
            if (kA > 0) {
                g.setStroke(new BasicStroke(pass == 0 ? 2.6f : 1.2f));
                g.draw(new Rectangle2D.Double(x - r - 2, y - r - 2, 2 * r + 4, 2 * r + 4));
            }
        }
    }

    static String counts(List<Hit> hits) {
        int pos = 0, neg = 0; for (Hit h : hits) if (!h.cloud) { if (h.kA > 0) pos++; else neg++; }
        return hits.isEmpty() ? "none" : "ground " + neg + " negative, " + pos + " positive; cloud to cloud " + (hits.size() - pos - neg);
    }

    static void legend(Graphics2D g, int x, int y, boolean text) {
        for (int i = 0; i < AGE_COL.length; i++) {
            g.setColor(new Color(AGE_COL[i])); g.fillRect(x + 2, y + 19 + i * 20, 12, 10);
        }
        symbol(g, false, x + 8, y + 164, -30, 0xFFFFFF, 1); symbol(g, false, x + 8, y + 188, 60, 0xFFFFFF, 1); symbol(g, true, x + 8, y + 212, 30, 0xFFFFFF, 1);
        if (!text) return;
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        g.setColor(Color.WHITE);
        g.drawString("Age (min)", x, y + 6);
        for (int i = 0; i < AGE_LBL.length; i++) g.drawString(AGE_LBL[i], x + 21, y + 28 + i * 20);
        g.drawString("ground −", x + 21, y + 168); g.drawString("ground +", x + 21, y + 192);
        g.drawString("cloud to", x + 21, y + 211); g.drawString("cloud", x + 21, y + 225);
        g.setColor(new Color(0xAAAAAA));
        g.drawString("bigger =", x, y + 252); g.drawString("stronger", x, y + 267);
    }
}
