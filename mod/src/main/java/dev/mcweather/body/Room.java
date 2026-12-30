package dev.mcweather.body;

/**
 * Air temperature and humidity of a closed space, as a pure heat and moisture balance (no Minecraft types; 1 block =
 * 1 m). Two nodes that store heat: the air with what stands in the room, and the inner wall layer. Gains: fires (40 %
 * into the walls), bodies, sun through glass, and a small lived-in warmth. Losses: through the walls by material, and
 * the air change through leaks and openings (De Gids and Phaff's single-sided formula: wind and warm-air buoyancy).
 */
public final class Room {
    private Room() {}

    /**
     * What encloses the air. vol m3; area m2 of wall; ua* W/K through the walls to outside, ground and other rooms;
     * mass J/K of the inner wall layer; hole m2 open to the sky and their height span m; fire W into the room; vapour
     * g/s from flames; water m2 of open water; glass m2 of walls; sunGlass m2 of glass under the open sky; bodies in
     * player sizes; buried share of the walls that is ground.
     */
    public record Shell(double vol, double area, double uaOut, double uaGround, double uaNext, double mass, double hole,
                        double holeH, double fire, double vapour, double water, double glass, double sunGlass,
                        double bodies, double buried) {
        /** The same with k of its opening. */
        Shell ajar(double k) { return k >= 1 || hole <= 0 ? this : new Shell(vol, area, uaOut, uaGround, uaNext, mass, hole * k, holeH, fire, vapour, water, glass, sunGlass, bodies, buried); }
    }
    /** t C, rh %, dew C, wall C, ach air changes per hour. */
    public record Air(double t, double rh, double dew, double wall, double ach, Now now) {}

    static final double GROUND = 15, FIRE_TOP = 26, HOME_TOP = 18;
    private static final double H = 5, RHO = 1.2, CP = 1005;            // W/m2K air to wall; kg/m3; J/kgK

    static double es(double t) { return 6.112 * Math.exp(17.62 * t / (243.12 + t)); }
    static double mix(double e) { return 0.622 * e / (1010 - e); }      // hPa -> kg/kg
    public static double dew(double x) {
        double e = Math.max(0.01, 1010 * x / (0.622 + x)), l = Math.log(e / 6.112);
        return 243.12 * l / (17.62 - l);
    }

    /** Fires at full below 20 C, off at FIRE_TOP: nobody stokes a stove in a hot room. */
    static double fireShare(double t) { return clamp((FIRE_TOP - t) / 6); }
    private static double home(Shell s, double t) {
        return Math.min(1500, 10 * s.vol) * (1 - clamp(s.buried * 1.5)) * clamp((HOME_TOP - t) / 4);
    }

    /** Air exchanged with outside (m3/s). */
    static double flow(Shell s, double t, double out, double wind) {
        double q = 0.3 * s.vol / 3600;
        if (s.hole > 0) q += 0.5 * s.hole * Math.sqrt(0.001 * wind * wind + 0.0035 * s.holeH * Math.abs(t - out) + 0.01);
        return q;
    }

    private static double wallTarget(Shell s, double t, double out) {
        double ha = H * s.area, sum = ha + s.uaOut + s.uaGround + s.uaNext;
        double w = (ha * t + s.uaOut * out + s.uaGround * GROUND + s.uaNext * (t + out) / 2) / sum;
        // the air can stay cold for long (a door open to a storm): the fires then do not heat the walls without end
        return Math.max(w, Math.min(FIRE_TOP + 2, w + 0.4 * s.fire * fireShare(t) / sum));
    }

    /** Air temperature in balance with a wall temperature (NaN: walls in balance too). */
    private static double airTemp(Shell s, double wall, double out, double wind, double sun) {
        double lo = Math.min(out, Math.min(GROUND, Double.isNaN(wall) ? out : wall)) - 1, hi = 60;
        for (int i = 0; i < 30; i++) {
            double t = (lo + hi) / 2, w = Double.isNaN(wall) ? wallTarget(s, t, out) : wall;
            double f = 0.6 * s.fire * fireShare(t) + home(s, t) + 100 * s.bodies * clamp((34 - t) / 10) + 250 * sun * s.sunGlass * clamp((45 - t) / 15)
                    + RHO * CP * flow(s, t, out, wind) * (out - t) + H * s.area * (w - t);
            if (f > 0) lo = t; else hi = t;
        }
        return (lo + hi) / 2;
    }

    public record Now(double t, double wall, double x, double fire, double vapour) {}

    /**
     * Heat stored in the air and in what stands in a room (furniture, cloth, the skin of things), in volumes of air:
     * bare air alone would follow a door within a minute or two. Moisture is held by the same things, less so.
     */
    private static final double CONTENTS = 5, DAMP = 2.5;
    /** s: a fresh fire takes a while to give its heat, hot iron, stones and embers go on giving it. */
    static final double KINDLE = 480, EMBERS = 900;

    private static double moist(Shell s, double t, double out, double rhOut, double q) {
        double xo = mix(es(out) * clamp(rhOut / 100)), ev = 25 / 3.6 * s.water / 1000;
        double x = (RHO * q * xo + s.vapour / 1000 * fireShare(t) + s.bodies * 0.05 / 3600 + ev * mix(es(t)))
                / (RHO * q + ev + 1e-9);
        double pane = t - (t - out) * 0.65;
        if (s.glass > 0 && pane < t) {
            double g = Math.min(0.9, s.glass * 0.003 / (q + s.glass * 0.003)), xp = mix(es(pane));
            if (x > xp) x += (xp - x) * g;
        }
        return Math.min(x, mix(es(t) * 0.95));
    }

    private static Air air(Shell s, Now n, double out, double wind) {
        double x = Math.min(n.x, mix(es(n.t)));
        return new Air(n.t, Math.max(1, Math.min(100, 100 * x / mix(es(n.t)))), Math.min(n.t, dew(x)), n.wall,
                3600 * flow(s, n.t, out, wind) / Math.max(1, s.vol), n);
    }

    public static Air settled(Shell s, double out, double rhOut, double wind, double sun) {
        double t = airTemp(s, Double.NaN, out, wind, sun);
        return air(s, new Now(t, wallTarget(s, t, out), moist(s, t, out, rhOut, flow(s, t, out, wind)), s.fire, s.vapour), out, wind);
    }

    static final double BRIEF = 10, LONG = 70;                              // s as the player lives them
    /** A day lasts 20 minutes: at the world's pace, going through a door let a storm in for minutes. */
    static double ajar(double age0, double age1, double dt) {
        double slow = dt <= 0 ? 1 : Math.min(1, Math.max(0, age1 - age0) / dt), k = 0;
        for (int i = 0; i < 8; i++) { double x = clamp((age0 + (age1 - age0) * (i + 0.5) / 8 - BRIEF) / (LONG - BRIEF)); k += x * x * (3 - 2 * x) / 8; }
        return slow + (1 - slow) * k;
    }

    /**
     * The air follows within minutes, faster the bigger the opening and the smaller the room; walls by their mass,
     * wood in an hour or two, stone over most of a day; a new fire comes up over some minutes and its embers last.
     */
    public static Air step(Shell s, Now was, double out, double rhOut, double wind, double sun, double dt) {
        if (was == null) return settled(s, out, rhOut, wind, sun);
        double t = was.t, wall = was.wall, x = was.x, fire = was.fire, vap = was.vapour;
        double ua = H * s.area + s.uaOut + s.uaGround + s.uaNext, tauW = Math.max(60, s.mass) / Math.max(1e-6, ua);
        int n = (int) Math.max(1, Math.min(240, Math.ceil(dt / 30)));
        double d = dt / n;
        for (int i = 0; i < n; i++) {
            fire += (s.fire - fire) * (1 - Math.exp(-d / (s.fire > fire ? KINDLE : EMBERS)));
            vap += (s.vapour - vap) * (1 - Math.exp(-d / 120));
            Shell f = new Shell(s.vol, s.area, s.uaOut, s.uaGround, s.uaNext, s.mass, s.hole, s.holeH, fire, vap, s.water, s.glass, s.sunGlass, s.bodies, s.buried);
            double q = flow(s, t, out, wind);
            t += (airTemp(f, wall, out, wind, sun) - t) * (1 - Math.exp(-d * (RHO * CP * q + H * s.area) / (CONTENTS * RHO * CP * Math.max(1, s.vol))));
            wall += (wallTarget(f, t, out) - wall) * (1 - Math.exp(-d / tauW));
            double rate = q + 25 / 3.6 * s.water / 1000 / RHO + s.glass * 0.003;
            x += (moist(f, t, out, rhOut, q) - x) * (1 - Math.exp(-d * rate / (DAMP * Math.max(1, s.vol))));
            x = Math.min(x, mix(es(t)));
        }
        return air(s, new Now(t, wall, x, fire, vap), out, wind);
    }

    static double clamp(double v) { return Math.max(0, Math.min(1, v)); }
}
