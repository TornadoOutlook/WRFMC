package dev.mcweather.client.far;

/**
 * The model's weather laid into one section of far terrain (32^3 voxels of 2^lvl blocks) on its way into Voxy's
 * mesher: lying snow, flood water, torn-off leaves and fallen trees.
 */
public final class FarOverlay {
    private FarOverlay() {}

    public static final int WATER = 10;
    public static final int AIR = 0, SOLID = 1, LEAF = 2, LOG = 3, FLUID = 4, THIN = 5, LAYER = 6, WHITE = 7, NEEDLE = 8, NEEDLE_LOG = 9;

    /**
     * What a block id is (constants above; THIN: plants, slabs, glass: light goes through, LAYER: our lying snow and
     * hail).
     */
    public interface Kinds { int kind(int blockId); int snowBlock(); int snowLayer(); int water(); int mud(); }

    /** The weather at a spot, from published copies (any thread). */
    public interface Weather {
        boolean white(double x, double z);
        boolean warm(double x, double z);
        double flood(double x, double z);                                   // water surface in block y, NaN: dry
        boolean mud(double x0, double z0, double w);                        // the water in this square is the flood's
        double sea();                                                       // block y the sea stays under
        float peak(double x, double z);
    }

    static final int CELLS = 8, PER = 4;

    /** Weather over one section footprint. */
    public static final class Sample {
        final boolean[] white = new boolean[CELLS * CELLS], warm = new boolean[CELLS * CELLS], mud = new boolean[CELLS * CELLS];
        double sea;
        final double[] flood = new double[CELLS * CELLS];
        final float[] peak = new float[CELLS * CELLS];
        boolean anyWhite, anyWarm, anyFlood, anyWind, anyMud;
        /** 0: nothing to draw; changes when what would be drawn changes. */
        public int sig;

        public Sample take(Weather w, int lvl, int sx, int sz) {
            int size = 1 << lvl; double x0 = (double) ((long) sx << (5 + lvl)), z0 = (double) ((long) sz << (5 + lvl));
            anyWhite = anyWarm = anyFlood = anyWind = anyMud = false; sea = w.sea();
            int h = 0;
            for (int j = 0; j < CELLS; j++) for (int i = 0; i < CELLS; i++) {
                int k = j * CELLS + i; double x = x0 + (i + 0.5) * PER * size, z = z0 + (j + 0.5) * PER * size;
                white[k] = w.white(x, z); warm[k] = !white[k] && w.warm(x, z);
                flood[k] = w.flood(x, z); mud[k] = w.mud(x0 + i * PER * size, z0 + j * PER * size, PER * size); anyMud |= mud[k];
                float p = w.peak(x, z); peak[k] = p > 24 ? p : 0;
                anyWhite |= white[k]; anyWarm |= warm[k]; anyFlood |= !Double.isNaN(flood[k]); anyWind |= peak[k] > 0;
                int q = (white[k] ? 1 : 0) | (warm[k] ? 2 : 0) | (int) (peak[k] / 2) << 2
                        | (Double.isNaN(flood[k]) ? 0 : 1 + (int) Math.floorMod(Math.round(flood[k] / Math.max(1, size / 2.0)), 4095L)) << 8;
                h = h * 31 + (mud[k] ? q ^ 0x55000000 : q);
            }
            sig = anyWhite || anyWarm || anyFlood || anyWind || anyMud ? (h == 0 ? 1 : h) : 0;
            return this;
        }
    }

    static int id(long v) { return (int) (v >> 27 & 0xFFFFF); }
    static int sky(long v) { return (int) (v >>> 56) & 15; }
    static long air(int light) { return (long) (light & 255) << 56; }
    /** Block b with the biome of `ground` and the light of `lit`. */
    static long block(int b, long ground, long lit) { return lit & 0xFF00000000000000L | ground & (511L << 47) | (long) b << 27; }

    static float leafLoss(float p, boolean spruce) { return 0.7f * (spruce ? dev.mcweather.wind.WindDamage.needleLoss(p) : dev.mcweather.wind.WindDamage.leafLoss(p)); }
    static float treeLoss(float p, boolean spruce) { return dev.mcweather.wind.WindDamage.treeLoss(p, spruce); }

    private static float hash(long a, long b, long c) {
        long h = a * 0x9E3779B97F4A7C15L ^ b * 0xC2B2AE3D27D4EB4FL ^ c * 0x165667B19E3779F9L;
        h = (h ^ h >>> 30) * 0xBF58476D1CE4E5B9L; h = (h ^ h >>> 27) * 0x94D049BB133111EBL; h ^= h >>> 31;
        return (h >>> 40) / (float) (1 << 24);
    }

    /**
     * raw: the section (index y<<10 | z<<5 | x), above: at least the bottom layer of the section above or null
     * (nothing there), buf: 32768 longs to write into.
     */
    public static long[] apply(long[] raw, long[] above, long[] buf, int lvl, int sx, int sy, int sz, Sample s, Kinds kinds, boolean faces) {
        if (s.sig == 0 || faces && !s.anyFlood && !s.anyWind && !s.anyMud) return raw;
        long[] out = raw;
        double size = 1 << lvl, y0 = (double) ((long) sy << (5 + lvl));
        if (s.anyMud) for (int i = Math.max(0, (int) Math.ceil((s.sea - y0) / size)) << 10; i < 32768; i++) {
            long v = raw[i]; int b = id(v);
            if (b == 0 || !s.mud[(i >> 5 & 31) / PER * CELLS + (i & 31) / PER] || kinds.kind(b) != WATER) continue;
            if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
            out[i] = v & ~(0xFFFFFL << 27) | (long) kinds.mud() << 27;
        }
        if (s.anyWind) {
            long bx = (long) sx << (5 + lvl), by = (long) sy << (5 + lvl), bz = (long) sz << (5 + lvl);
            for (int i = 0; i < 32768; i++) {
                long v = raw[i]; int b = id(v);
                if (b == 0) continue;
                int k = kinds.kind(b);
                boolean leaf = k == LEAF || k == NEEDLE, log = k == LOG || k == NEEDLE_LOG;
                if (!leaf && !log) continue;
                int x = i & 31, z = i >> 5 & 31, y = i >> 10;
                float p = s.peak[(z / PER) * CELLS + x / PER];
                if (p <= 0) continue;
                boolean spruce = k == NEEDLE || k == NEEDLE_LOG;
                long wx = bx + ((long) x << lvl), wy = by + ((long) y << lvl), wz = bz + ((long) z << lvl);
                // trees stand or fall together on a grid of 8 blocks, the same at every level
                boolean gone = hash(lvl > 3 ? wx >> lvl : wx >> 3, lvl > 3 ? wz >> lvl : wz >> 3, 7) < treeLoss(p * 0.8f, spruce);
                if (leaf) gone |= lvl <= 2 && hash(wx >> lvl, wz >> lvl, wy >> lvl) < leafLoss(p, spruce);
                else gone = gone && crown(raw, kinds, x, y, z);               // a log with no leaves around may be somebody's house
                if (!gone) continue;
                if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                out[i] = air(15 | (int) (v >>> 56) & 0xF0);
                if (y < 31 && id(raw[i + 1024]) != 0 && kinds.kind(id(raw[i + 1024])) == LAYER) out[i + 1024] = air(15);
            }
        }
        if (!s.anyWhite && !s.anyWarm && !s.anyFlood) return out;
        long biome = 0;
        for (int c = 0; c < 1024; c++) {
            int x = c & 31, z = c >> 5, q = (z / PER) * CELLS + x / PER;
            boolean white = s.white[q] && !faces, warm = s.warm[q]; double ys = s.flood[q]; boolean wet = !Double.isNaN(ys);
            if (!white && !warm && !wet) continue;
            long up = above == null ? air(15) : above[c];
            if (blocked(kinds, up)) continue;
            int g = 31; boolean layers = false;
            for (; g >= 0; g--) {
                long v = out[g << 10 | c]; int b = id(v);
                int k = b == 0 ? AIR : kinds.kind(b);
                if (k != AIR && k != THIN && k != LAYER) break;
                layers |= k == LAYER;
                up = v;
            }
            // lit by the open sky (air far above the ground is stored without any light at all)
            if (!(sky(up) >= 13 || up == 0)) continue;
            long gv = g >= 0 ? out[g << 10 | c] : 0;
            int gk = g >= 0 ? kinds.kind(id(gv)) : AIR;
            if (g >= 0) biome = gv;
            boolean under = false;
            if (wet && gk != LEAF && gk != NEEDLE && gk != LOG && gk != NEEDLE_LOG) {
                for (int y = g + 1; y < 32 && y0 + (y + 0.5) * size < ys; y++) {
                    if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                    out[y << 10 | c] = block(kinds.mud(), biome, air(15)); under = true;
                }
                double top = y0 + (g + 1) * size;
                // coarse voxels: water less than half a voxel deep takes the place of the ground's top voxel
                if (lvl > 0 && !under && g >= 0 && (gk == SOLID || gk == WHITE) && ys > top - size / 2 && ys < top + size) {
                    if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                    out[g << 10 | c] = block(kinds.mud(), gv, air(15)); under = true;
                }
            }
            if (under) continue;
            if (white) {
                if (g < 0) continue;
                if (gk == SOLID && !(lvl == 0 && layers)) {
                    if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                    out[g << 10 | c] = block(kinds.snowBlock(), gv, gv);
                } else if ((gk == LEAF || gk == NEEDLE) && g < 31 && id(out[g + 1 << 10 | c]) == 0) {
                    if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                    int j = g + 1 << 10 | c;
                    out[j] = block(kinds.snowLayer(), gv, out[j] == 0 ? air(15) : out[j]);
                }
            } else if (warm && layers) {
                for (int y = 31; y > g; y--) {
                    long v = out[y << 10 | c];
                    if (id(v) == 0 || kinds.kind(id(v)) != LAYER) continue;
                    if (out == raw) { System.arraycopy(raw, 0, buf, 0, 32768); out = buf; }
                    out[y << 10 | c] = air((int) (v >>> 56));
                }
            }
        }
        return out;
    }

    private static boolean blocked(Kinds kinds, long v) {
        int b = id(v); if (b == 0) return false;
        int k = kinds.kind(b);
        return k != THIN && k != LAYER;
    }

    private static boolean crown(long[] raw, Kinds kinds, int x, int y, int z) {
        for (int dy = 0; dy <= 6 && y + dy < 32; dy++)
            for (int dz = Math.max(0, z - 2); dz <= Math.min(31, z + 2); dz++)
                for (int dx = Math.max(0, x - 2); dx <= Math.min(31, x + 2); dx++) {
                    int b = id(raw[y + dy << 10 | dz << 5 | dx]); if (b == 0) continue;
                    int k = kinds.kind(b);
                    if (k == LEAF || k == NEEDLE) return true;
                }
        return false;
    }
}
