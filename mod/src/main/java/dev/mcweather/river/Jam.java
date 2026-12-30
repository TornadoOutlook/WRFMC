package dev.mcweather.river;

import java.util.*;

/**
 * Why a flash flood comes as a wall: the first rise of a stream picks up trunks, brush and stones, which lodge at
 * narrow places and hold the water back until they give way all at once.
 */
final class Jam {
    static final double LEAST = 5, SEEP = 0.25, HOLD = 40, GO = 9;
    private static final class One { double mean, held, rate, t, seen; int mode; }
    private final Map<Long, One> all = new HashMap<>();
    private double time;

    /** Call for every source, then once end(). Returns m3/s let through. */
    float pass(long key, float in, boolean old, double dt) {
        One o = all.get(key);
        if (o == null) { if (in < 1) return in; o = new One(); o.mean = old ? in : 0; all.put(key, o); }
        o.seen = time; o.mean += (in - o.mean) * Math.min(1, dt / 60); o.t += dt;
        if (o.mode == 0) { if (in < LEAST || in < 2 * o.mean || old) return in; o.mode = 1; o.t = 0; }
        if (o.mode == 1) {
            if (o.t < HOLD && in >= 1) { o.held += in * (1 - SEEP) * dt; return (float) (in * SEEP); }
            o.mode = 2; o.rate = o.held / GO;
        }
        if (dt <= 0) return (float) (in + o.rate);
        double g = Math.min(o.held / dt, o.rate); o.held -= g * dt;
        if (o.held <= 1e-6) { o.held = 0; o.mode = 0; o.mean = Math.max(o.mean, in); }
        return (float) (in + g);
    }
    void end(double dt) { time += dt; all.values().removeIf(o -> time - o.seen > 90); }
    double held() { double v = 0; for (One o : all.values()) v += o.held; return v; }
    void clear() { all.clear(); }
}
