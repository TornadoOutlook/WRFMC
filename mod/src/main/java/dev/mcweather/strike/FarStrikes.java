package dev.mcweather.strike;

import dev.mcweather.ArwenWeather;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Ground strikes further away than the bolts the server spawns. */
public final class FarStrikes {
    private FarStrikes() {}

    private record Due(int x, int z, float kA, float rain, long day) {}
    public record Done(int x, int z, float kA, Strikes.Strike at) {}
    /** Set by the client, for the map's details; called on the server thread. */
    public static volatile Consumer<Done> told = d -> {};

    private static final int CAP = 20000, PER_TICK = 2;
    private static final long LATE = 400;                                 // ticks of day time, 24 game minutes
    private static final ConcurrentLinkedQueue<Due> NEW = new ConcurrentLinkedQueue<>();
    private static final Map<Long, List<Due>> WAIT = new LinkedHashMap<>();
    private static final ArrayDeque<Due> READY = new ArrayDeque<>();
    private static int waiting, tick;
    private static boolean dirty;

    /** Any thread. */
    public static void add(double x, double z, float kA, float rainMmH) {
        if (StrikeDamage.enabled) NEW.add(new Due((int) Math.floor(x), (int) Math.floor(z), kA, Float.isFinite(rainMmH) ? Math.max(0, rainMmH) : 0, Long.MIN_VALUE));
    }
    public static int waiting() { return waiting; }

    /** The strike looks for its target up to 48 blocks around, and the work reaches 16 more. */
    private static boolean ready(ServerLevel l, int x, int z) {
        for (int a = -2; a <= 2; a++) for (int b = -2; b <= 2; b++) if (l.getChunkSource().getChunkNow((x >> 4) + a, (z >> 4) + b) == null) return false;
        return true;
    }

    private static void put(Due d) {
        WAIT.computeIfAbsent(ChunkPos.asLong(d.x >> 4, d.z >> 4), k -> new ArrayList<>()).add(d); waiting++; dirty = true;
        while (waiting > CAP) { var it = WAIT.entrySet().iterator(); waiting -= it.next().getValue().size(); it.remove(); }
    }

    public static void tick(MinecraftServer s) {
        ServerLevel l = s.overworld(); long now = l.getDayTime();
        for (Due d; (d = NEW.poll()) != null; ) { d = new Due(d.x, d.z, d.kA, d.rain, now); if (ready(l, d.x, d.z)) READY.add(d); else put(d); }
        if (++tick % 20 == 0 && !WAIT.isEmpty()) for (var it = WAIT.entrySet().iterator(); it.hasNext() && READY.size() < 200; ) {
            var e = it.next();
            if (l.getChunkSource().getChunkNow(ChunkPos.getX(e.getKey()), ChunkPos.getZ(e.getKey())) == null) continue;
            Due f = e.getValue().get(0); if (!ready(l, f.x, f.z)) continue;
            READY.addAll(e.getValue()); waiting -= e.getValue().size(); it.remove(); dirty = true;
        }
        for (int i = 0; i < PER_TICK && !READY.isEmpty(); i++) {
            Due d = READY.poll();
            if (!ready(l, d.x, d.z)) { put(d); continue; }
            Strikes.Strike r = Strikes.hit(l, d.x, d.z, d.rain, d.kA, false, true, now < d.day || now - d.day > LATE);
            if (r != null) told.accept(new Done(d.x, d.z, d.kA, r));
        }
        if (tick % 6000 == 0 && dirty) save(s);
    }

    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("arwenweather_strikes.dat"); }

    public static void load(MinecraftServer s) {
        NEW.clear(); WAIT.clear(); READY.clear(); waiting = 0; Path f = file(s);
        if (Files.exists(f)) try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
            if (in.readInt() == 1) for (int n = in.readInt(); n > 0; n--) put(new Due(in.readInt(), in.readInt(), in.readFloat(), in.readFloat(), in.readLong()));
        } catch (Exception e) { ArwenWeather.LOG.warn("far strikes: could not read {}: {}", f, e.toString()); }
        dirty = false;
    }

    public static void save(MinecraftServer s) {
        for (Due d : READY) put(d);
        READY.clear();
        for (Due d; (d = NEW.poll()) != null; ) put(new Due(d.x, d.z, d.kA, d.rain, s.overworld().getDayTime()));
        if (!dirty) return;
        Path f = file(s), t = f.resolveSibling("arwenweather_strikes.dat.tmp");
        try {
            try (var o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(t))))) {
                o.writeInt(1); o.writeInt(waiting);
                for (var e : WAIT.values()) for (Due d : e) { o.writeInt(d.x); o.writeInt(d.z); o.writeFloat(d.kA); o.writeFloat(d.rain); o.writeLong(d.day); }
            }
            Files.move(t, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING); dirty = false;
        } catch (Exception e) { ArwenWeather.LOG.warn("far strikes: could not write {}: {}", f, e.toString()); }
    }
}
