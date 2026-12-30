package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import java.util.HashMap;
import java.util.Map;

/**
 * Highest 10 m wind or gust of the past 6 model hours, on a world-aligned map of about 200 m cells, so it stays put
 * when the model domain moves.
 */
final class MaxWind {
    private MaxWind() {}

    private static final int T = 32, BINS = 7;                         // cells per tile side; hourly bins
    private static final float STEP = 0.25f, STEP2 = 1.5f, KNEE = 55f;
    private static final int KQ = Math.round(KNEE / STEP);
    static int pack(float v) { return v <= KNEE ? Math.round(v / STEP) : Math.min(255, KQ + Math.round((v - KNEE) / STEP2)); }
    static float unpack(int q) { return q <= KQ ? q * STEP : KNEE + (q - KQ) * STEP2; }

    private static final class Tile {
        final byte[][] bin = new byte[BINS][T * T];
        final long[] hour = new long[BINS];
        Tile() { java.util.Arrays.fill(hour, Long.MIN_VALUE); }
    }

    private static final Map<Long, Tile> TILES = new HashMap<>();
    private static WeatherState.Snapshot seen;
    private static double size = 0, lastT = Double.NEGATIVE_INFINITY;
    private static long now = Long.MIN_VALUE;

    private static long key(int tx, int tz) { return dev.mcweather.Keys.mix(((long) tx << 32) ^ (tz & 0xffffffffL)); }

    // Persistence
    private static Path file;
    private static boolean dirty;
    private static int saveTick;
    private static double loadedSize;
    private static Map<Long, byte[][]> loaded;                         // tile -> bins by age (0 = the newest hour)

    private static Path fileFor(Minecraft mc) {
        if (mc.level == null) return null;
        try {
            if (mc.getSingleplayerServer() != null)
                return mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).resolve("arwenweather_maxwind.dat");
            if (mc.getCurrentServer() != null) {
                String a = mc.getCurrentServer().ip.replaceAll("[^A-Za-z0-9._-]", "_");
                return mc.gameDirectory.toPath().resolve("arwenweather").resolve("maxwind").resolve(a + ".dat");
            }
        } catch (Exception e) { /* no place to keep it */ }
        return null;
    }

    private static void save() {
        if (file == null || !dirty || size <= 0 || now == Long.MIN_VALUE) return;
        Path t = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t))))) {
                o.writeInt(1); o.writeDouble(size); o.writeInt(TILES.size());
                for (var e : TILES.entrySet()) {
                    Tile tile = e.getValue();
                    int mask = 0;
                    for (int age = 0; age < BINS; age++) if (tile.hour[slot(now - age)] == now - age) mask |= 1 << age;
                    o.writeLong(dev.mcweather.Keys.plain(e.getKey())); o.writeByte(mask);
                    for (int age = 0; age < BINS; age++) if ((mask >> age & 1) != 0) o.write(tile.bin[slot(now - age)]);
                }
            }
            Files.move(t, file, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (Exception e) { dev.mcweather.ArwenWeather.LOG.warn("max wind: could not write {}: {}", file, e.toString()); }
    }

    private static void load() {
        loaded = null;
        if (file == null || !Files.exists(file)) return;
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
            if (in.readInt() != 1) return;
            loadedSize = in.readDouble();
            int n = in.readInt();
            Map<Long, byte[][]> m = new HashMap<>();
            for (int i = 0; i < n; i++) {
                long k = dev.mcweather.Keys.mix(in.readLong()); int mask = in.readUnsignedByte();
                byte[][] b = new byte[BINS][];
                for (int age = 0; age < BINS; age++) if ((mask >> age & 1) != 0) { b[age] = new byte[T * T]; in.readFully(b[age]); }
                m.put(k, b);
            }
            loaded = m;
        } catch (Exception e) { dev.mcweather.ArwenWeather.LOG.warn("max wind: could not read {}: {}", file, e.toString()); }
    }

    /**
     * The map's Reset button: starts over from the next snapshot. The wind history behind the damage is another one.
     */
    static void reset() {
        TILES.clear(); loaded = null; dirty = true;
        save();
    }

    private static int slot(long hour) { return (int) Math.floorMod(hour, (long) BINS); }

    private static void world(Minecraft mc) {
        Path f = fileFor(mc);
        boolean open = mc.level != null;
        if (open && f == null && file == null && !TILES.isEmpty()) return;
        if (java.util.Objects.equals(f, file) && (open || file == null)) {
            if (++saveTick >= 600) { saveTick = 0; save(); }
            return;
        }
        save();
        TILES.clear(); seen = null; lastT = Double.NEGATIVE_INFINITY; now = Long.MIN_VALUE; size = 0; dirty = false; saveTick = 0;
        file = open ? f : null;
        load();
    }

    static void tick(Minecraft mc) {
        world(mc);
        WeatherState.Snapshot s = WeatherState.latest;
        if (s == null || s == seen || mc.level == null) return;
        seen = s;
        double want = Math.max(1, Math.round(200.0 / WorldScale.h));
        if (want != size || s.modelSeconds() < lastT) { TILES.clear(); size = want; }
        if (loaded != null) {
            long h = (long) Math.floor(s.modelSeconds() / 3600);
            if (loadedSize == size) for (var e : loaded.entrySet()) {
                Tile t = new Tile();
                for (int age = 0; age < BINS; age++) if (e.getValue()[age] != null) {
                    t.bin[slot(h - age)] = e.getValue()[age]; t.hour[slot(h - age)] = h - age;
                }
                TILES.put(e.getKey(), t);
            }
            loaded = null;
        }
        lastT = s.modelSeconds();
        now = (long) Math.floor(s.modelSeconds() / 3600);
        add(s.outer());
        add(s.inner());
    }

    private static void add(WeatherState.Grid g) {
        if (g == null) return;
        float[] u = g.fields().get("wx"), w = g.fields().get("wz"), gu = g.fields().get("gust");
        if (u == null || w == null) return;
        int n = g.n(), slot = (int) Math.floorMod(now, (long) BINS);
        // every map cell whose centre lies in the grid takes the grid's bilinear value there
        int c0 = (int) Math.ceil(g.x0() / size - 0.5), c1 = (int) Math.floor((g.x0() + n * g.dx()) / size - 0.5);
        int r0 = (int) Math.ceil(g.z0() / size - 0.5), r1 = (int) Math.floor((g.z0() + n * g.dx()) / size - 0.5);
        Tile tile = null; long tk = Long.MIN_VALUE;
        for (int r = r0; r <= r1; r++) for (int c = c0; c <= c1; c++) {
            double x = (c + 0.5) * size, z = (r + 0.5) * size;
            float a = g.sample("wx", x, z), b = g.sample("wz", x, z);
            float v = (float) Math.sqrt(a * a + b * b);
            if (gu != null) { float q = g.sample("gust", x, z); if (q > v) v = q; }
            if (!(v > 0)) continue;
            int tx = Math.floorDiv(c, T), tz = Math.floorDiv(r, T);
            long k = key(tx, tz);
            if (k != tk) {
                tk = k; tile = TILES.computeIfAbsent(k, q -> new Tile());
                if (tile.hour[slot] != now) { java.util.Arrays.fill(tile.bin[slot], (byte) 0); tile.hour[slot] = now; }
            }
            int i = Math.floorMod(r, T) * T + Math.floorMod(c, T), q = pack(v);
            if (q > (tile.bin[slot][i] & 255)) { tile.bin[slot][i] = (byte) q; dirty = true; }
        }
    }

    private static float cell(int c, int r) {
        Tile t = TILES.get(key(Math.floorDiv(c, T), Math.floorDiv(r, T)));
        if (t == null) return Float.NaN;
        int i = Math.floorMod(r, T) * T + Math.floorMod(c, T), m = 0;
        boolean any = false;
        for (int b = 0; b < BINS; b++) {
            if (t.hour[b] < now - (BINS - 1) || t.hour[b] > now) continue;
            int q = t.bin[b][i] & 255;
            if (q > 0) any = true;
            if (q > m) m = q;
        }
        return any ? unpack(m) : Float.NaN;
    }

    static float at(double x, double z) {
        if (size <= 0) return Float.NaN;
        double fx = x / size - 0.5, fz = z / size - 0.5;
        int c = (int) Math.floor(fx), r = (int) Math.floor(fz);
        float ax = (float) (fx - c), az = (float) (fz - r);
        float a = cell(c, r), b = cell(c + 1, r), d = cell(c, r + 1), e = cell(c + 1, r + 1);
        if (Float.isNaN(a) || Float.isNaN(b) || Float.isNaN(d) || Float.isNaN(e)) {
            float v = cell((int) Math.floor(fx + 0.5), (int) Math.floor(fz + 0.5));
            return v;
        }
        return (1 - az) * ((1 - ax) * a + ax * b) + az * ((1 - ax) * d + ax * e);
    }
}
