package dev.mcweather.body;

/**
 * Player body heat and thirst, as a pure step function (no Minecraft types; times in real seconds). * The body sees
 * an environment temperature: outdoors the felt air temperature (model 2 m air corrected to the player's height, hot
 * side as Steadman's apparent temperature with humidity, plus sun, minus evaporation when wet); indoors and in caves
 * it drifts to the air there ({@link Room}); fires in sight add to it, up to WARM.
 */
public final class Body {
    private Body() {}

    public static final float CORE = 37f, THIRST_MAX = 20f;
    public static final float COLD_SHOW = 35.5f, COLD_HURT = 32f, HOT_SHOW = 38.5f, HOT_HURT = 40.5f;
    static final double LOW = 12, HIGH = 33;
    static final double HARDY = 1.3;                            // the player lasts 30% longer than the first tuning
    static final double COLD_RATE = 0.0005 / HARDY, HOT_RATE = 0.0006 / HARDY, RECOVER = 0.008;   // K/s per K; K/s
        static final double WARM = 26;
    static final double TAU_OUT = 20, TAU_ROOM = 75, TAU_CAVE_WARM = 300, TAU_CAVE_COOL = 120, TAU_WATER = 5;
    static final double THIRST_S = 90 * HARDY;

    public enum Shelter { OUT, ROOM, CAVE }

    /**
     * What the body is exposed to. air: C at the player; rh %; wind m/s at the player (0 when sheltered); sun 0..1
     * (sun height x clear sky, 0 under a roof); precip mm/h falling on the player; snowFrac 0..1 of it; in/inRh: air
     * of the room or cave (C, %, from Room; unused outdoors); rad: K felt straight from fires in sight (also
     * outdoors); work: K the body's own effort adds (RUN, WALK). armLow/armHigh: K the armour moves the band's low
     * and high edge down.
     */
    public record Env(double air, double rh, double wind, double sun, double precip, double snowFrac, Shelter shelter,
                      boolean inWater, double armLow, double armHigh, boolean sprint, boolean powder,
                      double in, double inRh, double rad, double work) {}

    /**
     * Muscles at work heat the body from inside: at rest it makes 1 MET, walking 3, running 8-10. In K of
     * surroundings, so that in 38 C running heats up 1.6 times as fast as standing although its own airflow cools.
     */
    static final double RUN = 7, WALK = 2;

    static double warm(double t, double k) { return t >= WARM ? t : Math.min(WARM, t + k); }

    /** env = temperature the body currently feels after shelter (C), NaN before the first step; trend = core K/min. */
    public record State(float core, float thirst, float wet, float env, float trend, float felt) {
        public static final State FRESH = new State(CORE, THIRST_MAX, 0, Float.NaN, 0, Float.NaN);
    }

    /** Steadman apparent temperature without wind (C), used on the warm side only. */
    static double apparent(double t, double rh) {
        double e = rh / 100 * 6.105 * Math.exp(17.27 * t / (237.7 + t));
        return t + 0.33 * e - 4.0;
    }

    public static double waterTemp(double air) { return Math.max(1, Math.min(28, air - 3)); }

    /** Air temperature with humidity, which counts only when warm. */
    static double muggy(double t, double rh) { return t + clamp((t - 15) / 10) * (apparent(t, rh) - t); }

    /** Felt outdoor temperature (C). */
    public static double felt(Env e, double wet) {
        double t = e.air;
        double f = muggy(t, e.rh) + 6 * e.sun;
        f -= 5 * wet * clamp((t - 12) / 10);
        return f;
    }

    static final double POWDER = 0, TAU_POWDER = 8, POWDER_X = 2.5;     // C of the snow around the body; s; loss factor

    /**
     * Heat loss or gain of the core (K/s, negative = cooling) for a body environment, before the body's own
     * regulation.
     */
    static double load(Env e, double env, double wet) {
        double lo = LOW - e.armLow, hi = HIGH - e.armHigh;
        double wind = e.powder ? 0.5 * e.wind : e.wind;
        if (env < lo) return -COLD_RATE * (lo - env) * (1 + 0.06 * wind) * (1 + wet) * (e.inWater ? 3 : e.powder ? POWDER_X : 1);
        if (env > hi) return HOT_RATE * (env - hi) / (1 + 0.08 * wind);
        return 0;
    }

    /** Food exhaustion per second from fighting the cold (shivering) or the heat (4 exhaustion = 1 food point). */
    public static float exhaustion(State n, Env e) {
        double d = load(e, n.env, n.wet);
        double x = d < 0 ? Math.min(0.15, 25 * -d) : Math.min(0.10, 20 * d);
        if (n.core < CORE - 0.5) x = Math.max(x, 0.02);
        if (n.core > CORE + 1) x = Math.max(x, 0.02);
        return (float) x;
    }

    public static State step(State s, Env e, double dt) {
        double wet = s.wet;
        double felt = e.inWater ? waterTemp(e.air) : felt(e, wet);
        if (e.powder && !e.inWater) felt = Math.min(felt, POWDER);
        double env = Float.isNaN(s.env) ? felt : s.env;
        double target, tau;
        if (e.inWater) { target = felt; tau = TAU_WATER; }
        else if (e.powder) { target = felt; tau = TAU_POWDER; }
        else switch (e.shelter) {
            case ROOM, CAVE -> {
                target = warm(muggy(e.in, e.inRh), e.rad);
                tau = e.shelter == Shelter.ROOM ? TAU_ROOM : target > env ? TAU_CAVE_WARM : TAU_CAVE_COOL;
                if (target > env) tau /= 1 + e.rad / 8;
            }
            default -> { target = warm(felt, e.rad); tau = TAU_OUT; }
        }
        if (!e.inWater) target += e.work;                               // comes and goes with the body's own delay
        env += (target - env) * (1 - Math.exp(-dt / tau));

        double core = s.core, d = load(e, env, wet);
        // the body's own regulation always pulls back towards 37 C; outside the band it is overwhelmed in proportion
        double pull = (CORE - core) * RECOVER / 1.5;
        pull = Math.max(-RECOVER * (e.inWater ? 3 : 1), Math.min(RECOVER, pull));
        if (d < 0 && pull > 0) pull *= Math.max(0, 1 - (-d) / 0.004);
        if (d > 0 && pull < 0) pull *= Math.max(0, 1 - d / 0.004);
        double nc = core + (d + pull) * dt;
        nc = Math.max(24, Math.min(44, nc));

        if (e.inWater) wet = 1;
        else if (e.powder) wet = Math.min(1, wet + dt / 60);
        else {
            if (e.precip > 0 && e.shelter == Shelter.OUT)
                wet += dt * Math.min(1, e.precip / 3) * (1 - 0.7 * e.snowFrac) / 90;
            double td = e.shelter == Shelter.OUT ? 150 / (1 + 0.05 * e.wind) * (e.air > 20 ? 0.6 : 1) : 240;
            td /= 1 + e.rad / 6;
            if (e.shelter != Shelter.OUT) td /= Math.max(0.2, (100 - e.inRh) / 50);
            wet -= wet * (1 - Math.exp(-dt / td));
            wet = clamp(wet);
        }

        double heat = Math.max(0, nc - CORE) * 0.5 + Math.min(1.5, Math.max(0, env - (e.inWater ? 0 : e.work) - 27) / 15);
        double th = s.thirst - dt / THIRST_S * (1 + heat) * (e.sprint ? 2 : 1);
        th = Math.max(0, Math.min(THIRST_MAX, th));

        float trend = (float) ((nc - core) / dt * 60);
        return new State((float) nc, (float) th, (float) wet, (float) env, trend, (float) felt);
    }

    /** Only thirst changes: no weather data here (no model yet, another dimension). */
    public static State thirstOnly(State s, double dt, boolean sprint) {
        double th = Math.max(0, s.thirst - dt / THIRST_S * (sprint ? 2 : 1));
        return new State(s.core, (float) th, s.wet, s.env, 0, s.felt);
    }

    static double clamp(double v) { return Math.max(0, Math.min(1, v)); }

    /**
     * Armour move of the comfort band (K, low edge down; high edge down) for a slot weight and whether it is leather.
     */
    public static double armLow(double w, boolean leather) { return w * (leather ? 8 : 3); }
    public static double armHigh(double w, boolean leather) { return w * (leather ? 4 : 6); }

    /** Damage per hit (every HURT_EVERY s) for a core temperature; 0 when safe. */
    public static final double HURT_EVERY = 2;
    /** Cold damage grows with the deficit below 32 C: at 31 C a full 20 HP is gone in 60 s (1/3 HP/s per K). */
    static final double COLD_HP_PER_S_K = 20.0 / 60.0;
    public static float coldHurt(float core) { return core >= COLD_HURT ? 0 : (float) Math.min(6, (COLD_HURT - core) * COLD_HP_PER_S_K * HURT_EVERY); }
    public static float heatHurt(float core) { return core <= HOT_HURT ? 0 : (float) Math.min(6, 1 + (core - HOT_HURT)); }
    /** No natural regeneration from food while hypothermic or overheated: the body spends it on keeping warm/cool. */
    public static final float REGEN_COLD = 34f, REGEN_HOT = 39.5f;
    public static boolean noRegen(float core) { return core < REGEN_COLD || core > REGEN_HOT; }
    public static float thirstHurt(float thirst) { return thirst > 0 ? 0 : 1; }
}
