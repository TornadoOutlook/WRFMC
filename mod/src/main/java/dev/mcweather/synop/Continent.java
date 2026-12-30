package dev.mcweather.synop;

import dev.mcweather.ArwenWeather;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

/**
 * The world type "ArWen": Terrain Diffusion's terrain on a continent of real size, the one the large-scale weather
 * runs over. Worlds of this type carry their own noise settings (a copy of Terrain Diffusion's, MIT), so level.dat
 * tells them apart for good.
 */
public final class Continent {
    private Continent() {}
    public static final ResourceKey<NoiseGeneratorSettings> SETTINGS = ResourceKey.create(Registries.NOISE_SETTINGS, Identifier.fromNamespaceAndPath("arwenweather", "arwen"));
    private static final String P = "com.github.xandergos.terraindiffusionmc.";
    private static volatile double lat = 37;
    private static volatile int version = Land.NEWEST;
    private static volatile int[] sliders = Land.STD;
    /** Land.north and south of this world. */
    private static volatile int[] from = {Land.FROM, Land.FROM};
    public static volatile int[] next = Land.STD;
    /** Latitude picked on that screen; NaN: not touched, the Environment setting counts. */
    public static volatile double nextLat = Double.NaN;
    private static volatile int nextVersion = Land.NEWEST;
    public static int versionForNew() { return java.util.Arrays.equals(next, Land.STD) ? nextVersion : Land.NEWEST; }
    /** A fresh world creation screen: standard sliders, latitude from the settings. */
    public static void fresh() { next = Land.STD; nextLat = Double.NaN; nextVersion = Land.NEWEST; }
    /**
     * "Re-Create": sliders and latitude of the world in this folder. False: a world of another type, nothing changes.
     */
    public static boolean copyFrom(java.nio.file.Path world) {
        java.nio.file.Path f = world.resolve("arwen_continent.properties");
        if (!java.nio.file.Files.exists(f)) return false;
        java.util.Properties p = new java.util.Properties();
        try (var r = java.nio.file.Files.newBufferedReader(f)) {
            p.load(r);
            double v = Double.parseDouble(p.getProperty("latitude", "37"));
            next = parse(p.getProperty("sliders", "")); nextLat = v;
            nextVersion = Math.max(1, Math.min(Land.NEWEST, Integer.parseInt(p.getProperty("land", "1").trim())));
            Spawn.read(p.getProperty("spawn", ""));
        } catch (java.io.IOException | RuntimeException e) { ArwenWeather.LOG.warn("land sliders of {} not read", world, e); }
        return true;
    }
    /**
     * Somewhere on land in this world, not at the shore, on a high summit or in eternal frost: block x, z. Null in
     * worlds of any other type.
     */
    static int[] randomLand(java.util.random.RandomGenerator r) {
        Land l = land; if (l == null) return null;
        double c = Land.L / Land.N;
        for (int i = 0; i < 4000; i++) {
            double x = (r.nextDouble() - 0.5) * Land.L, y = (r.nextDouble() - 0.5) * Land.L, e = l.at(l.elev, x, y);
            if (e < 30 || e > 1800 || i < 3000 && Steer.seaLevelT(l, lat, x, y) - 6.5e-3 * e < 0) continue;
            boolean dry = true;
            for (int a = -1; a <= 1 && dry; a++) for (int b = -1; b <= 1; b++) if (l.at(l.elev, x + a * c, y + b * c) <= 5) { dry = false; break; }
            if (dry) return new int[]{(int) Math.round(x / 5), (int) Math.round(-y / 5)};      // 5 m a block, z runs south
        }
        return null;
    }
    /** The latitude the next new world gets. */
    public static double latitudeForNew() {
        double v = nextLat; if (Double.isNaN(v)) v = ArwenWeather.env().get("lat") instanceof Number n ? n.doubleValue() : 37;
        return Math.max(30, Math.min(65, v));
    }
    /** A world of this type keeps its own latitude for weather and sun too, whatever the setting says. */
    public static double latitude(double setting) { return land != null ? lat : setting; }
    /** Blocks per 30 m pixel: 5 m per block. */
    private static final int SCALE = 6;
    /** The running world's land; null in worlds of any other type. */
    public static volatile Land land;
    private static String was = "";

    /** Before the levels load: Terrain Diffusion asks for its rough map as soon as they do. */
    public static void starting(MinecraftServer s) {
        boolean on = false;
        try {
            LevelStem o = s.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).getValue(LevelStem.OVERWORLD);
            on = o != null && o.generator() instanceof NoiseBasedChunkGenerator g && g.generatorSettings().is(SETTINGS);
        } catch (RuntimeException e) { ArwenWeather.LOG.warn("world type unknown", e); }
        long seed = s.getWorldData().worldGenOptions().seed();
        if (on) lat = latitude(s);
        Land n = on ? new Land(seed, version, sliders) : null; if (n != null) { n.north = from[0]; n.south = from[1]; } land = n;
        try {
            if (on) {
                if (!s.getWorldData().overworldData().isInitialized())
                    Class.forName(P + "world.WorldScaleSelectionState").getMethod("setPendingScale", int.class).invoke(null, SCALE);
                ArwenWeather.LOG.info("ArWen world: continents {} of seed {}, {} N in the middle", tag(), seed, lat);
            }
            if (!weatherTag().equals(was)) forget(seed);
        } catch (ReflectiveOperationException e) { ArwenWeather.LOG.error("Terrain Diffusion not reached", e); }
        was = weatherTag();
    }

    /** What tells this world's ground from another world's of the same seed; empty in worlds of any other type. */
    public static String tag() {
        Land l = land; if (l == null) return "";
        String t = String.format(java.util.Locale.ROOT, "arwen%d_%.0f", l.version, lat);
        int[] p = l.p[9] == 100 ? java.util.Arrays.copyOf(l.p, 9) : l.p;
        return java.util.Arrays.equals(l.p, Land.STD) ? t : t + "_" + join(p, "x");
    }
    public static String weatherTag() { Land l = land; return l == null ? "" : tag() + "_c2" + (l.north == Land.FROM && l.south == Land.FROM ? "" : "n" + l.north + "s" + l.south); }
    private static final int CLEAR = 500;
    /** {north, south}: Land.north and south for a world from before the climate by latitude. */
    static int[] startOf(String[] regions) {
        int n = Land.FROM, s = Land.FROM;
        for (String r : regions == null ? new String[0] : regions) {
            String[] q = r.split("\\.");
            try {
                if (q.length != 4 || !q[3].equals("mca")) continue;
                double a = Long.parseLong(q[2]) * 512 * 0.005, b = a + 512 * 0.005;      // km south, 5 m a block
                n = Math.max(n, (int) Math.ceil(-a) + CLEAR);
                s = Math.max(s, (int) Math.ceil(b) + CLEAR);
            } catch (NumberFormatException e) { /* not a region */ }
        }
        return new int[]{n, s};
    }
    private static boolean climate(MinecraftServer s, java.util.Properties p) {
        if (p.getProperty("climate", "1").trim().equals("1")) {
            from = startOf(s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("region").toFile().list());
            p.setProperty("climate", "2"); p.setProperty("climateFrom", from[0] + "," + from[1]);
            ArwenWeather.LOG.info("climate by latitude from {} km north and {} km south", from[0], from[1]);
            return true;
        }
        String[] q = p.getProperty("climateFrom", Land.FROM + "," + Land.FROM).split(",");
        from = new int[]{Math.max(Land.FROM, Integer.parseInt(q[0].trim())), Math.max(Land.FROM, Integer.parseInt(q[1].trim()))};
        return false;
    }
    private static String join(int[] p, String by) { return java.util.Arrays.stream(p).mapToObj(Integer::toString).collect(java.util.stream.Collectors.joining(by)); }
    private static int[] parse(String s) {
        try { return Land.clamp(java.util.Arrays.stream(s.split(",")).mapToInt(v -> Integer.parseInt(v.trim())).toArray()); } catch (RuntimeException e) { return Land.STD; }
    }

    private static double latitude(MinecraftServer s) {
        java.nio.file.Path f = s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("arwen_continent.properties");
        java.util.Properties p = new java.util.Properties();
        try {
            if (java.nio.file.Files.exists(f)) {
                try (var r = java.nio.file.Files.newBufferedReader(f)) { p.load(r); }
                version = Math.max(1, Math.min(Land.NEWEST, Integer.parseInt(p.getProperty("land", "1").trim())));
                sliders = parse(p.getProperty("sliders", ""));
                if (climate(s, p)) {
                    try (var w = java.nio.file.Files.newBufferedWriter(f)) { p.store(w, "ArWen world: do not change, the terrain follows from it"); }
                }
                return Math.max(30, Math.min(65, Double.parseDouble(p.getProperty("latitude", "37"))));
            }
            double v = !s.getWorldData().overworldData().isInitialized() ? latitudeForNew() : 37;
            version = s.getWorldData().overworldData().isInitialized() ? Land.NEWEST : versionForNew(); sliders = Land.clamp(next); climate(s, p);
            p.setProperty("latitude", Double.toString(v)); p.setProperty("land", Integer.toString(version)); p.setProperty("sliders", join(sliders, ",")); p.setProperty("spawn", Spawn.text());
            java.nio.file.Files.createDirectories(f.getParent());
            try (var w = java.nio.file.Files.newBufferedWriter(f)) { p.store(w, "ArWen world: do not change, the terrain follows from it"); }
            return v;
        } catch (java.io.IOException | RuntimeException e) { ArwenWeather.LOG.warn("latitude of the continent: 37 used", e); return 37; }
    }

    /** Terrain Diffusion keeps its maps between worlds of one seed: another kind of world needs new ones. */
    private static void forget(long seed) throws ReflectiveOperationException {
        Class<?> c;
        try { c = Class.forName(P + "pipeline.LocalTerrainProvider"); } catch (ClassNotFoundException e) { return; }
        var f = c.getDeclaredField("INSTANCE"); f.setAccessible(true);
        if (f.get(null) != null) c.getMethod("changeSeedFromExplorer", long.class).invoke(null, ~seed);
    }

    /** From WorldPipelineMixin: heights for the game, the weather model and the maps all come through there. */
    public static void rugged(float[] h, int i1, int j1, int i2, int j2) {
        Land l = land;
        if (l == null || h == null || h.length != (i2 - i1) * (j2 - j1)) return;
        if (l.p[9] != 100) Steer.rugged(l, l.p[9] / 100.0, h, i1, j1, i2, j2);
        Steer.dryLand(l, h, i1, j1, i2, j2);
    }

    /**
     * From BiomeClassifierMixin: how much steeper than usual the ground may be before it is bare rock. More
     * ruggedness would else take the woods off every slope.
     */
    public static float slopes() {
        Land l = land; return l == null || l.p[9] <= 100 ? 1 : (float) Math.pow(l.p[9] / 100.0, 1.3);
    }

    /** From SyntheticMapFactoryMixin, on Terrain Diffusion's own thread. */
    public static void steer(float[][][] map, int x1, int y1) {
        Land l = land;
        if (l != null && map != null && map.length >= 5 && map[0].length > 0) Steer.apply(l, lat, map, x1, y1);
    }
}
