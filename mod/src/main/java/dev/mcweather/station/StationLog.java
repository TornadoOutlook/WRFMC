package dev.mcweather.station;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcweather.ArwenWeather;
import dev.mcweather.link.WeatherState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Weather-station records, overworld only. Every {@link #INTERVAL} ticks of world day time each station samples the
 * finest model grid over its column (the same 2-D fields the map shows). Times are world day-time ticks, which the
 * model drives, so they survive model rebuilds.
 */
public final class StationLog {
    /**
     * Sampled quantities, in this order: °C, °C, %, hPa, m/s, deg from, m/s, mm/h, mm/h, 0-1, flashes km-2 min-1, and
     * the temperature outside (°C, differs from temp indoors).
     */
    public static final String[] NAMES = {"temp", "dew", "rh", "mslp", "wind", "dir", "gust", "rain", "snow", "cloud", "ltg", "tout"};
    public static final int NF = NAMES.length;
    public static final long INTERVAL = 20;           // ticks of day time = 72 game seconds
    public static final int MAX = 24000 / 20 * 7;

    public static final long INTERVAL_WIDE = 200;

    public record Sample(long t, float[] v) {}
    /** A station for the list: its last reading (null: none yet) and its name (empty: none). */
    public record Info(BlockPos pos, Sample last, String name) {}

    /** Read from the large-scale weather: that has no gusts and no clouds. */
    public static boolean wide(Sample s) { return Float.isNaN(s.v()[6]) && Float.isNaN(s.v()[9]); }

    private static final class Station {
        final List<Sample> samples = new ArrayList<>();
        long last = Long.MIN_VALUE;
        volatile String place = "", name = "";
        float acc = Float.NaN; long accT;          // the model's precipitation sum at the last reading
    }

    private static final Map<Long, Station> STATIONS = new LinkedHashMap<>();
    private static int saveTick;
    private static boolean dirty;

    private StationLog() {}

    public static synchronized void add(Level level, BlockPos pos) {
        if (level.dimension() != Level.OVERWORLD) return;
        if (STATIONS.putIfAbsent(pos.asLong(), new Station()) == null) dirty = true;
    }

    public static synchronized int count() { return STATIONS.size(); }

    /** All stations (any thread). */
    public static synchronized List<Info> all() {
        List<Info> o = new ArrayList<>();
        for (var e : STATIONS.entrySet()) { var s = e.getValue().samples; o.add(new Info(BlockPos.of(e.getKey()), s.isEmpty() ? null : s.get(s.size() - 1), e.getValue().name)); }
        return o;
    }

    /** Copy of a station's record (any thread); empty when unknown. */
    public static synchronized List<Sample> get(BlockPos pos) {
        Station s = STATIONS.get(pos.asLong());
        return s == null ? List.of() : new ArrayList<>(s.samples);
    }

    public static final int NAME_MAX = 24;
    /** The player's name for a station, empty without one (any thread). */
    public static synchronized String name(BlockPos pos) { Station s = STATIONS.get(pos.asLong()); return s == null ? "" : s.name; }
    /** Any thread; empty takes the name away. Saved within the next tick. */
    public static synchronized void rename(BlockPos pos, String name) {
        Station s = STATIONS.get(pos.asLong()); if (s == null) return;
        String n = name.strip(); s.name = n.length() > NAME_MAX ? n.substring(0, NAME_MAX) : n; dirty = true; saveTick = 6000;
    }

    /**
     * Forgets a station's readings, not its name; it goes on with the next one (any thread). Saved within the next
     * tick.
     */
    public static synchronized void reset(BlockPos pos) {
        Station s = STATIONS.get(pos.asLong()); if (s == null) return;
        s.samples.clear(); s.last = Long.MIN_VALUE; s.acc = Float.NaN; dirty = true; saveTick = 6000;
    }

    /** What the station stands in, empty in the open (any thread). */
    public static synchronized String place(BlockPos pos) {
        Station s = STATIONS.get(pos.asLong());
        return s == null ? "" : s.place;
    }

    public static synchronized void tick(MinecraftServer server) {
        ServerLevel lvl = server.overworld();
        if (++saveTick >= 6000) { saveTick = 0; if (dirty) save(server); }
        if (STATIONS.isEmpty()) return;
        WeatherState.Snapshot snap = WeatherState.latest;
        // only fresh model output counts; a stalled or stopped model leaves a gap instead of a flat line
        boolean fresh = snap != null && System.nanoTime() - snap.receivedNanos() < 30_000_000_000L;
        long now = lvl.getDayTime();
        var it = STATIONS.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            BlockPos pos = BlockPos.of(e.getKey());
            if (dev.mcweather.Keys.there(lvl, pos) && !lvl.getBlockState(pos).is(ArwenWeather.WEATHER_STATION)) { it.remove(); dirty = true; continue; }
            Station st = e.getValue();
            if (now < st.last) {
                st.samples.removeIf(s -> s.t() >= now); st.last = st.samples.isEmpty() ? Long.MIN_VALUE : st.samples.get(st.samples.size() - 1).t();
            }
            if (!fresh || (st.last != Long.MIN_VALUE && now - st.last < INTERVAL)) {
                // between readings an indoor station keeps its room going: a door open for a minute counts
                if (fresh && !st.place.isEmpty() && saveTick % 40 == 0) sample(snap, lvl, pos, st);
                continue;
            }
            var g0 = snap.at(pos.getX() + 0.5, pos.getZ() + 0.5); if (g0 != null && !Float.isFinite(g0.sample("t2", pos.getX() + 0.5, pos.getZ() + 0.5))) continue;
            float[] v = sample(snap, lvl, pos, st);
            if (v == null) {
                if (snap.at(pos.getX() + 0.5, pos.getZ() + 0.5) != null || !st.place.isEmpty() || st.last != Long.MIN_VALUE && now - st.last < INTERVAL_WIDE) continue;
                v = wideSample(pos); if (v == null) continue;
                st.acc = Float.NaN;
            } else gauge(snap, pos, st, now, v);
            st.samples.add(new Sample(now, v)); st.last = now; dirty = true;
            if (st.samples.size() > MAX) st.samples.subList(0, st.samples.size() - MAX).clear();
        }
    }

    private static long nightFrom, nightTo; private static volatile long nightNanos = Long.MIN_VALUE;
    /**
     * The world's clock jumped ahead (slept), day time ticks: the hours between are filled in when the model has them
     * (past).
     */
    public static synchronized void slept(long from, long to) { nightFrom = from; nightTo = to; }

    /**
     * The hours slept through at every station in the open, as large-scale readings; the model's sum jumps by them
     * and is not taken for a shower. Any thread.
     */
    public static synchronized void past(List<dev.mcweather.link.SnowMap.Hour> h) {
        nightNanos = System.nanoTime();
        long from = nightFrom, to = nightTo; nightTo = nightFrom = 0;
        for (Station st : STATIONS.values()) st.acc = Float.NaN;
        if (h.isEmpty() || to - from < INTERVAL_WIDE) return;
        for (var e : STATIONS.entrySet()) {
            Station st = e.getValue(); BlockPos p = BlockPos.of(e.getKey()); if (!st.place.isEmpty() && !st.place.startsWith("no roof")) continue;
            int at = st.samples.size(); while (at > 0 && st.samples.get(at - 1).t() >= to) at--;
            long t0 = Math.max(from, at > 0 ? st.samples.get(at - 1).t() : from); List<Sample> in = new ArrayList<>();
            for (long t = to; t - t0 >= INTERVAL_WIDE / 2; t -= INTERVAL_WIDE) {
                float[] v = pastSample(h, (t - INTERVAL_WIDE / 2.0 - from) / (double) (to - from), p); if (v != null) in.add(0, new Sample(t - 1, v));
            }
            st.samples.addAll(at, in); if (st.last == Long.MIN_VALUE && !in.isEmpty()) st.last = to - 1; dirty |= !in.isEmpty();
            if (st.samples.size() > MAX) st.samples.subList(0, st.samples.size() - MAX).clear();
        }
    }
    /**
     * f: 0 to 1 through the hours. Rain and snow are the hour's own (their sum stays right), the rest runs from hour
     * to hour.
     */
    private static float[] pastSample(List<dev.mcweather.link.SnowMap.Hour> h, double f, BlockPos pos) {
        double x = pos.getX() + 0.5, z = pos.getZ() + 0.5, q = Math.max(0, Math.min(h.size() - 1e-6, f * h.size())), m = Math.max(0, Math.min(h.size() - 1, q - 0.5));
        int i = (int) m, j = Math.min(h.size() - 1, i + 1); float w = (float) (m - i); var a = h.get(i).g(); var b = h.get(j).g(); var c = h.get((int) q).g();
        float nan = Float.NaN, el = c.sample("elev", x, z), t = mix(a, b, w, "t2", x, z) - 273.15f, wx = mix(a, b, w, "wx", x, z), wz = mix(a, b, w, "wz", x, z);
        if (!Float.isFinite(t) || !Float.isFinite(wx) || !Float.isFinite(wz)) return null;
        if (Float.isFinite(el)) t -= 0.0065f * (float) Math.max(-1500, Math.min(1500, (pos.getY() - dev.mcweather.link.WorldScale.sea()) * dev.mcweather.link.WorldScale.k - el));
        float dir = (float) ((Math.toDegrees(Math.atan2(-wx, wz)) + 360) % 360), r = Math.max(0, c.sample("rain", x, z)), s = Math.max(0, c.sample("snow", x, z));
        return new float[]{t, nan, nan, nan, (float) Math.hypot(wx, wz), dir, nan, r, s, nan, nan, t};
    }
    private static float mix(WeatherState.Grid a, WeatherState.Grid b, float w, String k, double x, double z) { return a.sample(k, x, z) * (1 - w) + b.sample(k, x, z) * w; }

    /**
     * A gauge, not a glance: rain and snow are what fell since the last reading (from the model's own sum), as mm/h.
     * The rate of the last minute alone, read every one to two minutes, missed showers in between: 1.1 of 1.45 mm.
     */
    private static void gauge(WeatherState.Snapshot snap, BlockPos pos, Station st, long now, float[] v) {
        if (snap.receivedNanos() < nightNanos) { st.acc = Float.NaN; return; }
        double x = pos.getX() + 0.5, z = pos.getZ() + 0.5;
        WeatherState.Grid g = snap.at(x, z);
        float a = g == null ? Float.NaN : g.sample("acc", x, z), a0 = st.acc; long dt = now - st.accT;
        st.acc = a; st.accT = now;
        if (!(a >= a0) || dt < 1 || dt > 200) return;
        float r = g.sample("rain", x, z), s = g.sample("snow", x, z), p = Math.max(0, r) + Math.max(0, s);
        float fell = (a - a0) * 1000f / dt;                              // mm/h over the interval (1000 ticks an hour)
        if (!(p == p) || fell > 400) return;
        if (st.place.isEmpty() || v[7] + v[8] > 0) {
            float k = p > 0.05f ? Math.min(2f, (v[7] + v[8]) / p) : 1f, sf = v[7] + v[8] > 0 ? v[8] / (v[7] + v[8]) : v[0] < 0.5f ? 1f : 0f;
            v[7] = fell * k * (1 - sf); v[8] = fell * k * sf;
        }
    }

    private static float[] sample(WeatherState.Snapshot snap, ServerLevel lvl, BlockPos pos, Station st) {
        double x = pos.getX() + 0.5, z = pos.getZ() + 0.5;
        WeatherState.Grid g = snap.at(x, z);
        if (g == null) return null;
        var here = dev.mcweather.micro.Micro.at(g, lvl, x, z);
        float wx = here.wx, wz = here.wz;
        // the station's own spot: sheltered in a canyon or behind a ridge, faster on a crest (Lee, loaded ground
        // only)
        float lee = Float.isFinite(wx) && Float.isFinite(wz)
                ? dev.mcweather.wind.Lee.factor(dev.mcweather.wind.WindDamage.heights(lvl), x, z, wx, wz) : 1f;
        float dir = (float) ((Math.toDegrees(Math.atan2(-wx, wz)) + 360) % 360);
        float t = here.t, td = here.td, rh = here.rh, cover = here.cover, out = t;
        float rain = Math.max(0, here.rain), snow = Math.max(0, here.snow), speed = (float) Math.hypot(wx, wz), calm = 1;
        StationNoise.In in = null;
        if (dev.mcweather.Keys.there(lvl, pos)) {
            var r = dev.mcweather.body.Hearth.station(lvl, pos, t, rh, td, speed, cover);
            t = r.t(); td = r.dew(); rh = r.rh(); calm = r.wind(); st.place = r.text();
            if (!r.roofed()) lee = (float) dev.mcweather.wind.Cover.with(lee, dev.mcweather.wind.Cover.share(lvl, x, pos.getY() + 1.5, z, wx, wz));
            if (r.roofed()) rain = snow = 0;
            if (r.indoors()) in = new StationNoise.In(r.ach(), r.fire());
        } else if (!st.place.isEmpty()) return null;
        float[] v = {t, td, rh, g.sample("mslp", x, z), speed * lee * calm, dir, here.gust * dev.mcweather.wind.Lee.gust(lee) * calm,
                rain, snow, cover, g.sample("ltg", x, z), out};
        StationNoise.apply(v, pos.asLong(), lvl.getDayTime(), dev.mcweather.body.Hearth.sun(lvl, Float.isFinite(cover) ? cover : 0.5), in);
        return v;
    }

    /**
     * The weather of a station the local model does not reach, from the synoptic maps (cells of 25-50 km); null
     * beyond those too.
     */
    private static float[] wideSample(BlockPos pos) {
        double x = pos.getX() + 0.5, z = pos.getZ() + 0.5; WeatherState.Grid g = WeatherState.synoptic;
        if (g == null || !g.contains(x, z)) g = WeatherState.world;
        if (g == null || !g.contains(x, z)) return null;
        float t = g.sample("t2", x, z) - 273.15f, rh = g.sample("rh2", x, z), wx = g.sample("wx", x, z), wz = g.sample("wz", x, z), p = Math.max(0, g.sample("rain", x, z));
        if (!Float.isFinite(t) || !Float.isFinite(rh) || !Float.isFinite(wx)) return null;
        float land = g.fields().containsKey("land") ? Math.max(0, g.sample("land", x, z)) : 0, up = (pos.getY() - 63) * (float) dev.mcweather.link.WorldScale.h - land;
        t -= 0.0065f * Math.max(-2000, Math.min(4000, up));                            // the maps know the land's rough height only
        double a = Math.log(Math.max(1, Math.min(100, rh)) / 100) + 17.67 * t / (t + 243.5); float td = (float) (243.5 * a / (17.67 - a)), nan = Float.NaN;
        float dir = (float) ((Math.toDegrees(Math.atan2(-wx, wz)) + 360) % 360);
        return new float[]{t, td, rh, g.sample("mslp", x, z), (float) Math.hypot(wx, wz), dir, nan, t < 0.5f ? 0 : p, t < 0.5f ? p : 0, nan, nan, t};
    }

    private static Path file(MinecraftServer server) { return server.getWorldPath(LevelResource.ROOT).resolve("arwenweather_stations.json"); }

    public static synchronized void load(MinecraftServer server) {
        STATIONS.clear(); dirty = false; saveTick = 0; nightFrom = nightTo = 0; nightNanos = Long.MIN_VALUE;
        Path f = file(server);
        if (!Files.exists(f)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(f)).getAsJsonObject();
            for (var el : root.getAsJsonArray("stations")) {
                JsonObject o = el.getAsJsonObject();
                Station st = new Station(); if (o.has("name")) st.name = o.get("name").getAsString();
                for (var se : o.getAsJsonArray("samples")) {
                    JsonArray a = se.getAsJsonArray();
                    float[] v = new float[NF];
                    for (int i = 0; i < NF; i++) v[i] = i + 1 < a.size() && !a.get(i + 1).isJsonNull() ? a.get(i + 1).getAsFloat() : Float.NaN;
                    st.samples.add(new Sample(a.get(0).getAsLong(), v));
                }
                if (!st.samples.isEmpty()) st.last = st.samples.get(st.samples.size() - 1).t();
                STATIONS.put(BlockPos.asLong(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt()), st);
            }
            ArwenWeather.LOG.info("weather stations: loaded {}", STATIONS.size());
        } catch (Exception e) {
            ArwenWeather.LOG.warn("weather stations: could not read {}: {}", f, e.toString());
        }
    }

    public static synchronized void save(MinecraftServer server) {
        JsonArray arr = new JsonArray();
        for (var e : STATIONS.entrySet()) {
            BlockPos p = BlockPos.of(e.getKey());
            JsonObject o = new JsonObject(); o.addProperty("x", p.getX()); o.addProperty("y", p.getY()); o.addProperty("z", p.getZ()); if (!e.getValue().name.isEmpty()) o.addProperty("name", e.getValue().name);
            JsonArray ss = new JsonArray();
            for (Sample s : e.getValue().samples) {
                JsonArray a = new JsonArray(); a.add(s.t());
                for (float f : s.v()) { if (Float.isFinite(f)) a.add(Math.round(f * 100) / 100.0); else a.add((String) null); }
                ss.add(a);
            }
            o.add("samples", ss); arr.add(o);
        }
        JsonObject root = new JsonObject(); root.addProperty("version", 1); root.addProperty("fields", String.join(",", NAMES)); root.add("stations", arr);
        Path f = file(server);
        try {
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, new Gson().toJson(root));
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            dirty = false;
        } catch (Exception ex) {
            ArwenWeather.LOG.warn("weather stations: could not write {}: {}", f, ex.toString());
        }
    }
}
