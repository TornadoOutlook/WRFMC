package dev.mcweather.link;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** TCP client to the ArWen sidecar (in Windows, or in WSL, which forwards localhost). Reconnects every few seconds until stopped. */
public final class SidecarLink {
    private final MinecraftServer server;
    private final String host;
    private final int port;
    private volatile boolean running = true;
    private volatile Socket socket;
    private volatile DataOutputStream out;
    private final ExecutorService terrainPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-terrain"); t.setDaemon(true); return t;
    });
    /** Latest TIME frame, consumed on the server thread. */
    public volatile JsonObject pendingTime;
    private Thread thread;

    public SidecarLink(MinecraftServer server, String host, int port) {
        this.server = server; this.host = host; this.port = port;
    }

    public boolean connected() { return out != null; }

    public void start() {
        thread = new Thread(this::loop, "arwen-link");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        DataOutputStream o = out;
        if (o != null) {
            try { synchronized (this) { Frames.writeJson(o, Frames.BYE, Map.of()); } } catch (IOException ignored) {}
        }
        closeSocket();
        terrainPool.shutdownNow();
    }

    private void closeSocket() {
        Socket s = socket;
        out = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    public void send(int type, Object obj) {
        DataOutputStream o = out;
        if (o == null) return;
        try {
            synchronized (this) { Frames.writeJson(o, type, obj); }
        } catch (IOException e) {
            closeSocket();
        }
    }

    private void loop() {
        long backoff = 2000;
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 3000);
                s.setTcpNoDelay(true);
                socket = s;
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20));
                out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 20));
                WeatherState.status = "connected";
                ArwenWeather.LOG.info("ArWen sidecar connected at {}:{}", host, port);
                ArwenWeather.onConnected(this);
                backoff = 2000;
                while (running) handle(Frames.read(in));
            } catch (IOException e) {
                if (running && out != null) ArwenWeather.LOG.warn("ArWen link lost: {}", e.toString());
            } catch (RuntimeException e) {
                ArwenWeather.LOG.error("ArWen link error", e);
            } finally {
                out = null; socket = null;
                if (running) WeatherState.status = "not connected (start the sidecar)";
            }
            if (!running) break;
            try { Thread.sleep(backoff); } catch (InterruptedException e) { break; }
            backoff = Math.min(backoff * 2, 15000);
        }
    }

    private void handle(Frames.Frame f) throws IOException {
        switch (f.type()) {
            case Frames.TERRAIN_REQ -> {
                JsonObject req = f.json(); DataOutputStream to = out;
                terrainPool.submit(() -> answerTerrain(req, to));
            }
            case Frames.TIME -> {
                JsonObject t = f.json();
                pendingTime = t;
                if (t.has("iso")) WeatherState.modelTime = t.get("iso").getAsString();
                JsonElement a = t.get("achieved");
                WeatherState.achieved = a == null || a.isJsonNull() ? Double.NaN : a.getAsDouble();
                JsonElement sp = t.get("speed");
                WeatherState.targetSpeed = sp == null || sp.isJsonNull() ? Double.NaN : sp.getAsDouble();
                if (t.has("ticks")) clockSample(t.get("ticks").getAsDouble());
            }
            case Frames.FIELDS -> { if (running) { var n = toSnapshot(Frames.decodeBinary(f.payload())); if (running) WeatherState.latest = n; } }
            case Frames.STATUS -> {
                JsonObject st = f.json();
                String s = st.get("state").getAsString();
                if (st.has("error")) s += ": " + st.get("error").getAsString();
                if (st.has("mode")) WeatherState.mode = st.get("mode").getAsString();
                if (st.has("fresh") && st.get("fresh").getAsBoolean()) WeatherState.weatherNo++;
                String prev = WeatherState.status;
                WeatherState.status = s;
                ArwenWeather.LOG.info("ArWen status {}", st);
                announce(st, s, prev);
            }
            case Frames.PAST -> past(Frames.decodeBinary(f.payload()));
            case Frames.PROBE -> WeatherState.probe = toProbe(f.json());
            case Frames.BYE -> throw new IOException("sidecar said bye");
            default -> ArwenWeather.LOG.debug("ignored frame {}", f.type());
        }
    }

    /** (wall nanos, unwrapped model seconds) of recent TIME frames, for {@link WeatherState#rateNow}. */
    private final java.util.ArrayDeque<double[]> clock = new java.util.ArrayDeque<>();
    private double lastTicks = Double.NaN, modelSec = 0;

    private void clockSample(double ticks) {
        long now = System.nanoTime();
        if (!Double.isNaN(lastTicks)) {
            double d = ticks - lastTicks;
            if (d < -12000) d += 24000;
            double dt = clock.isEmpty() ? 1 : (now - clock.peekLast()[0]) * 1e-9;
            double tgt = Double.isFinite(WeatherState.targetSpeed) ? WeatherState.targetSpeed : 24;
            // clock set (rebuild, /time) or backwards: start a fresh window
            if (d < 0 || d * 3.6 > Math.max(dt, 0.1) * tgt * 4 + 60) { clock.clear(); modelSec = 0; }
            else modelSec += d * 3.6;                          // 1 tick = 86400 / 24000 s
        }
        lastTicks = ticks;
        clock.addLast(new double[]{now, modelSec});
        while (clock.size() > 2 && (now - clock.peekFirst()[0]) * 1e-9 > 3.0) clock.removeFirst();
        double[] a = clock.peekFirst(), b = clock.peekLast();
        double span = (b[0] - a[0]) * 1e-9;
        WeatherState.rateNow = clock.size() >= 2 && span > 0.4 ? (b[1] - a[1]) / span : Double.NaN;
        WeatherState.lastTimeNanos = now;
    }

    private long buildT0 = 0;

    /** Model state changes as a grey chat line for every player ("building", "finished", errors). */
    private void announce(JsonObject st, String s, String prev) {
        String state = st.get("state").getAsString();
        if (s.equals(prev) && !state.equals("building")) return;
        String msg; ChatFormatting col = ChatFormatting.GRAY;
        switch (state) {
            case "building" -> {
                buildT0 = System.nanoTime();
                msg = "building the model" + (st.has("dx_inner") ? String.format(" (%.0f m grid)", st.get("dx_inner").getAsDouble()) : "") + "...";
            }
            case "running" -> {
                double sec = buildT0 > 0 ? (System.nanoTime() - buildT0) / 1e9 : Double.NaN;
                buildT0 = 0;
                msg = "finished building" + (Double.isNaN(sec) ? "" : String.format(" in %.0f s", sec)) + ", model running";
                col = ChatFormatting.GREEN;
            }
            case "waiting_for_gpu" -> msg = "waiting for the GPU...";
            case "model_error" -> { msg = "model error: " + (st.has("error") ? st.get("error").getAsString() : "?") + " (retrying)"; col = ChatFormatting.RED; }
            case "stopped" -> { msg = "model stopped" + (st.has("error") ? ": " + st.get("error").getAsString() : ""); col = ChatFormatting.RED; }
            default -> msg = state.replace('_', ' ');
        }
        Component c = Component.literal("[ArWen] ").withStyle(ChatFormatting.DARK_AQUA)
                .append(Component.literal(msg).withStyle(col));
        server.execute(() -> server.getPlayerList().broadcastSystemMessage(c, false));
    }

    /** to: the connection that asked. */
    private void answerTerrain(JsonObject req, DataOutputStream to) {
        if (to == null || to != out) return;
        try {
            ServerLevel level = server.overworld();
            // sidecar speaks model metres; the samplers work in blocks
            double h = WorldScale.h;
            for (String k : new String[]{"x0", "z0", "dx"}) req.addProperty(k, req.get(k).getAsDouble() / h);
            TerrainSampler.Result r = WorldScale.td ? TdSampler.sample(level, req) : TerrainSampler.sample(level, req);
            ArwenWeather.LOG.info("ArWen terrain {}x{} samples in {} ms", r.side(), r.side(), r.head().get("ms"));
            DataOutputStream o = out;
            if (o == null || o != to) return;
            int[] shape = {r.side(), r.side()};
            List<String> names = new java.util.ArrayList<>(List.of("ground", "surface", "biome"));
            List<short[]> data = new java.util.ArrayList<>(List.of(r.ground(), r.surface(), r.biome()));
            List<Boolean> uns = new java.util.ArrayList<>(List.of(false, false, true));
            for (var e : r.climate().entrySet()) { names.add(e.getKey()); data.add(e.getValue()); uns.add(false); }
            List<int[]> shapes = java.util.Collections.nCopies(names.size(), shape);
            synchronized (this) { Frames.writeShorts(o, Frames.TERRAIN, r.head(), names, data, shapes, uns); }
        } catch (Exception e) {
            ArwenWeather.LOG.error("terrain sampling failed", e);
            Throwable c = e; while (c.getCause() != null) c = c.getCause();
            JsonObject head = new JsonObject();
            head.add("id", req.get("id"));
            head.addProperty("error", (c.getClass().getSimpleName() + ": " + c.getMessage()));
            DataOutputStream o = out;
            if (o != null && o == to) try {
                synchronized (this) { Frames.writeShorts(o, Frames.TERRAIN, head, List.of(), List.of(), List.of(), List.of()); }
            } catch (IOException x) { closeSocket(); }
        }
    }

    private static float[] floats(JsonObject o, String k) {
        var a = o.getAsJsonArray(k); float[] f = new float[a.size()];
        for (int i = 0; i < f.length; i++) f[i] = a.get(i).getAsFloat();
        return f;
    }

    /** Sidecar profile (metres, model north = +v) -> blocks and Minecraft axes (+z south). */
    private static WeatherState.Probe toProbe(JsonObject o) {
        int id = o.has("id") && !o.get("id").isJsonNull() ? o.get("id").getAsInt() : 0;
        double hs = WorldScale.h, k = WorldScale.k;
        if (!o.get("ok").getAsBoolean())
            return WeatherState.Probe.note(id, Double.NaN, Double.NaN, o.get("error").getAsString());
        float[] hgt = floats(o, "height"), v = floats(o, "v"), y = new float[hgt.length];
        double sea = WeatherState.latest != null ? WeatherState.latest.seaY() : 63;
        for (int i = 0; i < y.length; i++) { y[i] = (float) (sea + hgt[i] / k); v[i] = -v[i]; }
        JsonObject q = o.getAsJsonObject("q");
        float[] cloud = new float[hgt.length], precip = new float[hgt.length];
        for (String c : new String[]{"qc", "qi"}) if (q.has(c)) { float[] a = floats(q, c); for (int i = 0; i < a.length; i++) cloud[i] += a[i]; }
        for (String c : new String[]{"qr", "qs", "qg"}) if (q.has(c)) { float[] a = floats(q, c); for (int i = 0; i < a.length; i++) precip[i] += a[i]; }
        return new WeatherState.Probe(id, o.get("x").getAsDouble() / hs, o.get("z").getAsDouble() / hs, true, "",
                o.get("grid").getAsInt(), o.get("dx").getAsDouble(), sea + o.get("ground").getAsDouble() / k,
                y, hgt, floats(o, "p"), floats(o, "temp"), floats(o, "dew"), floats(o, "rh"), floats(o, "u"), v, cloud, precip);
    }

    /** The ground's fields: heights and, in worlds of type ArWen, the climate zones (koppen). */
    private static Map<String, float[]> zones(float[] h, Frames.Array k) {
        if (k == null || k.b() == null || k.b().length != h.length) return Map.of("h", h);
        float[] f = new float[h.length]; for (int i = 0; i < f.length; i++) f[i] = k.b()[i];
        return Map.of("h", h, "koppen", f);
    }

    /** The hours the player slept through, one grid each: lying snow and drifts, soil and rivers go through them. */
    private static void past(Frames.Binary b) {
        JsonObject h = b.head(); double hs = WorldScale.h, H = h.get("hours").getAsDouble(); int steps = h.get("steps").getAsInt();
        java.util.List<WeatherState.Grid> l = new java.util.ArrayList<>();
        for (int i = 0; i < steps; i++) {
            Map<String, float[]> f = new HashMap<>(); String pre = i + ":";
            b.arrays().forEach((k, v) -> { if (v.f() != null && (k.startsWith(pre) || k.equals("elev"))) f.put(k.substring(k.indexOf(':') + 1), v.f()); });
            float[] t2 = f.get("t2"); if (t2 == null) continue;
            float[] sk = new float[t2.length]; for (int q = 0; q < sk.length; q++) sk[q] = t2[q] - 273.15f;
            f.put("tsk", sk);
            l.add(new WeatherState.Grid(1, h.get("n").getAsInt(), h.get("dx").getAsDouble() / hs, h.get("x0").getAsDouble() / hs, h.get("z0").getAsDouble() / hs, f, null));
        }
        for (WeatherState.Grid g : l) { SnowMap.PAST.add(new SnowMap.Hour(g, H)); dev.mcweather.river.Rivers.PAST.add(new SnowMap.Hour(g, H)); }
        dev.mcweather.station.StationLog.past(l.stream().map(g -> new SnowMap.Hour(g, H)).toList());
        ArwenWeather.LOG.info("weather of {} h slept through received", String.format(java.util.Locale.ROOT, "%.1f", steps * H));
    }

    private static WeatherState.Snapshot toSnapshot(Frames.Binary b) {
        JsonObject h = b.head();
        if (h.has("column")) {
            JsonObject c = h.getAsJsonObject("column");
            WeatherState.column = new WeatherState.Column(floats(c, "y"), floats(c, "t"), floats(c, "wx"), floats(c, "wz"));
        }
        if (h.has("terr") && b.arrays().get("terr:h") != null && b.arrays().get("terr:h").f() != null) {
            JsonObject t = h.getAsJsonObject("terr"); double hs = WorldScale.h;
            Frames.Array bb = b.arrays().get("terr:b"); WeatherState.Biomes bio = null;
            if (bb != null && bb.b() != null && t.has("biomes")) {
                JsonArray a = t.getAsJsonArray("biomes"); String[] names = new String[a.size()];
                for (int i = 0; i < names.length; i++) names[i] = a.get(i).getAsString();
                bio = new WeatherState.Biomes(bb.b(), names);
            }
            WeatherState.terrainBiomes = bio;
            WeatherState.terrain = new WeatherState.Grid(-2, t.get("n").getAsInt(), t.get("dx").getAsDouble() / hs, t.get("x0").getAsDouble() / hs,
                    t.get("z0").getAsDouble() / hs, zones(b.arrays().get("terr:h").f(), b.arrays().get("terr:k")), null);
        }
        WeatherState.Grid outer = null, inner = null;
        for (JsonElement e : h.getAsJsonArray("domains")) {
            JsonObject d = e.getAsJsonObject();
            int gid = d.get("grid").getAsInt();
            Map<String, float[]> fields = new HashMap<>();
            String prefix = gid + ":";
            b.arrays().forEach((k, v) -> { if (k.startsWith(prefix) && v.f() != null) fields.put(k.substring(prefix.length()), v.f()); });
            double hs = WorldScale.h;
            WeatherState.Vol vol = null;
            Frames.Array va = b.arrays().get(prefix + "cvol");
            if (va != null && va.b() != null && d.has("vol")) {
                JsonObject vh = d.getAsJsonObject("vol");
                int nv = vh.get("nv").getAsInt(), n = d.get("n").getAsInt();
                if (va.b().length == nv * n * n)
                    vol = new WeatherState.Vol(nv, vh.get("a").getAsDouble(), vh.get("c").getAsDouble(),
                            vh.get("lwc_max").getAsDouble(), va.b());
            }
            WeatherState.Grid g = new WeatherState.Grid(gid, d.get("n").getAsInt(), d.get("dx").getAsDouble() / hs,
                    d.get("x0").getAsDouble() / hs, d.get("z0").getAsDouble() / hs, fields, vol);
            if (gid == 0) WeatherState.synoptic = g;
            else if (gid == 9) WeatherState.world = g;
            else if (gid == 1) outer = g; else inner = g;
        }
        return new WeatherState.Snapshot(h.get("t").getAsDouble(), h.get("sea_y").getAsDouble(), h.get("k").getAsDouble(),
                outer, inner, System.nanoTime());
    }
}
