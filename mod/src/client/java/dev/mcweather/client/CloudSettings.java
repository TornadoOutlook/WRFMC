package dev.mcweather.client;

import dev.mcweather.ArwenWeather;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public final class CloudSettings {
    private CloudSettings() {}

    /**
     * Cloud render resolution as a fraction of the window (per axis). The ray march is the heaviest GPU pass, and its
     * cost scales with the pixel count: 0.5 draws a quarter of the pixels and upscales (depth-aware).
     */
    public static final float[] SCALES = {1.0f, 0.75f, 0.5f, 0.35f, 0.25f};
    public static final String[] NAMES = {"Full", "High (75%)", "Medium (50%)", "Low (35%)", "Very low (25%)"};

    public static volatile float cloudScale = 0.35f;
    /**
     * Cloud view distance in blocks. Near clouds keep 8-block detail at any reach; beyond 2 000 blocks coarser rings
     * are added (VolClouds levels), so a longer reach costs some build time and GPU work far out.
     */
    public static final int DIST_MIN = 1000, DIST_MAX = 16000, DIST_STEP = 500, DIST_DEFAULT = 2000;
    public static volatile int cloudDist = DIST_DEFAULT;
    /** Model speed overlay (top right), toggled with its key. */
    public static volatile boolean speedOverlay = false;
    /** White wall inside a cloud or a blizzard (ClientWeather.cloudIn); off keeps the ordinary fog and snow. */
    public static volatile boolean whiteout = true;
    /** Model sky (SkyAtmo) instead of vanilla's flat sky colour. */
    public static volatile boolean realSky = true;
    /** Below full resolution: march a quarter of the cloud pixels per frame and reproject the rest (VolClouds). */
    public static volatile boolean cloudReuse = true;
    /** Falling rain and snow around the camera (PrecipRender); off draws none (rain curtains, haze and sounds stay). */
    public static volatile boolean precipEffect = true;
    public static volatile boolean rainOff = false;
    static int rainMode() { return rainOff ? 2 : precipEffect ? 0 : 1; }
    static void rainMode(int m) { rainOff = m == 2; precipEffect = m == 0; }
    public static volatile boolean innerOnly = false;

    /** Save every map layer as PNG (MapExporter). Interval in model seconds; 0 = every frame the model sends. */
    public static volatile boolean exportMaps = false;
    public static volatile boolean exportInner = false;
    /** Save every sounding picked on the map for SHARPpy (SoundingExporter). */
    public static volatile boolean exportSoundings = false;
    public static final int[] EXPORT_S = {0, 60, 300, 600, 900, 1800, 3600};
    public static volatile int exportEvery = 300;

    /** Environment boosts sent to the model: key, neutral, lowest, highest, step. */
    public record Env(String key, double neutral, double lo, double hi, double step) {}
    public static final Env[] ENV = {
            new Env("temp", 0, -15, 15, 1), new Env("dew", 0, -8, 8, 1),
            new Env("lapse", 0, -2, 2.5, 0.25), new Env("cap", 1, 0, 2.5, 0.1),
            new Env("wind", 1, 0, 2.5, 0.1), new Env("jet", 1, 0, 2.5, 0.1),
            new Env("lat", 45, 30, 65, 1),
            new Env("outer", 256, 160, 352, 16), new Env("inner", 255, 150, 360, 15),   // grid cells per side (600 / 200 m)
            new Env("land", 0, 0, 1, 1),
            new Env("quality", -1, -1, 4, 1)};       // -1: what the graphics card has room for
    /** Names of other mods' shortcuts that {@link MapKey} has moved. */
    static final java.util.Set<String> movedKeys = new java.util.TreeSet<>();
    public static final double[] env = new double[ENV.length];
    static { for (int i = 0; i < ENV.length; i++) env[i] = ENV[i].neutral(); }

    static java.util.Map<String, Object> envMap() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < ENV.length; i++) m.put(ENV[i].key(), env[i]);
        return m;
    }

    /** Snow, floods and storm damage on far terrain (Voxy). */
    public static volatile boolean farWeather = true;
    /** Land beyond chunks and Voxy, out to the edge of the weather model (FarTerrain). */
    public static volatile boolean horizon = true;

    private static Path file() { return FabricLoader.getInstance().getConfigDir().resolve("arwenweather-client.properties"); }

    public static void load() {
        Path f = file();
        if (!Files.exists(f)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f)) {
            p.load(r);
            float s = Float.parseFloat(p.getProperty("cloudResolution", "0.35"));
            cloudScale = Math.max(0.25f, Math.min(1.0f, s));
            String d = p.getProperty("cloudDistance");
            int dist = d != null ? Integer.parseInt(d.trim())
                    : Integer.parseInt(p.getProperty("cloudDistanceTexel", "8").trim()) * 250;
            cloudDist = Math.max(DIST_MIN, Math.min(DIST_MAX, Math.round(dist / (float) DIST_STEP) * DIST_STEP));
            speedOverlay = Boolean.parseBoolean(p.getProperty("speedOverlay", "false"));
            whiteout = Boolean.parseBoolean(p.getProperty("whiteout", "true"));
            realSky = Boolean.parseBoolean(p.getProperty("realSky", "true"));
            cloudReuse = Boolean.parseBoolean(p.getProperty("cloudReuse", "true"));
            rainOff = Boolean.parseBoolean(p.getProperty("rainOff", "false"));
            precipEffect = !rainOff && Boolean.parseBoolean(p.getProperty("rainEffect", "true"));
            dev.mcweather.link.FloodMap.enabled = Boolean.parseBoolean(p.getProperty("flooding", "true"));
            dev.mcweather.link.FloodMap.wreck = Boolean.parseBoolean(p.getProperty("floodDamage", "true"));
            dev.mcweather.micro.Micro.enabled = Boolean.parseBoolean(p.getProperty("localWeather", "true"));
            dev.mcweather.micro.Micro.spacing = Math.max(dev.mcweather.micro.Micro.MIN, Math.min(dev.mcweather.micro.Micro.MAX,
                    Integer.parseInt(p.getProperty("localWeatherBlocks", String.valueOf(dev.mcweather.micro.Micro.DEFAULT)).trim())));
            for (String k : p.getProperty("movedKeys", "").split(",")) if (!k.isBlank()) movedKeys.add(k.trim());
            farWeather = Boolean.parseBoolean(p.getProperty("farWeather", "true"));
            horizon = Boolean.parseBoolean(p.getProperty("horizon", "true"));
            dev.mcweather.Units.fahrenheit = Boolean.parseBoolean(p.getProperty("fahrenheit", "false"));
            exportInner = Boolean.parseBoolean(p.getProperty("exportInnerDomain", "false"));
            exportMaps = Boolean.parseBoolean(p.getProperty("exportMaps", "false"));
            exportSoundings = Boolean.parseBoolean(p.getProperty("exportSoundings", "false"));
            dev.mcweather.wind.WindDamage.enabled = Boolean.parseBoolean(p.getProperty("windDamage", "true"));
            dev.mcweather.hail.HailDamage.enabled = Boolean.parseBoolean(p.getProperty("hailDamage", "true"));
            dev.mcweather.strike.StrikeDamage.enabled = Boolean.parseBoolean(p.getProperty("strikeDamage", "true"));
            exportEvery = Math.max(0, Integer.parseInt(p.getProperty("exportEveryModelSeconds", "300").trim()));
            for (int i = 0; i < ENV.length; i++) {
                double v = Double.parseDouble(p.getProperty("env." + ENV[i].key(), Double.toString(ENV[i].neutral())));
                // up to 1.0.2 Full was also what stood here when nobody had chosen anything
                if (v == 0 && ENV[i].key().equals("quality") && !p.containsKey("qualityAuto")) v = ENV[i].neutral();
                if (Double.isFinite(v)) env[i] = Math.max(ENV[i].lo(), Math.min(ENV[i].hi(), v));
            }
            sunLat();
        } catch (Exception e) { ArwenWeather.LOG.warn("reading {}", f, e); }
    }

    /** The local weather's sun stands where the model's does. */
    private static void sunLat() { for (int i = 0; i < ENV.length; i++) if (ENV[i].key().equals("lat")) dev.mcweather.micro.Micro.lat = env[i]; }

    public static void save() {
        sunLat();
        Properties p = new Properties();
        p.setProperty("cloudResolution", Float.toString(cloudScale));
        p.setProperty("cloudDistance", Integer.toString(cloudDist));
        p.setProperty("speedOverlay", Boolean.toString(speedOverlay));
        p.setProperty("whiteout", Boolean.toString(whiteout));
        p.setProperty("realSky", Boolean.toString(realSky));
        p.setProperty("cloudReuse", Boolean.toString(cloudReuse));
        p.setProperty("rainEffect", Boolean.toString(precipEffect));
        p.setProperty("rainOff", Boolean.toString(rainOff));
        p.setProperty("floodDamage", Boolean.toString(dev.mcweather.link.FloodMap.wreck));
        p.setProperty("flooding", Boolean.toString(dev.mcweather.link.FloodMap.enabled));
        p.setProperty("localWeather", Boolean.toString(dev.mcweather.micro.Micro.enabled));
        p.setProperty("localWeatherBlocks", Integer.toString(dev.mcweather.micro.Micro.spacing));
        p.setProperty("movedKeys", String.join(",", movedKeys));
        p.setProperty("farWeather", Boolean.toString(farWeather));
        p.setProperty("horizon", Boolean.toString(horizon));
        p.setProperty("fahrenheit", Boolean.toString(dev.mcweather.Units.fahrenheit));
        p.setProperty("exportInnerDomain", Boolean.toString(exportInner));
        p.setProperty("exportMaps", Boolean.toString(exportMaps));
        p.setProperty("exportSoundings", Boolean.toString(exportSoundings));
        p.setProperty("windDamage", Boolean.toString(dev.mcweather.wind.WindDamage.enabled));
        p.setProperty("hailDamage", Boolean.toString(dev.mcweather.hail.HailDamage.enabled));
        p.setProperty("strikeDamage", Boolean.toString(dev.mcweather.strike.StrikeDamage.enabled));
        p.setProperty("exportEveryModelSeconds", Integer.toString(exportEvery));
        for (int i = 0; i < ENV.length; i++) p.setProperty("env." + ENV[i].key(), Double.toString(env[i]));
        p.setProperty("qualityAuto", "known");
        try (Writer w = Files.newBufferedWriter(file())) {
            p.store(w, "ArWen Weather client settings. cloudResolution: fraction of the window the clouds are drawn at (1.0, 0.75, 0.5, 0.35, 0.25)");
        } catch (Exception e) { ArwenWeather.LOG.warn("writing {}", file(), e); }
    }

    static int index() {
        int best = 0;
        for (int i = 1; i < SCALES.length; i++) if (Math.abs(SCALES[i] - cloudScale) < Math.abs(SCALES[best] - cloudScale)) best = i;
        return best;
    }

    static int exportIndex() {
        int best = 0;
        for (int i = 1; i < EXPORT_S.length; i++) if (Math.abs(EXPORT_S[i] - exportEvery) < Math.abs(EXPORT_S[best] - exportEvery)) best = i;
        return best;
    }
}
