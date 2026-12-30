package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.micro.Micro;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/** Full-screen map of the model fields. North is up (screen y = world z). */
public class WeatherMapScreen extends Screen {
    private static final int RES = 320;

    enum Layer {
        TEMP("Temp", "Temperature 2 m", "°C", -20, 40, false),
        DEW("Dew point", "Dew point 2 m", "°C", -20, 25, false),
        LOCAL("Local temp", "Local temperature minus the model's", "K", -8, 8, false),
        RH("Humidity", "Relative humidity 2 m", "%", 0, 100, false),
        MSLP("Pressure", "Sea-level pressure", "hPa", 960, 1030, false),
        WIND("Wind 10 m", "Wind 10 m", "m/s", 0, 25, false),
        MAXWIND("Max wind", "Max wind speed or gust 10 m, past 6 h", "m/s", 0, 40, false),
        CWIND("Cloud wind", "Wind at cloud level", "m/s", 0, 40, false),
        W15("Updraft", "Vertical wind 1.5 km up", "m/s", -5, 5, false),
        SPIN("Spin 10 m", "Spin 10 m (+ counterclockwise)", "1/1000 s", -15, 15, false),
        RAIN("Rain rate", "Rain rate", "mm/h", 0, 20, true),
        RADAR("Radar", "Radar reflectivity (max)", "dBZ", 5, 70, true),
        RADAR1("Radar 1 km", "Radar reflectivity 1 km up", "dBZ", 5, 70, true),
        SNOW("Snowfall", "Snowfall rate (10:1 snow)", "cm/h", 0, 5, true),
        ACC("Precip sum", "Precipitation since start or reset", "mm", 0, 50, true),
        CLOUD("Cloud cover", "Cloud cover", "%", 0, 100, true),
        BASE("Cloud base", "Cloud base", "y", 63, 640, true),
        TOP("Cloud top", "Cloud top", "y", 63, 640, true),
        CAPE("CAPE", "Surface CAPE (storm fuel)", "J/kg", 0, 3000, false),
        STP("STP", "Significant tornado parameter", "", 0, 8, false),
        PW("Precip water", "Precipitable water", "mm", 0, 50, false),
        PBL("PBL height", "Boundary layer depth", "m", 0, 3000, false),
        HFX("Heat flux", "Surface heat flux", "W/m²", -100, 400, false),
        TSK("Ground temp", "Ground / sea surface temp", "°C", -20, 40, false),
        SNOWD("Snow depth", "Snow depth (model)", "cm", 0, 100, true),
        SNOWH("Snow height", "Snow on the ground (world, as placed)", "cm", 0, 100, true),
        HAIL("Hail cover", "Accumulated hail cover (world, melts away)", "cm", 0, 20, true),
        FLOOD("Flood depth", "Flood water: depth of streams, floods and ponds", "m", 0, 4, true),
        FLOODV("Flood speed", "Flood water: speed of streams and floods", "m/s", 0, 10, true),
        RIVER("River flow", "Streams: water running past (log scale)", "m³/s", 0, 1000, true),
        KOPPEN("Climate", "Climate zones (Köppen-Geiger)", "", 0, 30, false),
        ELEV("Elevation", "Terrain height", "m", 0, 5000, false),
        SYNOP("Pressure", "Sea-level pressure (3200 km)", "hPa", 950, 1050, false),
        JET500("500 hPa wind", "500 hPa wind and height (3200 km)", "m/s", 0, 60, false),
        // local maps drawn from the synoptic model (its columns, sidecar synmaps.py)
        S_TEMP("Temp", "Temperature 2 m (3200 km)", "°C", -20, 40, false),
        S_DEW("Dew point", "Dew point 2 m (3200 km)", "°C", -20, 25, false),
        S_RH("Humidity", "Relative humidity 2 m (3200 km)", "%", 0, 100, false),
        S_WIND("Wind 10 m", "Wind 10 m (3200 km)", "m/s", 0, 25, false),
        S_CWIND("Cloud wind", "Wind 1.5 km up (3200 km)", "m/s", 0, 40, false),
        S_W15("Updraft", "Vertical wind 1.5 km up (3200 km)", "cm/s", -10, 10, false),
        S_RAIN("Rain", "Rain rate (3200 km)", "mm/h", 0, 5, true),
        S_PW("Precip water", "Precipitable water (3200 km)", "mm", 0, 50, false),
        S_T850("850 hPa temp", "850 hPa temperature (3200 km)", "°C", -40, 40, false),
        S_W850("850 hPa wind", "850 hPa wind (3200 km)", "m/s", 0, 60, false),
        S_THE850("850 theta-e", "850 hPa theta-e: warm + moist air (3200 km)", "K", 250, 380, false),
        S_RH700("700 hPa RH", "700 hPa relative humidity (3200 km)", "%", 0, 100, false),
        S_VORT("500 hPa spin", "500 hPa vorticity and height (3200 km)", "1e-5/s", -40, 55, false),
        S_THICK("Thickness", "1000-500 hPa thickness, pressure (3200 km)", "dam", 490, 590, false),
        S_JET250("250 hPa jet", "250 hPa wind: jet stream (3200 km)", "m/s", 0, 100, false),
        S_FRZ("Freezing lvl", "Height of the freezing level (3200 km)", "m", 0, 6000, false),
        S_CAPE("CAPE surface", "CAPE of surface air (3200 km)", "J/kg", 0, 3000, false),
        S_MLCAPE("CAPE mixed", "CAPE of the mixed lowest 100 hPa (3200 km)", "J/kg", 0, 3000, false),
        S_CIN("Cap (CIN)", "Cap: energy a parcel lacks, CIN (3200 km)", "J/kg", 0, 500, false),
        S_LCL("Cloud base", "Cloud base of mixed air, LCL (3200 km)", "m", 0, 4000, false),
        S_LR75("Lapse mid", "Lapse rate 700-500 hPa (3200 km)", "K/km", 4, 10, false),
        S_LR3("Lapse 0-3 km", "Lapse rate 0-3 km (3200 km)", "K/km", 4, 10, false),
        S_SRH1("SRH 0-1 km", "Storm-relative helicity 0-1 km (3200 km)", "m²/s²", 0, 1000, false),
        S_SRH3("SRH 0-3 km", "Storm-relative helicity 0-3 km (3200 km)", "m²/s²", 0, 1000, false),
        S_SHR1("Shear 0-1 km", "Wind shear 0-1 km (3200 km)", "m/s", 0, 30, false),
        S_SHR6("Shear 0-6 km", "Wind shear 0-6 km (3200 km)", "m/s", 0, 60, false),
        S_SCP("Supercell", "Supercell composite, fixed layers (3200 km)", "", 0, 20, false),
        S_STP("STP", "Sig. tornado parameter (3200 km)", "", 0, 8, false),
        S_KOPPEN("Climate", "Climate zones, Köppen-Geiger (3200 km)", "", 0, 30, false),
        S_LAND("Land", "Land of the synoptic maps", "m", 0, 4500, false);
        final String label, title, unit; final float lo, hi; final boolean overlay;
        Layer(String label, String title, String unit, float lo, float hi, boolean overlay) {
            this.label = label; this.title = title; this.unit = unit; this.lo = lo; this.hi = hi; this.overlay = overlay;
        }
    }
    /** Layers of the wide synoptic model (own tab, own grid); the others show the local model domain. */
    static boolean wide(Layer l) { return l.ordinal() >= Layer.SYNOP.ordinal(); }
    private static String need(Layer l) {
        return switch (l) {
            case SYNOP -> "mslp"; case JET500 -> "z500"; case S_TEMP -> "t2"; case S_DEW -> "td2"; case S_LAND -> "land"; case S_KOPPEN -> "koppen"; case S_WIND -> "wx";
            case S_CWIND -> "cwx"; case S_W15 -> "w15"; case S_RAIN -> "rain"; case S_CAPE -> "cape"; case S_STP -> "stp"; case S_PW -> "pw"; case S_RH -> "rh2";
            case S_T850 -> "t850"; case S_W850 -> "wx850"; case S_THE850 -> "the850"; case S_RH700 -> "rh700"; case S_VORT -> "vort5"; case S_THICK -> "thick";
            case S_JET250 -> "wx250"; case S_FRZ -> "frz"; case S_MLCAPE -> "mlcape"; case S_CIN -> "mlcin"; case S_LCL -> "lcl"; case S_LR75 -> "lr75"; case S_LR3 -> "lr3";
            case S_SRH1 -> "srh1"; case S_SRH3 -> "srh3"; case S_SHR1 -> "shr1"; case S_SHR6 -> "shr6"; case S_SCP -> "scp"; default -> null;
        };
    }
    static boolean available(Layer l, WeatherState.Grid syn) {
        return l == Layer.KOPPEN ? Koppen.local() : !wide(l) || (syn != null && syn.fields().containsKey(need(l)));
    }
    static String folder(Layer l) {
        switch (l) {
            case SYNOP: return "surface"; case JET500: return "500_hpa_jet"; case S_CAPE: return "synoptic_cape"; case S_STP: return "synoptic_stp"; case STP: return "stp"; case RAIN: return "rain"; case SNOW: return "snow";
            default:
        }
        return (l.name().startsWith("S_") ? "synoptic_" : "") + l.label.toLowerCase(java.util.Locale.ROOT).replace(' ', '_');
    }
    /** Wind fields drawn as arrows on a layer, or null. */
    static String[] arrowFields(Layer l) {
        return switch (l) {
            case WIND, TEMP, MSLP, SPIN, S_WIND, S_TEMP -> new String[]{"wx", "wz"};
            case CWIND, S_CWIND -> new String[]{"cwx", "cwz"};
            case S_W850, S_THE850, S_T850 -> new String[]{"wx850", "wz850"};
            case S_JET250 -> new String[]{"wx250", "wz250"};
            case JET500 -> new String[]{"wx500", "wz500"};
            default -> null;
        };
    }
    static GridAt gridFor(Layer l, WeatherState.Snapshot s, WeatherState.Grid syn) {
        return wide(l) ? (x, z) -> syn != null && syn.contains(x, z) ? syn : null : s::at;
    }
    /** Layers drawn from the local weather (Micro) rather than the model's cells. */
    static boolean local(Layer l) {
        return switch (l) { case TEMP, DEW, LOCAL, RH, WIND, RAIN, SNOW, TSK, SNOWH -> true; default -> false; };
    }
    /** The menu: layers that belong together under one heading. */
    private record Group(String name, Layer... ls) {}
    private static final List<Group> G_LOCAL = List.of(
            new Group("Temperature, moisture", Layer.TEMP, Layer.TSK, Layer.DEW, Layer.RH, Layer.PW, Layer.LOCAL),
            new Group("Wind, pressure", Layer.WIND, Layer.MAXWIND, Layer.CWIND, Layer.W15, Layer.MSLP, Layer.SPIN),
            new Group("Radar, rain", Layer.RADAR, Layer.RADAR1, Layer.RAIN, Layer.ACC),
            new Group("Storms", Layer.CAPE, Layer.STP),
            new Group("Clouds", Layer.CLOUD, Layer.PBL, Layer.BASE, Layer.TOP),
            new Group("Snow, hail", Layer.SNOW, Layer.HAIL, Layer.SNOWH, Layer.SNOWD),
            new Group("Ground, water", Layer.ELEV, Layer.KOPPEN, Layer.HFX, Layer.FLOOD, Layer.FLOODV, Layer.RIVER));
    private static final List<Group> G_SYN = List.of(
            new Group("At the ground", Layer.SYNOP, Layer.S_WIND, Layer.S_TEMP, Layer.S_DEW, Layer.S_RH, Layer.S_LAND, Layer.S_KOPPEN),
            new Group("Rain, moisture", Layer.S_RAIN, Layer.S_PW),
            new Group("Low levels, 1-3 km", Layer.S_T850, Layer.S_W850, Layer.S_THE850, Layer.S_CWIND, Layer.S_RH700, Layer.S_W15),
            new Group("Upper air, 5-10 km", Layer.JET500, Layer.S_JET250, Layer.S_VORT, Layer.S_THICK),
            new Group("Storm fuel", Layer.S_CAPE, Layer.S_MLCAPE, Layer.S_CIN, Layer.S_LCL, Layer.S_LR3, Layer.S_LR75, Layer.S_FRZ),
            new Group("Storm rotation", Layer.S_SHR1, Layer.S_SHR6, Layer.S_SRH1, Layer.S_SRH3, Layer.S_SCP, Layer.S_STP));
    private static List<Group> groups(int v) { return v == 1 ? G_SYN : G_LOCAL; }
    static List<Layer> tab(int v) {
        List<Layer> out = new ArrayList<>();
        for (Group q : groups(v)) for (Layer l : q.ls) if (l == Layer.SYNOP || available(l, syn())) out.add(l);
        return out;
    }
    /** Range of the land heights; the other layers have a table of their own (Bars). */
    static float lo(Layer l) { return l.lo; }
    static float hi(Layer l) { return l.hi; }
    /**
     * Contoured field and its spacing: isobars 4 hPa on the synoptic chart, 1 on the local map (local detail is a few
     * hPa); 500 hPa heights every 60 m. Every 5th line is heavier on the synoptic charts.
     */
    private static String isoField(Layer l) { return l == Layer.JET500 || l == Layer.S_VORT || l == Layer.S_JET250 ? "z500" : l == Layer.SYNOP || l == Layer.MSLP || l == Layer.S_THICK || l == Layer.S_RAIN ? "mslp" : null; }
    private static float isoStep(Layer l) { return "z500".equals(isoField(l)) ? 60f : wide(l) ? 4f : 1f; }
    private static final int COLW = 64, TABH = 14;
    private int rowH = 11;

    private static Layer layer = Layer.TEMP;
    static void devZoom(double z) { zoom = z; }
    private static double zoom = 1.0;
    private double cx = Double.NaN, cz;
    /** Slot 0 local, 1 synoptic. */
    private static final double[] vZoom = {1.0, 1.0};
    private final double[] vCx = {Double.NaN, Double.NaN}, vCz = new double[2];
    private static int view(Layer l) { return wide(l) ? 1 : 0; }
    private static final String[] TABS = {"Local", "Synoptic", "Lightning"};
    /** Lightning tab: the local map (own background choice) with the strikes of the last model hour on top. */
    private static boolean ltg;
    private static Layer ltgBg = Layer.RADAR;
    private static final List<Layer> LTG_BG = List.of(Layer.RADAR, Layer.RAIN, Layer.CLOUD, Layer.ELEV);
    private StrikeLog.Strike sel;
    private static boolean world;
    static void devWorld(boolean on) { world = on; }
    private static WeatherState.Grid syn() {
        if (past != null && past.syn != null) return world && past.world != null ? past.world : past.syn;
        WeatherState.Grid w = WeatherState.world; return world && w != null ? w : WeatherState.synoptic;
    }
    private int wbX = -1, wbY;
    private int stX = -1, stY;
    private static final int WBW = 2 * 64 - 2;
    private void worldClick() { world = !world; zoom = 1; if (world && WeatherState.world != null) { var w = WeatherState.world; cx = w.x0() + w.n() * w.dx() / 2; cz = w.z0() + w.n() * w.dx() / 2; } else cx = Double.NaN; built = null; }
    private int curTab() { return ltg ? 2 : view(layer); }
    private List<Layer> rows() { return ltg ? LTG_BG : tab(view(layer)); }
    private void pick(Layer l) { if (ltg) ltgBg = l; setLayer(l); }
    private void openTab(int v) {
        if (v == 2) { if (!ltg) { Layer keep = tabLayer[0]; ltg = true; setLayer(ltgBg); tabLayer[0] = keep; } }
        else { ltg = false; setLayer(tabLayer[v]); }
    }
    private static final Layer[] tabLayer = {Layer.TEMP, Layer.SYNOP};
    private void setLayer(Layer nl) {
        int a = view(layer), b = view(nl);
        if (a != b) {
            vZoom[a] = zoom; vCx[a] = cx; vCz[a] = cz;
            zoom = vZoom[b];
            if (Double.isNaN(vCx[b])) { cx = Double.NaN; } else { cx = vCx[b]; cz = vCz[b]; }
        }
        layer = nl;
        if (!ltg) tabLayer[b] = nl;
    }
    private double dX0, dZ0, dSpan;
    private int mx0, my0, ms;
    private int tabY0 = -1;
    private static final int PW = 220, SIDE = 3 * COLW + 4, LCW = 74;
    private double pressX = -1, pressY;

    public WeatherMapScreen() { super(Component.literal("ArWen weather map")); }

    @Override
    protected void init() {
        // leave room for the side panel and the profile column when the window allows it
        ms = Math.min(width - (width - SIDE - PW - 26 >= 220 ? SIDE + PW + 26 : 150), height - 56);
        mx0 = 10; my0 = 16 + (height - 56 - ms) / 2;
        built = null; stKey = null; pfKey = null; barKey = null; closed = false;
    }

    @Override
    public void removed() {
        closed = true; drop(done.getAndSet(null));
        for (MapCanvas.Tex t : new MapCanvas.Tex[]{map, arr, strk, prof, bar}) t.close();
        past = null; playing = false; MapHistory.look(null);
    }

    @Override
    public boolean isPauseScreen() { return false; }

    private double span(WeatherState.Snapshot s) {
        WeatherState.Grid g = wide(layer) && syn() != null ? syn()
                : s.outer() != null ? s.outer() : s.inner();
        return g.n() * g.dx() / zoom;
    }

    static float value(WeatherState.Grid g, Layer l, double x, double z) {
        return switch (l) {
            case TEMP -> Micro.peek(g, x, z).t;
            case DEW -> Micro.peek(g, x, z).td;
            case LOCAL -> Micro.dT(g, x, z);
            case S_TEMP -> g.sample("t2", x, z) - 273.15f;
            case S_DEW -> g.sample("td2", x, z);
            case S_LAND, S_RH, S_THE850, S_RH700, S_VORT, S_THICK, S_FRZ, S_MLCAPE, S_CIN, S_LCL, S_LR75, S_LR3, S_SRH1, S_SRH3, S_SHR1, S_SHR6, S_SCP -> g.sample(need(l), x, z);
            case S_T850 -> g.sample("t850", x, z) - 273.15f;
            case S_W850 -> { float u = g.sample("wx850", x, z), w = g.sample("wz850", x, z); yield (float) Math.sqrt(u * u + w * w); }
            case S_JET250 -> { float u = g.sample("wx250", x, z), w = g.sample("wz250", x, z); yield (float) Math.sqrt(u * u + w * w); }
            case RH -> Micro.peek(g, x, z).rh;
            case MSLP, SYNOP -> g.sample("mslp", x, z);
            case WIND -> Micro.peek(g, x, z).speed();
            case S_WIND -> { float u = g.sample("wx", x, z), w = g.sample("wz", x, z); yield (float) Math.sqrt(u * u + w * w); }
            case CWIND, S_CWIND -> { float u = g.sample("cwx", x, z), w = g.sample("cwz", x, z); yield (float) Math.sqrt(u * u + w * w); }
            case JET500 -> { float u = g.sample("wx500", x, z), w = g.sample("wz500", x, z); yield (float) Math.sqrt(u * u + w * w); }
            case W15 -> g.sample("w15", x, z);
            case S_W15 -> 100f * g.sample("w15", x, z);
            case SPIN -> spin(g, x, z);
            case MAXWIND -> MaxWind.at(x, z);
            case RAIN -> Micro.peek(g, x, z).rain;
            case S_RAIN -> g.sample("rain", x, z);
            case RADAR -> nearest(g, "dbz", x, z);
            case RADAR1 -> nearest(g, "dbz1", x, z);
            case SNOW -> Micro.peek(g, x, z).snow;
            case ACC -> g.sample("acc", x, z);
            case CLOUD -> 100f * g.sample("cover", x, z);
            case BASE -> nearest(g, "base", x, z);
            case TOP -> nearest(g, "top", x, z);
            case CAPE, S_CAPE -> g.sample("cape", x, z);
            case STP, S_STP -> g.sample("stp", x, z);
            case PW, S_PW -> g.sample("pw", x, z);
            case PBL -> g.sample("pblh", x, z);
            case HFX -> g.sample("hfx", x, z);
            case TSK -> Micro.peek(g, x, z).tsk;
            case SNOWD -> g.sample("snowm", x, z);
            case SNOWH -> Micro.snowDepth(x, z);
            case FLOOD -> dev.mcweather.river.Rivers.floodDepth(x, z, 1);
            case FLOODV -> dev.mcweather.river.Rivers.floodSpeed(x, z, 1);
            case RIVER -> dev.mcweather.river.Rivers.flow(x, z, 1);
            case HAIL -> dev.mcweather.link.HailMap.depthCm(x, z);
            case ELEV -> TerrainDetail.height(WeatherState.latest, x, z);
            case KOPPEN -> Koppen.here(x, z);
            case S_KOPPEN -> Koppen.at(g, x, z);
        };
    }

    /** Central differences over two cells, one-sided at the rim, where sample() holds the last cell's value. */
    private static float spin(WeatherState.Grid g, double x, double z) {
        double d = g.dx(), h = d / 2, e = g.n() * d - h;
        double xa = g.x0() + Math.max(h, Math.min(e - d, x - g.x0() - d)), xb = g.x0() + Math.min(e, Math.max(h + d, x - g.x0() + d));
        double za = g.z0() + Math.max(h, Math.min(e - d, z - g.z0() - d)), zb = g.z0() + Math.min(e, Math.max(h + d, z - g.z0() + d));
        double dudz = (g.sample("wx", x, zb) - g.sample("wx", x, za)) / (zb - za);
        double dwdx = (g.sample("wz", xb, z) - g.sample("wz", xa, z)) / (xb - xa);
        return (float) (1000 * (dudz - dwdx) / dev.mcweather.link.WorldScale.h);      // grid is in blocks, wind in m/s
    }

    /** Cloud top is NaN where clear; bilinear would blank cloud edges. */
    private static float nearest(WeatherState.Grid g, String name, double x, double z) {
        float[] f = g.fields().get(name);
        if (f == null) return Float.NaN;
        int c = (int) Math.floor((x - g.x0()) / g.dx()), r = (int) Math.floor((z - g.z0()) / g.dx());
        if (c < 0 || r < 0 || c >= g.n() || r >= g.n()) return Float.NaN;
        return f[r * g.n() + c];
    }

    static int colour(Layer l, float v) {
        if (Koppen.is(l)) return Koppen.colour(v);
        if (Float.isNaN(v)) return 0;
        Bars.Table b = Bars.of(l);
        if (b != null) return b.at(v);
        float t = Math.max(0, Math.min(1, (v - lo(l)) / (hi(l) - lo(l))));
        return v <= 0.5f ? 0xFF1E4A7A : ramp(t, 0xFF3F7F3A, 0xFF9DB55A, 0xFFC9B27A, 0xFF8A6A4A, 0xFFB0B0B0, 0xFFFFFFFF);
    }

    static int ramp(float t, int... stops) {
        float p = t * (stops.length - 1);
        int i = Math.min(stops.length - 2, (int) p);
        float a = p - i;
        int c0 = stops[i], c1 = stops[i + 1], out = 0;
        for (int sh = 0; sh <= 24; sh += 8) {
            int x = (c0 >>> sh) & 255, y = (c1 >>> sh) & 255;
            out |= Math.round(x + (y - x) * a) << sh;
        }
        return out;
    }

    // The picture
    private static final double MARGIN = 1.25;
    private static final java.util.concurrent.ExecutorService EXEC = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "arwen-map"); t.setDaemon(true); t.setPriority(Thread.NORM_PRIORITY - 1); return t;
    });
    private record Built(com.mojang.blaze3d.platform.NativeImage map, com.mojang.blaze3d.platform.NativeImage arrows, Layer layer,
                         WeatherState.Snapshot snap, Object terr, Object stamp, double x0, double z0, double span) {}
    private final MapCanvas.Tex map = new MapCanvas.Tex("weather_map"), arr = new MapCanvas.Tex("weather_map_arrows"),
            strk = new MapCanvas.Tex("weather_map_strikes"), prof = new MapCanvas.Tex("weather_map_profile"), bar = new MapCanvas.Tex("weather_map_bar");
    private final java.util.concurrent.atomic.AtomicReference<Built> done = new java.util.concurrent.atomic.AtomicReference<>();
    private volatile boolean making, closed;
    private Built built;

    private static void drop(Built b) { if (b != null) { b.map.close(); if (b.arrows != null) b.arrows.close(); } }
    private static Object terrain(Layer l) { return l == Layer.ELEV ? TerrainDetail.version() : l == Layer.KOPPEN ? WeatherState.terrain : local(l) ? Micro.version() : null; }

    /** Takes a finished picture over and orders the next when this one is out of date. */
    private void picture(WeatherState.Snapshot s) {
        Built n = done.getAndSet(null);
        if (n != null) {
            map.set(n.map); if (n.arrows != null) arr.set(n.arrows);
            built = n;
        }
        if (making) return;
        Layer l = layer; Object stamp = stamp(s); Object terr = terrain(l); Built b = built; double sp = dSpan, mid = sp * MARGIN / 2;
        boolean same = b != null && b.layer == l && b.terr == terr && b.span == sp * MARGIN
                && (l == Layer.ELEV ? sameArea(s.outer(), b.snap.outer()) : stamp == b.stamp);
        if (same && Math.abs(cx - b.x0 - mid) < 0.07 * sp && Math.abs(cz - b.z0 - mid) < 0.07 * sp) return;
        making = true;
        double x0 = cx - mid, z0 = cz - mid; int size = ms; WeatherState.Grid syn = syn();
        EXEC.execute(() -> {
            try {
                int res = (int) Math.round((l == Layer.ELEV ? 3 * RES : RES) * MARGIN);
                var im = MapCanvas.image(pixels(s, syn, l, x0, z0, sp * MARGIN, res), res, res);
                String[] af = arrowFields(l); com.mojang.blaze3d.platform.NativeImage ai = null;
                if (af != null) { MapCanvas c = arrows(gridFor(l, s, syn), l, af[0], af[1], x0, z0, sp, size); ai = MapCanvas.image(c.px, c.w, c.h); }
                done.set(new Built(im, ai, l, s, terr, stamp, x0, z0, sp * MARGIN));
                if (closed) drop(done.getAndSet(null));
            } catch (Throwable t) { dev.mcweather.ArwenWeather.LOG.warn("map picture", t); try { Thread.sleep(500); } catch (InterruptedException e) { /* go on */ } }
            finally { making = false; }
        });
    }

    private void lay(GuiGraphics g) {
        Built b = built; if (b == null || !map.ready() || view(b.layer) != view(layer)) return;
        double k = ms / dSpan, side = b.span * k;
        g.pose().pushMatrix();
        g.pose().translate((float) (mx0 + (b.x0 - dX0) * k), (float) (my0 + (b.z0 - dZ0) * k));
        g.pose().scale((float) (side / map.w), (float) (side / map.h));
        map.draw(g, 0, 0, map.w, map.h);
        if (b.arrows != null && arr.ready()) { g.pose().scale((float) map.w / arr.w, (float) map.h / arr.h); arr.draw(g, 0, 0, arr.w, arr.h); }
        g.pose().popMatrix();
    }

    private static final class Work { final int[] gid; final float[] val; final boolean[] in; Work(int n) { gid = new int[n]; val = new float[n]; in = new boolean[n]; } }
    private static final ThreadLocal<Work> WORK = ThreadLocal.withInitial(() -> new Work(0));

    /**
     * One map layer as res x res ARGB pixels over [x0, x0 + span) x [z0, z0 + span). No GL: also runs off the render
     * thread (MapExporter). synoptic: the wide chart's grid, used by the wide layers only.
     */
    static int[] pixels(WeatherState.Snapshot s, WeatherState.Grid synoptic, Layer layer, double x0, double z0, double span, int res) {
        if (layer == Layer.ELEV) return TerrainDetail.pixels(s, x0, z0, span, res);
        WeatherState.Grid syn = wide(layer) ? synoptic : null;
        String isoF = isoField(layer);
        float[] con = isoF != null ? new float[res * res] : null;
        Work wk = WORK.get(); if (wk.in.length != res * res) WORK.set(wk = new Work(res * res));
        int[] gid = wk.gid; float[] val = wk.val; boolean[] in = wk.in;
        int[] out = new int[res * res];
        boolean local = Micro.ready() && !wide(layer);
        java.util.stream.IntStream rows = java.util.stream.IntStream.range(0, res);
        (local && local(layer) ? rows.parallel() : rows).forEach(py -> {
            double z = z0 + (py + 0.5) * span / res;
            for (int px = 0; px < res; px++) {
                double x = x0 + (px + 0.5) * span / res;
                WeatherState.Grid g = wide(layer) ? (syn != null && syn.contains(x, z) ? syn : null) : s.at(x, z);
                int k = py * res + px;
                in[k] = g != null;
                val[k] = g == null ? Float.NaN : layer == Layer.FLOOD ? dev.mcweather.river.Rivers.floodDepth(x, z, span / res) : layer == Layer.FLOODV ? dev.mcweather.river.Rivers.floodSpeed(x, z, span / res) : layer == Layer.RIVER ? dev.mcweather.river.Rivers.flow(x, z, span / res) : value(g, layer, x, z);
                gid[k] = g == null ? -1 : g.id();
                // sample() holds the last cell's value beyond its centre, which bends the lines along the edge: none
                // there
                if (con != null) con[k] = g == null || rim(g, x, z) ? Float.NaN : g.sample(isoF, x, z);
            }
        });
        float iso = isoStep(layer);
        float[] land = syn == null ? null : line(syn, "land", x0, z0, span, res);
        for (int py = 0; py < res; py++) {
            for (int px = 0; px < res; px++) {
                int k = py * res + px;
                int c = !in[k] ? 0xFF101014 : colour(layer, val[k]);
                if (layer.overlay) c = over(c, 0xFF2A3340);
                if (con != null && in[k] && !Float.isNaN(con[k]) && px + 1 < res && py + 1 < res) {
                    // no line along the nest border, where the two grids differ by a fraction of a step
                    float a = con[k], b = gid[k + 1] == gid[k] ? con[k + 1] : Float.NaN, d = gid[k + res] == gid[k] ? con[k + res] : Float.NaN;
                    int ia = (int) Math.floor(a / iso);
                    boolean edge = (!Float.isNaN(b) && (int) Math.floor(b / iso) != ia) || (!Float.isNaN(d) && (int) Math.floor(d / iso) != ia);
                    if (edge) {
                        // the crossed value is the upper of the two floors; every 5th one (and the wide charts'
                        // lines) heavier
                        int io = !Float.isNaN(b) && (int) Math.floor(b / iso) != ia ? (int) Math.floor(b / iso) : (int) Math.floor(d / iso);
                        boolean major = wide(layer) && Math.floorMod(Math.max(ia, io), 5) == 0;
                        c = over((major ? 0xF0 : 0x90) << 24 | (layer == Layer.S_RAIN ? 0xFFFFFF : 0x202020), c);
                    }
                }
                if (in[k] && crosses(land, k, px, py, res, 1)) c = (c >> 16 & 255) * 3 + (c >> 8 & 255) * 6 + (c & 255) < 900 ? 0xFFD8D8D8 : 0xFF0A0A0A;
                out[k] = c;
            }
        }
        return out;
    }

    /** A field of the wide chart per pixel, for a line along its zero; null when the sidecar does not send it. */
    private static float[] line(WeatherState.Grid g, String name, double x0, double z0, double span, int res) {
        if (!g.fields().containsKey(name)) return null;
        float[] v = new float[res * res];
        for (int py = 0; py < res; py++) for (int px = 0; px < res; px++) {
            double x = x0 + (px + 0.5) * span / res, z = z0 + (py + 0.5) * span / res;
            v[py * res + px] = !g.contains(x, z) || rim(g, x, z) ? Float.NaN : g.sample(name, x, z);
        }
        return v;
    }

    /** Does the zero of f run within w pixels of k? (nan: no line there) */
    private static boolean crosses(float[] f, int k, int px, int py, int res, int w) {
        if (f == null || Float.isNaN(f[k]) || px + w >= res || py + w >= res) return false;
        boolean s = f[k] > 0;
        for (int i = 1; i <= w; i++) {
            float a = f[k + i], b = f[k + i * res];
            if (!Float.isNaN(a) && a > 0 != s || !Float.isNaN(b) && b > 0 != s) return true;
        }
        return false;
    }

    private static boolean rim(WeatherState.Grid g, double x, double z) {
        double h = g.dx() / 2, e = g.n() * g.dx() - h;
        return x - g.x0() < h || z - g.z0() < h || x - g.x0() > e || z - g.z0() > e;
    }

    private static boolean sameArea(WeatherState.Grid a, WeatherState.Grid b) {
        return a == b || a != null && b != null && a.x0() == b.x0() && a.z0() == b.z0() && a.n() == b.n();
    }

    static int over(int src, int dst) {
        int a = src >>> 24, out = 0xFF000000;
        for (int sh = 0; sh <= 16; sh += 8) {
            int s = (src >>> sh) & 255, d = (dst >>> sh) & 255;
            out |= ((s * a + d * (255 - a)) / 255) << sh;
        }
        return out;
    }

    private void latitudes(GuiGraphics g) {
        float k = 0.75f;
        for (double d : Latitudes.marks(dZ0, dZ0 + dSpan)) {
            int y = sy(Latitudes.z(d)); String t = Latitudes.name(d, 0);
            g.fill(mx0, y - 1, mx0 + 5, y + 2, 0xA0000000); g.fill(mx0, y, mx0 + 4, y + 1, 0xFFFFFFFF);
            g.fill(mx0 + ms - 5, y - 1, mx0 + ms, y + 2, 0xA0000000); g.fill(mx0 + ms - 4, y, mx0 + ms, y + 1, 0xFFFFFFFF);
            if (y < my0 + 4 || y > my0 + ms - 4) continue;
            int w = (int) Math.ceil(font.width(t) * k); g.fill(mx0 + 5, y - 4, mx0 + 8 + w, y + 4, 0x90000000);
            g.pose().pushMatrix(); g.pose().translate(mx0 + 7, y - 3); g.pose().scale(k, k); g.drawString(font, t, 0, 0, 0xFFFFFFFF); g.pose().popMatrix();
        }
    }

    private int sx(double x) { return mx0 + (int) Math.round((x - dX0) / dSpan * ms); }
    private int sy(double z) { return my0 + (int) Math.round((z - dZ0) / dSpan * ms); }

    static int benchLeft; static double benchPan; static final double[] bench = new double[6]; private static long benchAt, boxes;

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float a) {
        if (DevShots.devMouse != null) { mouseX = DevShots.devMouse[0]; mouseY = DevShots.devMouse[1]; }
        if (benchLeft <= 0) { draw(g, mouseX, mouseY, a); return; }
        if (dSpan > 0) cx += benchPan * dSpan;
        long t = System.nanoTime(); boxes = 0; draw(g, mouseX, mouseY, a); double ms = (System.nanoTime() - t) / 1e6, iv = benchAt == 0 ? 0 : (t - benchAt) / 1e6;
        benchAt = --benchLeft == 0 ? 0 : t; bench[0]++; bench[1] += ms; bench[2] = Math.max(bench[2], ms); bench[3] = boxes; bench[4] += iv; bench[5] = Math.max(bench[5], iv);
    }

    private void draw(GuiGraphics g, int mouseX, int mouseY, float a) {
        super.render(g, mouseX, mouseY, a);
        WeatherState.Snapshot s = WeatherState.latest;
        if (s != null) { play(); if (past != null && past.snap != null) s = past.snap; }
        Player p = minecraft.player;
        if (s == null || (s.outer() == null && s.inner() == null)) {
            g.drawCenteredString(font, Component.literal("No model fields yet — ArWen: " + WeatherState.status), width / 2, height / 2, 0xFFFFFFFF);
            return;
        }
        if (Double.isNaN(cx)) {
            if (p != null) { cx = p.getX(); cz = p.getZ(); }
            else { WeatherState.Grid o = s.outer() != null ? s.outer() : s.inner(); cx = o.x0() + o.n() * o.dx() / 2; cz = o.z0() + o.n() * o.dx() / 2; }
        }
        dSpan = span(s); dX0 = cx - dSpan / 2; dZ0 = cz - dSpan / 2;
        if (layer == Layer.ELEV) TerrainDetail.want(dX0, dZ0, dSpan);
        picture(s);

        g.fill(mx0 - 1, my0 - 1, mx0 + ms + 1, my0 + ms + 1, 0xFF000000);
        g.enableScissor(mx0, my0, mx0 + ms, my0 + ms);
        g.fill(mx0, my0, mx0 + ms, my0 + ms, 0xFF101014);
        lay(g);
        if (s.inner() != null) box(g, s.inner(), 0xC0FFFFFF);
        if (s.outer() != null) box(g, s.outer(), 0x80FFFFFF);
        if (layer == Layer.SYNOP && syn() != null) centres(g, syn());
        WeatherState.Probe pr = WeatherState.probe;
        double qxw = pr != null && !Double.isNaN(pr.x()) ? pr.x() : pickX, qzw = pr != null && !Double.isNaN(pr.x()) ? pr.z() : pickZ;
        if (!Double.isNaN(qxw)) {
            int qx = sx(qxw), qz = sy(qzw), c = pr != null && pr.ok() ? 0xFFFF40FF : 0xFFFFFF60;
            line(g, qx - 5, qz - 5, qx + 5, qz + 5, 0xFF000000, 3); line(g, qx - 5, qz + 5, qx + 5, qz - 5, 0xFF000000, 3);
            line(g, qx - 4, qz - 4, qx + 4, qz + 4, c, 1); line(g, qx - 4, qz + 4, qx + 4, qz - 4, c, 1);
        }
        if (ltg) strikes(g);
        stations(g, mouseX, mouseY);
        if (p != null) {
            int px = sx(p.getX()), pz = sy(p.getZ());
            double yaw = Math.toRadians(p.getYRot());
            line(g, px, pz, px - Math.sin(yaw) * 9, pz + Math.cos(yaw) * 9, 0xFFFFFFFF, 2);
            g.fill(px - 2, pz - 2, px + 3, pz + 3, 0xFF000000);
            g.fill(px - 1, pz - 1, px + 2, pz + 2, 0xFFFFFFFF);
        }
        if (wide(layer) && !ltg) latitudes(g);
        g.disableScissor();
        header(g); bar(g); slider(g, mouseX, mouseY);

        // the menu: as high as the longer of the two tabs, so nothing jumps between them
        int rows0 = Math.max(menuRows(0), menuRows(1));
        rowH = Math.max(8, Math.min(11, (height - 88) / rows0));
        int rx = mx0 + ms + 12, y = Math.max(4, Math.min(my0 - 10, height - 88 - rows0 * rowH));
        boolean wideWin = rx + SIDE + PW <= width, picked = WeatherState.probe != null || !Double.isNaN(pickX);
        colW = Math.min(wideWin ? SIDE - 6 : 230, width - rx - 3);
        sndOver = !wideWin && !ltg && picked && sndOpen;
        if (sndOver) {
            tabY0 = -1; menu.clear(); rsX = wbX = stX = -1;
            profile(g, rx, 6, height - 12, mouseX, mouseY);
            boolean over = overClose(mouseX, mouseY); int bx = width - CLW - 3;
            g.fill(bx, 4, bx + CLW, 4 + TABH, over ? 0x80506080 : 0x60303840);
            g.drawCenteredString(font, "Close", bx + CLW / 2, 7, over ? 0xFFFFFFFF : 0xFFD0D0D0);
            if (inMap(mouseX, mouseY)) hover(g, s, mouseX, mouseY);
            return;
        }
        g.drawString(font, "ArWen weather", rx, y, 0xFFFFFFFF); y += 12;
        List<String> stl = wrap(WeatherState.status, colW);
        for (int i = 0; i < Math.min(2, stl.size()); i++) { g.drawString(font, font.plainSubstrByWidth(stl.get(i), colW), rx, y, 0xFFA0A0A0); y += 10; }
        if (!WeatherState.modelTime.isEmpty()) { g.drawString(font, WeatherState.modelTime.replace('T', ' '), rx, y, 0xFFA0A0A0); y += 10; }
        y += 4;
        tabY0 = y;
        int tv = curTab();
        for (int v = 0; v < 3; v++) {
            int tx = rx - 3 + v * COLW;
            g.fill(tx, y, tx + COLW - 2, y + TABH, v == tv ? 0x80506080 : 0x40303840);
            if (v == tv) g.fill(tx, y + TABH - 1, tx + COLW - 2, y + TABH, 0xFFFFFF60);
            g.drawCenteredString(font, TABS[v], tx + COLW / 2 - 1, y + 3, v == tv ? 0xFFFFFFFF : 0xFFA0A0A0);
        }
        y += TABH + 5;
        menu.clear();
        if (ltg) y = rowsOf(g, LTG_BG, rx, y);
        else for (Group q : groups(view(layer))) {
            List<Layer> in = new ArrayList<>();
            for (Layer l : q.ls) if (l == Layer.SYNOP || available(l, syn())) in.add(l);
            if (in.isEmpty()) continue;
            g.fill(rx - 3, y - 1, rx + 2 * LCW - 3, y + rowH - 2, 0x50304058);
            g.drawString(font, q.name, rx, y - 1 + Math.max(0, (rowH - 9) / 2), 0xFF8FC8FF); y += rowH;
            y = rowsOf(g, in, rx, y);
        }
        y += 4;
        wbX = !ltg && wide(layer) && WeatherState.world != null ? rx - 3 : -1; wbY = y;
        if (wbX >= 0) {
            boolean over = mouseX >= wbX && mouseX < wbX + WBW && mouseY >= y && mouseY < y + TABH;
            g.fill(wbX, y, wbX + WBW, y + TABH, world ? 0x80506080 : over ? 0x80404858 : 0x60303840);
            g.drawCenteredString(font, world ? "World map (8192 km)" : "Show world map", wbX + WBW / 2, y + 3, world ? 0xFFFFFF60 : 0xFFD0D0D0);
            y += TABH + 5;
        }
        stX = !ltg && !wide(layer) ? rx - 3 : -1; stY = y;
        if (stX >= 0) {
            boolean over = mouseX >= stX && mouseX < stX + WBW && mouseY >= y && mouseY < y + TABH; int n = dev.mcweather.station.StationLog.count();
            g.fill(stX, y, stX + WBW, y + TABH, over ? 0x80404858 : 0x60303840);
            g.drawCenteredString(font, n > 0 ? "Weather Stations (" + n + ")" : "Weather Stations", stX + WBW / 2, y + 3, 0xFFD0D0D0);
            y += TABH + 5;
        }
        if (ltg) {
            y = ltgPanel(g, rx, y);
            boolean side = wideWin;
            if (inMap(mouseX, mouseY) && !strikeTip(g, mouseX, mouseY) && sel == null) hover(g, s, mouseX, mouseY);
            strikeInfo(g, side ? rx + SIDE : rx, side ? my0 : y + 6, p);     // the clicked strike's details stay on top
            return;
        }
        resetButton(g, rx - 3, y, mouseX, mouseY);
        if (rsX >= 0) y += RH + 5;
        int hintH = 4; for (String h : HINTS) hintH += 10 * wrap(h, colW).size();
        int at = colW < 200 ? 54 : 44;                                       // the "At you" block
        if (height - y - hintH >= at) { for (String h : HINTS) y = para(g, h, rx, y, 0xFFB0B0B0); y += 4; }
        if (p != null && height - y >= at) y = altitude(g, p, rx, y);

        // vertical profile pulled from the model at the last clicked point
        if (wideWin) {
            int under = height - my0 - 114;
            profile(g, rx + SIDE, my0, Math.min(340, under >= 240 ? under : height - my0 - 6), mouseX, mouseY);
        }
        else if (!picked && y + 10 <= height) g.drawString(font, "click the map: sounding", rx, y, 0xFF808080);

        if (inMap(mouseX, mouseY)) hover(g, s, mouseX, mouseY);
    }

    private static final String[] HINTS = {"scroll: zoom  drag: pan", "TAB: next tab  C: centre", "up/down: layer  left/right: time"};
    private static final int CLW = 40;
    private int colW = 190;
    private boolean sndOver; static boolean sndOpen;

    private boolean overClose(double x, double y) { return sndOver && x >= width - CLW - 3 && x < width - 3 && y >= 4 && y < 4 + TABH; }
    private boolean inMap(double x, double y) { return x >= mx0 && y >= my0 && x < mx0 + ms && y < my0 + ms; }
    /** Text broken into lines of the side column; returns the y below it. */
    private int para(GuiGraphics g, String t, int x, int y, int col) {
        for (String l : wrap(t, colW)) { g.drawString(font, l, x, y, col); y += 10; }
        return y;
    }
    private int[] tip(int mx, int my, int w, int h) {
        int x = mx + 10 + w <= mx0 + ms ? mx + 10 : mx - 6 - w, y = my + 10 + h <= my0 + ms ? my + 10 : my - 4 - h;
        return new int[]{Math.max(2, Math.max(Math.min(mx0, mx0 + ms - w), x)), Math.max(2, y)};
    }

    /** Temperature and wind at the player's height from the model column above them. */
    private int altitude(GuiGraphics g, Player p, int x, int y) {
        WeatherState.Column c = WeatherState.column;
        if (c == null || c.y().length < 2) return y;
        double py = p.getY();
        float t = c.at(c.t(), py), u = c.at(c.wx(), py), w = c.at(c.wz(), py);
        g.drawString(font, String.format("At you (y %d):", (int) py), x, y, 0xFFFFFFFF); y += 10;
        if (Float.isNaN(t)) { g.drawString(font, "above the model top", x, y, 0xFFA0A0A0); return y + 10; }
        g.drawString(font, dev.mcweather.Units.text(String.format("%.1f °C", t)), x, y, 0xFFFFFFFF); y += 10;
        g.drawString(font, String.format("wind %.1f m/s %s", Math.sqrt(u * u + w * w), compass(u, w)), x, y, 0xFFFFFFFF); y += 10;
        float t100 = c.at(c.t(), py + 100);
        if (!Float.isNaN(t100)) { g.drawString(font, String.format("%+.1f %s 100 blocks up", dev.mcweather.Units.d(t100 - t), dev.mcweather.Units.unit()), x, y, 0xFF808080); y += 10; }
        WeatherState.Snapshot s = ClientWeather.snap();
        WeatherState.Grid gr = s != null ? s.at(p.getX(), p.getZ()) : null;
        if (gr != null) {
            float vis = gr.sample("fogvis", p.getX(), p.getZ()), top = gr.sample("fogtop", p.getX(), p.getZ());
            y = para(g, String.format("fog: vis %.1f km  depth %.0f m  (%.0f%%)", vis, top, 100 * ClientWeather.fogAmt), x, y, 0xFF808080);
        }
        return y;
    }

    // Reset on the layers that collect over time
    private static final int RW = 58, RH = 14;
    private int rsX = -1, rsY;
    private long rsArm, rsNote; private String rsText = "";
    private void resetButton(GuiGraphics g, int x, int y, int mx, int my) {
        rsX = past == null && (layer == Layer.MAXWIND || layer == Layer.ACC) ? x : -1; rsY = y;
        if (rsX < 0) { rsArm = rsNote = 0; return; }
        long t = System.currentTimeMillis();
        boolean armed = t < rsArm, over = mx >= x && mx < x + RW && my >= y && my < y + RH;
        g.fill(x, y, x + RW, y + RH, armed ? 0xC0902020 : over ? 0x80506080 : 0x60303840);
        g.drawCenteredString(font, armed ? "Sure?" : "Reset", x + RW / 2, y + 3, armed || over ? 0xFFFFFFFF : 0xFFD0D0D0);
        if (t < rsNote) g.drawString(font, rsText, x + RW + 6, y + 3, 0xFFA0A0A0);
    }
    /** First click asks, a second one within 4 s clears. */
    private void resetClick() {
        long t = System.currentTimeMillis();
        if (t >= rsArm) { rsArm = t + 4000; return; }
        rsArm = 0; rsNote = t + 4000; rsText = "cleared";
        if (layer == Layer.MAXWIND) { MaxWind.reset(); built = null; }
        else if (!minecraft.hasSingleplayerServer() || !dev.mcweather.ArwenWeather.resetPrecip()) rsText = "no model";
    }

    // Menu
    private record Item(Layer l, int x, int y) {}
    private final List<Item> menu = new ArrayList<>();
    private static int menuRows(int v) {
        int n = 0;
        for (Group q : groups(v)) { int k = 0; for (Layer l : q.ls) if (l == Layer.SYNOP || available(l, syn())) k++; if (k > 0) n += 1 + (k + 1) / 2; }
        return Math.max(n, 6);
    }
    private int rowsOf(GuiGraphics g, List<Layer> ll, int x, int y) {
        for (int i = 0; i < ll.size(); i++) {
            Layer l = ll.get(i); boolean on = l == layer; int lx = x + (i % 2) * LCW, ly = y + (i / 2) * rowH;
            if (on) g.fill(lx - 3, ly - 1, lx + LCW - 3, ly + rowH - 1, 0x60FFFFFF);
            g.drawString(font, l.label, lx, ly + Math.max(0, (rowH - 9) / 2), on ? 0xFFFFFF60 : 0xFFD0D0D0);
            menu.add(new Item(l, lx - 3, ly - 1));
        }
        return y + (ll.size() + 1) / 2 * rowH;
    }

    // Name and time above the map, colour bar below it
    static String unit(Layer l) { return l == Layer.S_THE850 ? l.unit : dev.mcweather.Units.name(l.unit); }     // theta-e stays in K, as everywhere
    static float inUnit(Layer l, float v) { return l == Layer.S_THE850 ? v : dev.mcweather.Units.of(l.unit, v); }
    private static String shown(Layer l, float v0) { float v = inUnit(l, v0); return String.format(Math.abs(v) < 10 ? "%.2f %s" : "%.0f %s", v, unit(l)); }
    private String title() { return (world && wide(layer) ? layer.title.replace("3200", "8192") : layer.title); }
    private void header(GuiGraphics g) {
        String iso = past != null ? past.iso : WeatherState.modelTime, t = iso.length() >= 16 ? iso.substring(0, 10) + " " + iso.substring(11, 16) : "";
        if (past != null) t = "past  " + t;
        int w = font.width(t); String n = title() + (layer.unit.isEmpty() ? "" : ", " + unit(layer)) + (layer == Layer.ELEV && TerrainDetail.busy() ? " (sharpening...)" : "");
        if (font.width(n) + w + 8 > ms) { t = t.isEmpty() ? "" : t.substring(t.length() - 5); w = font.width(t); }
        String un = layer.unit.isEmpty() ? "" : ", " + unit(layer);
        if (font.width(n) > ms - w - 8 && !un.isEmpty()) n = font.plainSubstrByWidth(title(), ms - w - 8 - font.width(un)).stripTrailing() + un;
        g.drawString(font, font.plainSubstrByWidth(n, ms - w - 8), mx0, my0 - 12, 0xFFFFFFFF);
        g.drawString(font, t, mx0 + ms - w, my0 - 12, past != null ? 0xFFFFFF60 : 0xFFA0A0A0);
    }

    private List<Object> barKey; private MapCanvas barC;
    private void bar(GuiGraphics g) {
        int x = mx0, y = my0 + ms + 3, h = 7;
        if (Koppen.is(layer)) { zones(g, x, y); return; }
        List<Object> key = List.of(layer, x, y, ms, dev.mcweather.link.WorldScale.k, dev.mcweather.Units.fahrenheit);
        if (!key.equals(barKey)) {
            barKey = key; barC = new MapCanvas(x, y, ms, 18); Bars.Table b = Bars.of(layer); float[] tk;
            if (b != null) {
                int n = b.c().length; tk = Bars.ticks(layer);
                for (int i = 0; i < n; i++) barC.fill(x + ms * i / n, y, x + ms * (i + 1) / n, y + h, b.c()[i]);
            } else {
                for (int i = 0; i < ms; i++) barC.fill(x + i, y, x + i + 1, y + h, colour(layer, layer.lo + (layer.hi - layer.lo) * i / (ms - 1) + 1));
                tk = new float[]{0, 1000, 2000, 3000, 4000, 5000};
            }
            barC.scale = 0.75f; double end = -9;
            for (float v : tk) {
                double q = b != null ? b.pos(v) : (v - layer.lo) / (layer.hi - layer.lo); if (q > 1) continue;
                String s = Bars.label(layer, v); double w = font.width(s) * 0.75, px = x + q * ms, lx = Math.max(x, Math.min(x + ms - w, px - w / 2));
                if (lx < end + 3) continue;
                end = lx + w; barC.fill((int) Math.min(px, x + ms - 1), y + h, (int) Math.min(px, x + ms - 1) + 1, y + h + 2, 0xFFD0D0D0);
                barC.text(s, (int) (lx / 0.75), (int) ((y + h + 3) / 0.75), 0xFFD0D0D0, true);
            }
            barC.upload(bar);
        }
        barC.draw(g, font, bar);
    }

    /** The bar of the climate maps: a box for every zone there is, its letters in it. */
    private Object zonesOf; private List<Integer> zoneList = List.of();
    private void zones(GuiGraphics g, int x, int y) {
        WeatherState.Grid from = layer == Layer.KOPPEN ? WeatherState.terrain : syn();
        if (from != zonesOf) { zonesOf = from; zoneList = Koppen.present(layer, syn()); }
        int n = zoneList.size(), h = 14;
        for (int i = 0; i < n; i++) {
            int a = x + ms * i / n, b = x + ms * (i + 1) / n, c = Koppen.colour(zoneList.get(i)); String t = Koppen.CODE[zoneList.get(i)];
            boolean light = (c >> 16 & 255) * 3 + (c >> 8 & 255) * 6 + (c & 255) > 1300;
            g.fill(a, y, b, y + h, c);
            float k = Math.min(1f, (b - a - 1) / (float) Math.max(1, font.width(t)));
            if (k < 0.45f) continue;
            g.pose().pushMatrix(); g.pose().translate((a + b) / 2f - k * font.width(t) / 2f, y + 3 + 4 * (1 - k)); g.pose().scale(k, k);
            g.drawString(font, t, 0, 0, light ? 0xFF000000 : 0xFFFFFFFF, false); g.pose().popMatrix();
        }
    }

    // Time slider
    private static MapHistory.Frame past;
    private boolean playing, sliding; private long nextAt;
    private List<MapHistory.Frame> frs = List.of();
    private static final int SLH = 14;
    private int slY() { return my0 + ms + 23; }
    private int slX0() { return mx0 + 26; }
    private int slX1() { return mx0 + ms - 62; }
    static boolean hasPast(Layer l) {
        return switch (l) { case MAXWIND, SNOWH, HAIL, FLOOD, FLOODV, RIVER, ELEV, S_LAND, KOPPEN, S_KOPPEN -> false; default -> true; };
    }
    private Object stamp(WeatherState.Snapshot s) { return past != null ? wide(layer) && world ? past.world : past : s; }

    private void show(MapHistory.Frame f) { if (f == past) return; past = f; if (f != null) MapHistory.look(f); }
    private void place(int i) { show(i >= frs.size() ? null : frs.get(Math.max(0, i))); }
    private int index() {
        if (past == null) return frs.size();
        int i = frs.indexOf(past);
        return i >= 0 ? i : 0;
    }
    private void step(int by) { playing = false; place(Math.max(0, Math.min(frs.size(), index() + by))); }

    private void play() {
        frs = hasPast(layer) ? MapHistory.frames(wide(layer)) : List.of();
        if (world && wide(layer)) frs = frs.stream().filter(f -> f.world != null).toList();
        if (past != null && (frs.isEmpty() || (past.snap == null) != wide(layer))) show(null);
        if (past != null && !frs.contains(past)) show(frs.get(0));
        if (frs.isEmpty()) playing = false;
        if (!playing) return;
        long t = System.currentTimeMillis();
        if (t < nextAt || past != null && (built == null || built.stamp != stamp(WeatherState.latest))) return;
        int i = index();
        if (i >= frs.size()) i = -1;
        place(++i); nextAt = t + (i >= frs.size() ? 1200 : wide(layer) ? 260 : 110);
    }

    private void slider(GuiGraphics g, int mx, int my) {
        int y = slY(), x0 = slX0(), x1 = slX1(), n = frs.size(); boolean over = my >= y && my < y + SLH && mx >= mx0 && mx < mx0 + 18;
        if (n == 0) {
            g.drawString(font, font.plainSubstrByWidth(hasPast(layer) ? "time slider: fills while the model runs" : "this map shows now only", ms), mx0, y + 3, 0xFF808080);
            return;
        }
        g.fill(mx0, y, mx0 + 18, y + SLH, over ? 0x80506080 : 0x60303840);
        if (playing) { g.fill(mx0 + 6, y + 3, mx0 + 8, y + 11, 0xFFFFFF60); g.fill(mx0 + 10, y + 3, mx0 + 12, y + 11, 0xFFFFFF60); }
        else for (int i = 0; i < 5; i++) g.fill(mx0 + 6 + i, y + 2 + i, mx0 + 7 + i, y + 12 - i, 0xFFFFFF60);
        int c = y + SLH / 2, at = placeX(index());
        g.fill(x0, c - 1, x1, c + 1, 0xFF606670); g.fill(x0, c - 1, at, c + 1, 0xFFFFFF60);
        long now = nowT(); int unit = wide(layer) ? 3 * 3600 : 600;
        long first = frs.get(0).t;
        if (now - first > 40L * unit) unit *= 4;
        for (long q = now - unit; q >= first; q -= unit) { int qx = timeX(q); g.fill(qx, c - 3, qx + 1, c + 3, 0xFF909090); }
        g.fill(at - 1, y + 1, at + 2, y + SLH - 1, 0xFFFFFFFF);
        String t = past == null ? "now" : ago(now - past.t);
        g.drawString(font, t, x1 + 8, y + 3, past == null ? 0xFF80E080 : 0xFFFFFF60);
    }
    private static String ago(long s) { return s >= 5400 * 2 ? String.format("-%.1f h", s / 3600.0) : "-" + Math.max(1, Math.round(s / 60.0)) + " min"; }
    private long nowT() {
        try { return java.time.LocalDateTime.parse(WeatherState.modelTime).toEpochSecond(java.time.ZoneOffset.UTC); } catch (RuntimeException e) { return frs.isEmpty() ? 0 : frs.get(frs.size() - 1).t; }
    }
    private int timeX(long t) { long a = frs.get(0).t, b = Math.max(nowT(), a + 1); return slX0() + (int) Math.round((slX1() - slX0()) * Math.max(0, Math.min(1, (t - a) / (double) (b - a)))); }
    private int placeX(int i) { return i >= frs.size() ? slX1() : timeX(frs.get(i).t); }
    private void slideTo(double x) {
        playing = false; int best = frs.size(); double d = Math.abs(x - slX1());
        for (int i = 0; i < frs.size(); i++) { double e = Math.abs(x - placeX(i)); if (e < d) { d = e; best = i; } }
        place(best);
    }
    static String devPast(WeatherMapScreen s, String what) {
        if (what.equals("play")) s.playing = true; else if (what.equals("now")) { s.playing = false; s.show(null); } else s.step(Integer.parseInt(what));
        return s.frs.size() + " frames, " + (MapHistory.bytes() >> 10) + " KB, at " + s.index();
    }

    // weather stations on the local map: a click opens the graphs
    private List<dev.mcweather.station.StationLog.Info> spots = List.of();
    private void stations(GuiGraphics g, int mx, int my) {
        spots = ltg || wide(layer) ? List.of() : dev.mcweather.station.StationLog.all();
        var on = inMap(mx, my) ? stationAt(mx, my) : null;
        for (var i : spots) if (i != on) mast(g, i, 0xFFFFFFFF);
        if (on != null) mast(g, on, 0xFFFFFF60);
    }
    /** A mast with an anemometer on top, its foot at the station. */
    private void mast(GuiGraphics g, dev.mcweather.station.StationLog.Info i, int col) {
        int x = sx(i.pos().getX() + 0.5), y = sy(i.pos().getZ() + 0.5);
        if (x < mx0 - 6 || y < my0 - 1 || x > mx0 + ms + 6 || y > my0 + ms + 12) return;
        g.fill(x - 5, y - 11, x + 6, y - 6, 0xFF000000); g.fill(x - 1, y - 6, x + 2, y - 1, 0xFF000000); g.fill(x - 3, y - 2, x + 4, y + 2, 0xFF000000);
        g.fill(x - 4, y - 9, x + 5, y - 8, col); g.fill(x, y - 9, x + 1, y, col); g.fill(x - 2, y - 1, x + 3, y + 1, col);
        g.fill(x - 4, y - 10, x - 2, y - 7, 0xFFFF5040); g.fill(x + 3, y - 10, x + 5, y - 7, 0xFFFF5040);
    }
    private dev.mcweather.station.StationLog.Info stationAt(double mx, double my) {
        dev.mcweather.station.StationLog.Info best = null; double bd = 8 * 8;
        for (var i : spots) {
            double dx = sx(i.pos().getX() + 0.5) - mx, dy = sy(i.pos().getZ() + 0.5) - 5 - my, d = dx * dx + dy * dy;
            if (d <= bd) { bd = d; best = i; }
        }
        return best;
    }
    private boolean stationTip(GuiGraphics g, int mx, int my) {
        var i = stationAt(mx, my); if (i == null) return false;
        String at = i.pos().getX() + " " + i.pos().getY() + " " + i.pos().getZ(), l1 = i.name().isEmpty() ? "Weather station" : i.name(), l3 = "no reading yet";
        if (i.last() != null) { float[] v = i.last().v(); l3 = dev.mcweather.Units.text(String.format("%.1f °C   %.1f m/s from %s", v[0], v[4], StationScreen.compass(v[5]))); }
        String l4 = "click: graphs";
        int w = Math.max(Math.max(font.width(l1), font.width(at)), Math.max(font.width(l3), font.width(l4))) + 8; int[] c = tip(mx, my, w, 46); int bx = c[0], by = c[1];
        g.fill(bx, by, bx + w, by + 46, 0xD0000000);
        g.drawString(font, l1, bx + 4, by + 3, 0xFFFFFF60); g.drawString(font, at, bx + 4, by + 14, 0xFFA0A0A0);
        g.drawString(font, l3, bx + 4, by + 25, 0xFFFFFFFF); g.drawString(font, l4, bx + 4, by + 36, 0xFF8FC8FF);
        return true;
    }

    private void hover(GuiGraphics g, WeatherState.Snapshot s, int mx, int my) {
        if (stationTip(g, mx, my)) return;
        double x = dX0 + (mx - mx0 + 0.5) / ms * dSpan, z = dZ0 + (my - my0 + 0.5) / ms * dSpan;
        WeatherState.Grid gr = s.at(x, z);
        String l1 = String.format("x %d  z %d", (int) x, (int) z) + (wide(layer) && !ltg ? "  " + Latitudes.name(Latitudes.at(z), 1) : "");
        WeatherState.Grid syn = syn();
        if (wide(layer) && syn != null && syn.contains(x, z)) {
            float u5 = syn.sample("wx500", x, z), w5 = syn.sample("wz500", x, z), z5 = syn.sample("z500", x, z);
            String t = String.format("%.0f hPa", syn.sample("mslp", x, z));
            if (!Float.isNaN(z5)) t += String.format("   500 hPa: %.0f m, %.0f m/s from %s", z5, Math.sqrt(u5 * u5 + w5 * w5), compass(u5, w5));
            float v = value(syn, layer, x, z);
            String t2 = layer == Layer.SYNOP || layer == Layer.JET500 ? "" : (world ? layer.title.replace("3200", "8192") : layer.title) + ": "
                    + (layer == Layer.S_KOPPEN ? Koppen.text(v) : Float.isNaN(v) ? "–" : shown(layer, v));
            if (layer == Layer.S_WIND || layer == Layer.S_CWIND) t2 += " from " + compass(syn.sample(arrowFields(layer)[0], x, z), syn.sample(arrowFields(layer)[1], x, z));
            int w = Math.max(Math.max(font.width(l1), font.width(t)), font.width(t2)) + 8, bh = t2.isEmpty() ? 24 : 35;
            int[] at = tip(mx, my, w, bh); int bx = at[0], by = at[1];
            g.fill(bx, by, bx + w, by + bh, 0xD0000000);
            g.drawString(font, t2, bx + 4, by + 25, 0xFFFFFF60);
            g.drawString(font, l1, bx + 4, by + 3, 0xFFA0A0A0);
            g.drawString(font, t, bx + 4, by + 14, 0xFFFFFF60);
            return;
        }
        String l2, l3 = "", l4 = "", l5 = "";
        if (gr == null) l2 = "outside the model";
        else {
            var here = Micro.at(gr, x, z);
            float u = here.wx, w = here.wz;
            l2 = dev.mcweather.Units.text(String.format("%.1f °C   grid %d (%.0f m)", here.t, gr.id(), gr.dx() * dev.mcweather.link.WorldScale.h));
            l3 = String.format("wind %.1f m/s from %s", Math.sqrt(u * u + w * w), compass(u, w));
            l4 = String.format("rain %.2f  snow %.2f mm/h", here.rain, here.snow);
            float v = value(gr, layer, x, z);
            l5 = layer.title + ": " + (layer == Layer.KOPPEN ? Koppen.text(v) : Float.isNaN(v) ? "–" : shown(layer, v));
        }
        int w = Math.max(Math.max(Math.max(font.width(l1), font.width(l2)), Math.max(font.width(l3), font.width(l4))), font.width(l5)) + 8;
        int[] at = tip(mx, my, w, 57); int bx = at[0], by = at[1];
        g.fill(bx, by, bx + w, by + 57, 0xD0000000);
        g.drawString(font, l5, bx + 4, by + 47, 0xFFFFFF60);
        g.drawString(font, l1, bx + 4, by + 3, 0xFFA0A0A0);
        g.drawString(font, l2, bx + 4, by + 14, 0xFFFFFFFF);
        g.drawString(font, l3, bx + 4, by + 25, 0xFFFFFFFF);
        g.drawString(font, l4, bx + 4, by + 36, 0xFFFFFFFF);
    }

    // Lightning tab
    private static final double[] AGE_MIN = {1, 5, 10, 20, 40, 60};
    private static final int[] AGE_COL = {0xFFFFFFFF, 0xFFFFF040, 0xFFFFA020, 0xFFFF3020, 0xFFC02090, 0xFF7088B0};
    private static final String[] AGE_LBL = {"< 1 min", "1–5 min", "5–10 min", "10–20 min", "20–40 min", "40–60 min"};

    private static int ageCol(double ageS) {
        double m = ageS / 60;
        for (int i = 0; i < AGE_MIN.length; i++) if (m < AGE_MIN[i]) return AGE_COL[i];
        return AGE_COL[AGE_COL.length - 1];
    }

    /**
     * Ground strike: a plus (positive: plus in a box), cloud-to-cloud: a hollow diamond; size grows with the current.
     */
    private static void symbol(GuiGraphics g, StrikeLog.Kind k, int x, int y, float kA, int col, boolean big) {
        int r = (int) Math.round(2 + Math.min(3.0, Math.abs(kA) / 40.0)) + (big ? 2 : 0);
        int o = 0xFF000000;
        if (k == StrikeLog.Kind.IC) {
            for (int pass = 0; pass < 2; pass++) {
                int c = pass == 0 ? o : col, w = pass == 0 ? 3 : 1, d = pass == 0 ? 1 : 0;
                line(g, x - r - d, y - d, x - d, y - r - d, c, w); line(g, x - d, y - r - d, x + r - d, y - d, c, w);
                line(g, x + r - d, y - d, x - d, y + r - d, c, w); line(g, x - d, y + r - d, x - r - d, y - d, c, w);
            }
            return;
        }
        fill(g, x - r - 1, y - 2, x + r + 2, y + 3, o); fill(g, x - 2, y - r - 1, x + 3, y + r + 2, o);
        fill(g, x - r, y - 1, x + r + 1, y + 2, col);  fill(g, x - 1, y - r, x + 2, y + r + 1, col);
        if (k == StrikeLog.Kind.POS_CG) {
            int b = r + 2;
            fill(g, x - b - 1, y - b - 1, x + b + 2, y - b + 1, o); fill(g, x - b - 1, y + b, x + b + 2, y + b + 2, o);
            fill(g, x - b - 1, y - b - 1, x - b + 1, y + b + 2, o); fill(g, x + b, y - b - 1, x + b + 2, y + b + 2, o);
            fill(g, x - b, y - b, x + b + 1, y - b + 1, col); fill(g, x - b, y + b, x + b + 1, y + b + 1, col);
            fill(g, x - b, y - b, x - b + 1, y + b + 1, col); fill(g, x + b, y - b, x + b + 1, y + b + 1, col);
        }
    }

    private static double ltgNow() { return past != null && past.snap != null ? past.snap.modelSeconds() : StrikeLog.now(); }
    private static List<StrikeLog.Strike> hits() { return past != null && past.snap != null ? StrikeLog.at(ltgNow()) : StrikeLog.recent(); }
    private List<Object> stKey;
    private void strikes(GuiGraphics g) {
        double now = ltgNow();
        long wall = System.currentTimeMillis();
        List<StrikeLog.Strike> all = hits();
        List<Object> key = List.of(all.size(), all.isEmpty() ? 0 : all.get(all.size() - 1), Math.floor(now / 5), dX0, dZ0, dSpan);   // colours go by age: every 5 s
        if (!key.equals(stKey)) {
            stKey = key; to = new MapCanvas(mx0, my0, ms, ms);
            try {
                for (StrikeLog.Strike st : all) {
                    int x = sx(st.x()), y = sy(st.z());
                    if (x < mx0 - 8 || y < my0 - 8 || x > mx0 + ms + 8 || y > my0 + ms + 8) continue;
                    symbol(g, st.kind(), x, y, st.kA(), ageCol(Math.max(0, now - st.modelS())), false);
                }
                to.upload(strk);
            } finally { to = null; }
        }
        strk.draw(g, mx0, my0, ms, ms);
        for (StrikeLog.Strike st : all) {
            if (past != null || wall - st.wallMs() >= 2000) continue;
            int x = sx(st.x()), y = sy(st.z());
            double ws = (wall - st.wallMs()) / 1000.0;       // fresh strike: a ring that grows and fades over 2 s
            if (ws < 2) {
                int rr = (int) (4 + ws * 8), al = (int) (255 * (1 - ws / 2));
                int c = (al << 24) | 0xFFFFFF;
                g.fill(x - rr, y - rr, x + rr + 1, y - rr + 1, c); g.fill(x - rr, y + rr, x + rr + 1, y + rr + 1, c);
                g.fill(x - rr, y - rr, x - rr + 1, y + rr + 1, c); g.fill(x + rr, y - rr, x + rr + 1, y + rr + 1, c);
            }
        }
        if (sel != null) {
            int x = sx(sel.x()), y = sy(sel.z()), r = 9;
            int c = 0xFF40FFFF;
            line(g, x - r, y - r, x + r, y - r, c, 1); line(g, x - r, y + r, x + r, y + r, c, 1);
            line(g, x - r, y - r, x - r, y + r, c, 1); line(g, x + r, y - r, x + r, y + r, c, 1);
        }
    }

    private StrikeLog.Strike nearestStrike(double mx, double my, double maxPx) {
        StrikeLog.Strike best = null;
        double bd = maxPx * maxPx;
        for (StrikeLog.Strike st : hits()) {
            double dx = sx(st.x()) - mx, dy = sy(st.z()) - my, d = dx * dx + dy * dy;
            if (d <= bd) { bd = d; best = st; }
        }
        return best;
    }

    private static String ago(double s) {
        if (s < 60) return String.format("%.0f s", s);
        if (s < 3600) return String.format("%d min %02d s", (int) (s / 60), (int) (s % 60));
        return String.format("%.1f h", s / 3600);
    }

    private static String kindName(StrikeLog.Kind k) {
        return switch (k) { case NEG_CG -> "Ground strike (−)"; case POS_CG -> "Ground strike (+)"; case IC -> "Cloud-to-cloud flash"; };
    }

    /** Legend and counts of the lightning tab; returns the y below it. */
    private int ltgPanel(GuiGraphics g, int x, int y) {
        y = para(g, "Lightning, last model hour", x, y, 0xFFFFFFFF) + 2;
        g.fill(x - 3, y - 2, x + 2 * COLW - 3, y + 4 * 12 + 2, 0x80283038);
        symbol(g, StrikeLog.Kind.NEG_CG, x + 5, y + 4, 30, 0xFFFFFFFF, false);
        g.drawString(font, "ground, negative", x + 16, y, 0xFFD0D0D0); y += 12;
        symbol(g, StrikeLog.Kind.POS_CG, x + 5, y + 4, 30, 0xFFFFFFFF, false);
        g.drawString(font, "ground, positive", x + 16, y, 0xFFD0D0D0); y += 12;
        symbol(g, StrikeLog.Kind.IC, x + 5, y + 4, 30, 0xFFFFFFFF, false);
        g.drawString(font, "cloud to cloud", x + 16, y, 0xFFD0D0D0); y += 12;
        g.drawString(font, "bigger = stronger", x + 16, y, 0xFF909090); y += 14;
        for (int i = 0; i < AGE_COL.length; i++) {
            g.fill(x, y + 1, x + 10, y + 8, 0xFF000000); g.fill(x + 1, y + 2, x + 9, y + 7, AGE_COL[i]);
            g.drawString(font, AGE_LBL[i], x + 16, y, 0xFFD0D0D0); y += 10;
        }
        y += 4;
        List<StrikeLog.Strike> all = hits();
        double now = ltgNow();
        int neg = 0, pos = 0, ic = 0, last10 = 0;
        float maxA = 0;
        for (StrikeLog.Strike st : all) {
            switch (st.kind()) { case NEG_CG -> neg++; case POS_CG -> pos++; case IC -> ic++; }
            if (now - st.modelS() < 600) last10++;
            if (st.kind() != StrikeLog.Kind.IC) maxA = Math.max(maxA, Math.abs(st.kA()));
        }
        g.drawString(font, String.format("ground − %d   + %d", neg, pos), x, y, 0xFFFFFFFF); y += 10;
        g.drawString(font, String.format("cloud to cloud %d", ic), x, y, 0xFFFFFFFF); y += 10;
        y = para(g, String.format("last 10 min: %d (%.1f/min)", last10, last10 / 10.0), x, y, 0xFFD0D0D0);
        if (maxA > 0) y = para(g, String.format("strongest ground: %.0f kA", maxA), x, y, 0xFFD0D0D0);
        y += 4;
        g.drawString(font, "click a strike: details", x, y, 0xFF808080); y += 10;
        y = para(g, "TAB: next tab  up/down: map", x, y, 0xFF808080);
        return y;
    }

    /** Short readout of the strike under the mouse; false when there is none. */
    private boolean strikeTip(GuiGraphics g, int mx, int my) {
        StrikeLog.Strike st = nearestStrike(mx, my, 6);
        if (st == null) return false;
        String t = String.format("%s  %s  %s ago", kindName(st.kind()), kA(st), ago(Math.max(0, ltgNow() - st.modelS())));
        int w = font.width(t) + 8; int[] at = tip(mx, my, w, 13); int bx = at[0], by = at[1];
        g.fill(bx, by, bx + w, by + 13, 0xD0000000);
        g.drawString(font, t, bx + 4, by + 3, ageCol(ltgNow() - st.modelS()));
        return true;
    }

    private static String kA(StrikeLog.Strike st) {
        return st.kind() == StrikeLog.Kind.IC ? String.format("~%.0f kA", Math.abs(st.kA())) : String.format("%+.0f kA", st.kA());
    }

    /** Details of the clicked strike. */
    private void strikeInfo(GuiGraphics g, int x, int y, Player p) {
        if (sel == null) return;
        List<String> ln = new ArrayList<>();
        List<Integer> co = new ArrayList<>();
        double age = Math.max(0, ltgNow() - sel.modelS());
        ln.add(kindName(sel.kind())); co.add(ageCol(age));
        ln.add("Peak current: " + kA(sel) + (sel.kind() == StrikeLog.Kind.IC ? " (estimate)" : "")); co.add(0xFFFFFFFF);
        ln.add("Model time: " + (sel.iso().isEmpty() ? "?" : sel.iso().replace('T', ' '))); co.add(0xFFFFFFFF);
        ln.add("  " + ago(age) + " ago (model)"); co.add(0xFFD0D0D0);
        ln.add("Real time: " + new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date(sel.wallMs()))
                + "  (" + ago((System.currentTimeMillis() - sel.wallMs()) / 1000.0) + " ago)"); co.add(0xFFD0D0D0);
        if (p != null) {
            double dx = sel.x() - p.getX(), dz = sel.z() - p.getZ(), d = Math.sqrt(dx * dx + dz * dz);
            double deg = (Math.toDegrees(Math.atan2(dx, -dz)) + 360) % 360;
            String[] dir = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
            ln.add(String.format("From you: %.0f blocks %s (%.1f km)", d, dir[(int) Math.round(deg / 45) % 8],
                    d * dev.mcweather.link.WorldScale.h / 1000)); co.add(0xFFFFFFFF);
        }
        ln.add(String.format("At x %d  y %d  z %d", (int) Math.floor(sel.x()), (int) Math.floor(sel.y()), (int) Math.floor(sel.z()))); co.add(0xFFD0D0D0);
        for (String s : wrap((sel.kind() == StrikeLog.Kind.IC ? "Where: " : "Hit: ") + sel.target(), PW - 8)) { ln.add(s); co.add(0xFFFFFF60); }
        if (!sel.hits().isEmpty()) for (String s : wrap("Victims: " + sel.hits(), PW - 8)) { ln.add(s); co.add(0xFFFF6060); }
        else if (sel.server()) { ln.add("Nobody hurt"); co.add(0xFF909090); }
        int h = ln.size() * 10 + 8;
        y = Math.max(5, Math.min(y, height - h - 2));
        g.fill(x - 3, y - 3, x + PW, y + h, 0xFF101418);
        g.fill(x - 3, y - 3, x + PW, y - 2, ageCol(age));
        for (int i = 0; i < ln.size(); i++) g.drawString(font, ln.get(i), x + 1, y + 2 + i * 10, co.get(i));
    }

    private List<String> wrap(String t, int w) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String word : t.split(" ")) {
            String nx = cur.isEmpty() ? word : cur + " " + word;
            if (font.width(nx) > w && !cur.isEmpty()) { out.add(cur.toString()); cur = new StringBuilder("  " + word); }
            else cur = new StringBuilder(nx);
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    private static String compass(float u, float w) {
        // wind comes FROM the opposite of its direction; north = -z
        double deg = Math.toDegrees(Math.atan2(-u, w));
        String[] d = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return d[(int) Math.floorMod(Math.round(deg / 45.0), 8)];
    }

    record Centre(double x, double z, float hpa, boolean low) {}

    /** H and L at the pressure centres of the synoptic chart (Centres). */
    static java.util.List<Centre> findCentres(WeatherState.Grid gr) {
        float[] f = gr.fields().get("mslp"); int n = gr.n();
        return f == null ? List.of() : Centres.find(f, n).stream().map(c -> new Centre(gr.x0() + (c.cell() % n + 0.5) * gr.dx(), gr.z0() + (c.cell() / n + 0.5) * gr.dx(), f[c.cell()], c.low())).toList();
    }

    private WeatherState.Grid ceOf; private java.util.List<Centre> ce;
    private void centres(GuiGraphics g, WeatherState.Grid gr) {
        if (ceOf != gr) { ceOf = gr; ce = findCentres(gr); }
        for (Centre c : ce) {
            int qx = sx(c.x), qz = sy(c.z);
            if (qx < mx0 || qz < my0 || qx > mx0 + ms || qz > my0 + ms) continue;
            qx = Math.max(mx0 + 15, Math.min(mx0 + ms - 15, qx)); qz = Math.max(my0 + 9, Math.min(my0 + ms - 11, qz));
            String t = c.low ? "L" : "H";
            g.drawString(font, t, qx - font.width(t) / 2, qz - 8, c.low ? 0xFFFF4040 : 0xFF4080FF);
            String p = String.format("%.0f", c.hpa);
            g.drawString(font, p, qx - font.width(p) / 2, qz + 2, 0xFFFFFFFF);
        }
    }

    private void box(GuiGraphics g, WeatherState.Grid gr, int col) {
        int x0 = sx(gr.x0()), z0 = sy(gr.z0()), x1 = sx(gr.x0() + gr.n() * gr.dx()), z1 = sy(gr.z0() + gr.n() * gr.dx());
        g.fill(x0, z0, x1, z0 + 1, col); g.fill(x0, z1 - 1, x1, z1, col);
        g.fill(x0, z0, x0 + 1, z1, col); g.fill(x1 - 1, z0, x1, z1, col);
    }

    interface GridAt { WeatherState.Grid at(double x, double z); }

    /** Strong upper winds: shorter arrows per m/s. */
    static boolean fast(Layer l) { return l == Layer.JET500 || l == Layer.S_CWIND || l == Layer.S_W850 || l == Layer.S_JET250 || l == Layer.S_T850 || l == Layer.S_THE850; }

    private static MapCanvas arrows(GridAt s, Layer l, String fu, String fw, double x0, double z0, double span, int ms) {
        int step = 24, side = (int) Math.round(ms * MARGIN); double st = step * span / ms, k = ms / span;
        MapCanvas c = new MapCanvas(0, 0, side, side);
        for (double z = Math.ceil(z0 / st) * st; z < z0 + span * MARGIN; z += st)
            for (double x = Math.ceil(x0 / st) * st; x < x0 + span * MARGIN; x += st) {
                WeatherState.Grid gr = s.at(x, z);
                if (gr == null) continue;
                float u, w;
                if (!wide(l) && fu.equals("wx")) { var here = Micro.at(gr, x, z); u = here.wx; w = here.wz; }
                else { u = gr.sample(fu, x, z); w = gr.sample(fw, x, z); }
                double sp = Math.sqrt(u * u + w * w);
                if (!(sp > 0.2)) continue;
                double len = Math.min(step * 0.9, 4 + sp * (fast(l) ? 0.4 : 1.2)), ux = u / sp, uz = w / sp;
                int ax = (int) Math.round((x - x0) * k), az = (int) Math.round((z - z0) * k);
                double hx = ax + ux * len / 2, hz = az + uz * len / 2;
                int col = 0xE0000000;
                c.line(ax - ux * len / 2, az - uz * len / 2, hx, hz, col, 1);
                c.line(hx, hz, hx - (ux * 0.8 - uz * 0.5) * 4, hz - (uz * 0.8 + ux * 0.5) * 4, col, 1);
                c.line(hx, hz, hx - (ux * 0.8 + uz * 0.5) * 4, hz - (uz * 0.8 - ux * 0.5) * 4, col, 1);
            }
        return c;
    }

    private static MapCanvas to;
    private static void fill(GuiGraphics g, int x0, int y0, int x1, int y1, int col) { if (to != null) to.fill(x0, y0, x1, y1, col); else g.fill(x0, y0, x1, y1, col); }
    private void text(GuiGraphics g, String t, int x, int y, int col) { text(g, t, x, y, col, true); }
    private void text(GuiGraphics g, String t, int x, int y, int col, boolean shadow) { if (to != null) to.text(t, x, y, col, shadow); else g.drawString(font, t, x, y, col, shadow); }

    private static void line(GuiGraphics g, double x0, double y0, double x1, double y1, int col, int w) {
        int n = (int) Math.max(1, Math.ceil(Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0))));
        if (to != null) { to.line(x0, y0, x1, y1, col, w); return; }
        boxes += n + 1;
        for (int i = 0; i <= n; i++) {
            int x = (int) Math.round(x0 + (x1 - x0) * i / n), y = (int) Math.round(y0 + (y1 - y0) * i / n);
            g.fill(x, y, x + w, y + w, col);
        }
    }

    @Override
    public boolean keyPressed(KeyEvent e) {
        int k = e.key();
        List<Layer> ll = rows();
        int nl = ll.size(), at = Math.max(0, ll.indexOf(layer));
        if (k >= GLFW.GLFW_KEY_1 && k <= GLFW.GLFW_KEY_9 && k - GLFW.GLFW_KEY_1 < nl) { pick(ll.get(k - GLFW.GLFW_KEY_1)); return true; }
        if (k == GLFW.GLFW_KEY_LEFT) { step(-1); return true; }
        if (k == GLFW.GLFW_KEY_RIGHT) { step(1); return true; }
        if (k == GLFW.GLFW_KEY_SPACE) { playing = !playing && !frs.isEmpty(); return true; }
        if (k == GLFW.GLFW_KEY_TAB) { openTab((curTab() + 1) % 3); return true; }
        if (k == GLFW.GLFW_KEY_DOWN) { pick(ll.get((at + 1) % nl)); return true; }
        if (k == GLFW.GLFW_KEY_UP) { pick(ll.get((at + nl - 1) % nl)); return true; }
        if (k == GLFW.GLFW_KEY_ESCAPE && sndOver) { sndOpen = false; return true; }
        if (k == GLFW.GLFW_KEY_ESCAPE && ltg && sel != null) { sel = null; return true; }
        if (k == GLFW.GLFW_KEY_C && minecraft.player != null) { cx = minecraft.player.getX(); cz = minecraft.player.getZ(); return true; }
        if (k == GLFW.GLFW_KEY_T && !Double.isNaN(pickX) && minecraft.player != null && minecraft.hasSingleplayerServer()) {
            teleport(pickX, pickZ); onClose(); return true;
        }
        if (ArwenWeatherClient.MAP_KEY.matches(e)) { onClose(); return true; }
        return super.keyPressed(e);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean dbl) {
        int rx = mx0 + ms + 12;
        if (e.button() == 0 && overClose(e.x(), e.y())) { sndOpen = false; return true; }
        if (e.button() == 0 && !frs.isEmpty() && e.y() >= slY() && e.y() < slY() + SLH && e.x() >= mx0 && e.x() < mx0 + ms) {
            if (e.x() < mx0 + 18) playing = !playing;
            else if (e.x() > slX1() + 5) { playing = false; show(null); }
            else { sliding = true; slideTo(e.x()); }
            return true;
        }
        if (tabY0 >= 0 && e.x() >= rx - 3 && e.x() < rx - 3 + 3 * COLW && e.y() >= tabY0 && e.y() < tabY0 + TABH) {
            openTab((int) ((e.x() - rx + 3) / COLW));
            return true;
        }
        if (!ltg && rsX >= 0 && e.button() == 0 && e.x() >= rsX && e.x() < rsX + RW && e.y() >= rsY && e.y() < rsY + RH) { resetClick(); return true; }
        if (wbX >= 0 && e.button() == 0 && e.x() >= wbX && e.x() < wbX + WBW && e.y() >= wbY && e.y() < wbY + TABH) { worldClick(); return true; }
        if (stX >= 0 && e.button() == 0 && e.x() >= stX && e.x() < stX + WBW && e.y() >= stY && e.y() < stY + TABH) { minecraft.setScreen(new StationListScreen(this)); return true; }
        for (Item i : menu) if (e.x() >= i.x && e.x() < i.x + LCW && e.y() >= i.y && e.y() < i.y + rowH) { pick(i.l); return true; }
        if (e.button() == 0 && e.x() >= mx0 && e.y() >= my0 && e.x() < mx0 + ms && e.y() < my0 + ms) { pressX = e.x(); pressY = e.y(); }
        else pressX = -1;
        return super.mouseClicked(e, dbl);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent e) {
        if (sliding) { sliding = false; return true; }
        if (pressX >= 0 && e.button() == 0 && Math.abs(e.x() - pressX) + Math.abs(e.y() - pressY) < 4 && dSpan > 0) {
            double x = dX0 + (e.x() - mx0) / ms * dSpan, z = dZ0 + (e.y() - my0) / ms * dSpan;
            pressX = -1;
            if (ltg) { sel = nearestStrike(e.x(), e.y(), 7); return true; }
            var st = stationAt(e.x(), e.y()); if (st != null) { minecraft.setScreen(new StationScreen(st.pos(), this)); return true; }
            pickX = x; pickZ = z; sndOpen = true;
            if (minecraft.hasSingleplayerServer()) minecraft.getSingleplayerServer().execute(() -> {
                if (!dev.mcweather.ArwenWeather.probe(x, z))
                    WeatherState.probe = WeatherState.Probe.note(0, x, z, "sidecar not connected");
            });
            else WeatherState.probe = WeatherState.Probe.note(0, x, z, "profiles need a singleplayer world");
            return true;
        }
        pressX = -1;
        return super.mouseReleased(e);
    }

    /**
     * Last clicked map point (blocks), on either map: T teleports there even where the model has no sounding (the
     * synoptic chart reaches far outside the model domain).
     */
    static void preset(String name) {
        if (name.equals("LIGHTNING")) { ltg = true; layer = ltgBg; return; }
        ltg = false; layer = Layer.valueOf(name); tabLayer[view(layer)] = layer;
    }

    static double pickX = Double.NaN, pickZ = Double.NaN;

    /** Teleport the singleplayer player onto the ground at the sounding point (generates the chunk if needed). */
    private void teleport(double x, double z) {
        java.util.UUID id = minecraft.player.getUUID();
        var srv = minecraft.getSingleplayerServer();
        srv.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = srv.getPlayerList().getPlayer(id);
            if (sp == null) return;
            net.minecraft.server.level.ServerLevel lv = sp.level();
            int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
            lv.getChunk(bx >> 4, bz >> 4);
            int y = lv.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, bx, bz);
            sp.teleportTo(lv, bx + 0.5, y + 0.1, bz + 0.5, java.util.Set.of(), sp.getYRot(), sp.getXRot(), true);
        });
    }

    // Skew-T log-P
    private static final double RD = 287.04, CP = 1005.7, LV = 2.501e6, EPS = 0.622, G0 = 9.81;
    private static double es(double tc) { return 6.112 * Math.exp(17.67 * tc / (tc + 243.5)); }        // hPa
    private static double rs(double tc, double p) { double e = es(tc); return EPS * e / Math.max(p - e, 1e-3); }
    private static double tdFromE(double e) { double l = Math.log(e / 6.112); return 243.5 * l / (17.67 - l); }
    /** Saturated (pseudo-adiabatic) lapse in d T / d ln p, T in K. */
    private static double moist(double tk, double p) {
        double r = rs(tk - 273.15, p);
        return (RD * tk + LV * r) / (CP + LV * LV * r * EPS / (RD * tk * tk));
    }
    /** Parcel from (t, p0) to p1 along a moist adiabat, °C. */
    private static double moistTo(double tc, double p0, double p1) {
        double tk = tc + 273.15; int n = Math.max(2, (int) Math.ceil(Math.abs(Math.log(p1 / p0)) / 0.01));
        double dl = Math.log(p1 / p0) / n, p = p0;
        for (int i = 0; i < n; i++) {
            double k1 = moist(tk, p), pm = p * Math.exp(dl / 2), k2 = moist(tk + k1 * dl / 2, pm);
            tk += k2 * dl; p *= Math.exp(dl);
        }
        return tk - 273.15;
    }

    private int stPb, stPt, stX0, stW, stY1, stH;
    private double stTl, stTr;
    private double ly(double p) { return stY1 - Math.log(stPb / p) / Math.log((double) stPb / stPt) * stH; }
    // skew in kelvin, not pixels, and as SHARPpy draws it: tan(100/3 deg) of the 100 K wide chart over 1050-100 hPa
    private static final double SKEW = Math.tan(Math.toRadians(100 / 3.0)) * 100 / Math.log(10.5);
    private double lx(double tc, double p) { return stX0 + (tc - stTl + SKEW * Math.log(stPb / p)) / (stTr - stTl) * stW; }

    private void curve(GuiGraphics g, java.util.function.DoubleUnaryOperator tOfP, double p0, double p1, int col, boolean dash) {
        int n = 40; double px = lx(tOfP.applyAsDouble(p0), p0), py = ly(p0);
        for (int i = 1; i <= n; i++) {
            double p = p0 * Math.pow(p1 / p0, (double) i / n), qx = lx(tOfP.applyAsDouble(p), p), qy = ly(p);
            if (!dash || (i & 1) == 0) line(g, px, py, qx, qy, col, 1);
            px = qx; py = qy;
        }
    }

    /**
     * Skew-T log-P of the picked column: T, dew point, surface parcel, wind barbs, cloud/precip bars, cursor readout.
     */
    private void profile(GuiGraphics g, int x, int y, int h, int mx, int my) {
        final int yTop = y;
        g.drawString(font, past != null ? "Skew-T of now" : !Double.isNaN(pickX) ? "Skew-T (T = teleport there)" : "Skew-T (click the map)", x, y, 0xFFFFFFFF); y += 12;
        WeatherState.Probe pr = WeatherState.probe;
        if (pr == null && Double.isNaN(pickX)) { g.drawString(font, "no point picked yet", x, y, 0xFF808080); return; }
        double lx = pr != null && !Double.isNaN(pr.x()) ? pr.x() : pickX, lz = pr != null && !Double.isNaN(pr.x()) ? pr.z() : pickZ;
        g.drawString(font, String.format("x %d  z %d", (int) lx, (int) lz) + (pr != null && pr == SoundingExporter.saved ? "  (saved)" : ""), x, y, 0xFFA0A0A0); y += 10;
        if (pr == null) return;
        if (!pr.ok() || pr.temp() == null || pr.temp().length < 2) { g.drawString(font, pr.msg(), x, y, pr.id() == WeatherState.probeWanted ? 0xFFE0E060 : 0xFFE06060); return; }
        List<Object> key = List.of(pr, x, y, h, width, height, dev.mcweather.Units.fahrenheit);
        if (!key.equals(pfKey)) {
            pfKey = key; pfC = to = new MapCanvas(x - 2, y, width - x + 2, height - y);
            try { sounding(g, pr, x, y, yTop, h); to.upload(prof); } finally { to = null; }
        }
        pfC.draw(g, font, prof);
        float[] p = pr.p(), t = pr.temp(), d = pr.dew(), hm = pr.heightM(); double[] tp = pfTp;
        int nl = p.length, py0 = pfY0, px1 = stX0 + stW, ly0 = stY1 + 12;
        double gm = hm[0] - (hm.length > 1 ? (hm[1] - hm[0]) / 2 : 0);
        if (mx >= x && mx < px1 + 24 && my >= py0 && my < stY1) {
            double pc = stPb * Math.exp(-(stY1 - my) / (double) stH * Math.log((double) stPb / stPt));
            int i = 0; while (i + 2 < nl && p[i + 1] > pc) i++;
            float u = pr.wx()[i], w = pr.wz()[i];
            g.fill(stX0, my, px1, my + 1, 0x80FFFFFF);
            String a = String.format("%.0f hPa  %.1f km  y %d", p[i], (hm[i] - gm) / 1000, Math.round(pr.y()[i]));
            String b = String.format("%.1f / %.1f %s  RH %.0f%%  parcel %.1f", dev.mcweather.Units.t(t[i]), dev.mcweather.Units.t(d[i]), dev.mcweather.Units.unit(), 100 * pr.rh()[i], dev.mcweather.Units.t(tp[i]));
            String c = String.format("%.1f m/s %s  cl %.2f pr %.2f g/kg", Math.sqrt(u * u + w * w), compass(u, w), pr.cloud()[i], pr.precip()[i]);
            g.drawString(font, a, x, ly0 + 12, 0xFFFFFFFF); g.drawString(font, b, x, ly0 + 22, 0xFFFFFFFF); g.drawString(font, c, x, ly0 + 32, 0xFFFFFFFF);
        }
    }

    private List<Object> pfKey; private MapCanvas pfC; private double[] pfTp; private int pfY0;
    /** Everything of the sounding that stays the same until another one comes. */
    private void sounding(GuiGraphics g, WeatherState.Probe pr, int x, int y, int yTop, int h) {
        float[] p = pr.p(), t = pr.temp(), d = pr.dew(), hm = pr.heightM();
        int nl = p.length;
        double gm = hm[0] - (hm.length > 1 ? (hm[1] - hm[0]) / 2 : 0);

        // surface parcel: LCL, CAPE, CIN
        double t0 = t[0], d0 = Math.min(d[0], t0), p0 = p[0];
        double tl = d0 - (0.001296 * d0 + 0.1963) * (t0 - d0);
        double plcl = p0 * Math.pow((tl + 273.15) / (t0 + 273.15), CP / RD);
        double[] tp = new double[nl];
        for (int i = 0; i < nl; i++)
            tp[i] = p[i] >= plcl ? (t0 + 273.15) * Math.pow(p[i] / p0, RD / CP) - 273.15 : moistTo(tl, plcl, p[i]);
        // CIN = negative area below the LFC only; with no LFC there is no CIN to overcome (shown as "-")
        double cape = 0, cin = 0, below = 0; boolean freed = false;
        for (int i = 0; i + 1 < nl; i++) {
            double tv = (t[i] + t[i + 1]) / 2 + 273.15, b = G0 * ((tp[i] + tp[i + 1]) / 2 + 273.15 - tv) / tv * (hm[i + 1] - hm[i]);
            if (b > 0) { if (!freed) { cin = below; freed = true; } cape += b; } else if (!freed) below += b;
        }
        double ylcl = Double.NaN;
        for (int i = 0; i + 1 < nl; i++) if (p[i] >= plcl && p[i + 1] < plcl) { ylcl = pr.y()[i] + (pr.y()[i + 1] - pr.y()[i]) * (p[i] - plcl) / (p[i] - p[i + 1]); break; }

        float u0 = pr.wx()[0], w0 = pr.wz()[0];
        text(g, String.format("grid %d (%.0f m)  ground y %d", pr.grid(), pr.dxM(), Math.round(pr.groundY())), x, y, 0xFFA0A0A0); y += 10;
        text(g, String.format("2 m: %.1f %s  dew %.1f  RH %.0f%%  %.0f hPa", dev.mcweather.Units.t(t[0]), dev.mcweather.Units.unit(), dev.mcweather.Units.t(d[0]), 100 * pr.rh()[0], p0), x, y, 0xFFFFFFFF); y += 10;
        text(g, String.format("wind 10 m: %.1f m/s from %s", Math.sqrt(u0 * u0 + w0 * w0), compass(u0, w0)), x, y, 0xFFFFFFFF); y += 10;
        text(g, String.format("CAPE %.0f  CIN %s J/kg  LCL %s", cape, freed ? String.format("%.0f", cin) : "-",
                Double.isNaN(ylcl) ? String.format("%.0f hPa", plcl) : "y " + Math.round(ylcl)), x, y, cape > 1000 ? 0xFFFFA040 : 0xFFFFFFFF); y += 12;

        // kinematics: north-up components, heights above ground
        int nk = 0; while (nk < nl && hm[nk] - gm <= 10000) nk++;
        double[] ua = new double[nk], va = new double[nk], za = new double[nk];
        for (int i = 0; i < nk; i++) { ua[i] = pr.wx()[i]; va[i] = -pr.wz()[i]; za[i] = hm[i] - gm; }
        double[] w6 = windAt(ua, va, za, 6000), wb0 = windAt(ua, va, za, 0);
        double shx = w6[0] - wb0[0], shy = w6[1] - wb0[1], shear = Math.hypot(shx, shy);
        double mu = 0, mv = 0, mz = 0;                                              // 0-6 km mean wind (height weighted)
        for (int i = 0; i + 1 < nk && za[i] < 6000; i++) { double dz = Math.min(za[i + 1], 6000) - za[i]; mu += (ua[i] + ua[i + 1]) / 2 * dz; mv += (va[i] + va[i + 1]) / 2 * dz; mz += dz; }
        if (mz > 0) { mu /= mz; mv /= mz; }
        double cx = mu, cy = mv;
        if (shear > 0.1) { cx += 7.5 * shy / shear; cy -= 7.5 * shx / shear; }
        double srh = 0;
        for (int i = 0; i + 1 < nk && za[i] < 3000; i++) {
            double[] b = za[i + 1] <= 3000 ? new double[]{ua[i + 1], va[i + 1]} : windAt(ua, va, za, 3000);
            srh += (b[0] - cx) * (va[i] - cy) - (ua[i] - cx) * (b[1] - cy);
        }
        text(g, String.format("shear 0-6 km %.0f m/s  SRH 0-3 km %.0f", shear, srh), x, y, shear > 20 && srh > 150 ? 0xFFFFA040 : 0xFFFFFFFF); y += 12;

        // frame: SHARPpy's, 1050 to 100 hPa and -50..50 °C across the bottom, as high as wide; skewed isotherms
        stPb = 1050; stPt = 100;
        stX0 = x + 22; stW = PW - 50; stY1 = y + Math.max(100, Math.min((int) (stW * 0.976), h - (y - yTop) - 56)); stH = stY1 - y;
        stTl = -50; stTr = 50;
        int py0 = y, px1 = stX0 + stW;
        fill(g, stX0, py0, px1, stY1, 0xC00E1216);
        to.clip(stX0, py0, px1, stY1);
        for (int pp = 1000; pp >= stPt; pp -= 100) { int yy = (int) ly(pp); fill(g, stX0, yy, px1, yy + 1, 0x38FFFFFF); }
        boolean fahr = dev.mcweather.Units.fahrenheit; int t1 = fahr ? 120 : 50, ts = fahr ? 20 : 10;
        for (int tc = fahr ? -180 : -120; tc <= t1; tc += ts) {
            final double c = dev.mcweather.Units.in(tc); curve(g, q -> c, stPb, stPt, !fahr && tc == 0 ? 0xA060A0FF : 0x40FFFFFF, false);
        }
        if (fahr) curve(g, q -> 0, stPb, stPt, 0xA060A0FF, false);
        for (int th = 250; th <= 500; th += 10) {
            final double k = th; curve(g, q -> k * Math.pow(q / 1000.0, RD / CP) - 273.15, stPb, stPt, 0x40E0A060, false);
        }
        for (int tc = -20; tc <= 36; tc += 4) {                                     // moist adiabats from 1000 hPa
            final double c0 = tc; curve(g, q -> moistTo(c0, 1000, q), stPb, stPt, 0x4060E080, true);
        }
        for (double w : new double[]{1, 2, 4, 8, 16, 24}) {                         // saturation mixing ratio g/kg
            final double ww = w / 1000; curve(g, q -> tdFromE(ww * q / (EPS + ww)), stPb, 600, 0x50C080FF, true);
        }
        for (int i = 0; i + 1 < nl && p[i] > stPt; i++) {
            int ya = (int) ly(p[i + 1]), yb = (int) ly(p[i]);
            int ca = (int) Math.min(220, pr.cloud()[i] * 400), pa = (int) Math.min(220, pr.precip()[i] * 300);
            if (ca > 4) fill(g, stX0, ya, stX0 + 4, yb, ca << 24 | 0xF0F0F0);
            if (pa > 4) fill(g, stX0 + 4, ya, stX0 + 8, yb, pa << 24 | 0x4080FF);
        }
        for (int i = 0; i + 1 < nl && p[i] > stPt; i++) {
            double ya = ly(p[i]), yb = ly(p[i + 1]);
            if ((i & 1) == 0) line(g, lx(tp[i], p[i]), ya, lx(tp[i + 1], p[i + 1]), yb, 0xFFE0E0E0, 1);
            line(g, lx(d[i], p[i]), ya, lx(d[i + 1], p[i + 1]), yb, 0xFF40D060, 2);
            line(g, lx(t[i], p[i]), ya, lx(t[i + 1], p[i + 1]), yb, 0xFFFF5040, 2);
        }
        to.unclip();
        fill(g, stX0 - 1, py0, stX0, stY1, 0x80FFFFFF); fill(g, stX0, stY1, px1, stY1 + 1, 0x80FFFFFF);
        for (int pp : new int[]{1000, 850, 700, 500, 300, 200, 100}) if (pp <= stPb) text(g, "" + pp, x, (int) ly(pp) - 4, 0xFF808080);
        to.scale = 0.75f;
        for (int tc = fahr ? -40 : (int) stTl; tc <= t1; tc += ts) { String s = "" + tc; text(g, s, (int) ((lx(dev.mcweather.Units.in(tc), stPb) - font.width(s) * 0.375) / 0.75), (int) ((stY1 + 3) / 0.75), 0xFF808080); }
        to.scale = 1;
        // wind barbs in knots on the right, about every 50 hPa
        double lastP = 1e9;
        for (int i = 0; i < nl && p[i] >= stPt; i++) {
            if (lastP - p[i] < 50 && i > 0) continue;
            lastP = p[i];
            barb(g, px1 + 14, ly(p[i]), pr.wx()[i], pr.wz()[i]);
        }
        int ly0 = stY1 + 12;
        text(g, "T", x, ly0, 0xFFFF5040); text(g, "dew", x + 10, ly0, 0xFF40D060);
        text(g, "parcel", x + 32, ly0, 0xFFE0E0E0); text(g, "cloud", x + 68, ly0, 0xFFF0F0F0);
        text(g, "precip", x + 98, ly0, 0xFF4080FF);
        int hs = 120, hx = x + PW + 10;
        if (hx + hs <= width - 2) hodograph(g, hx, py0, hs, ua, va, za, cx, cy);
        else if (ly0 + 46 + 98 + 12 <= height) hodograph(g, x + (PW - 98) / 2, ly0 + 46, 98, ua, va, za, cx, cy);
        else hodograph(g, px1 - 76, py0 + 2, 74, ua, va, za, cx, cy);
        pfTp = tp; pfY0 = py0;
    }

    private static double[] windAt(double[] u, double[] v, double[] z, double h) {
        if (u.length == 0) return new double[]{0, 0};
        if (h <= z[0]) return new double[]{u[0], v[0]};
        for (int i = 0; i + 1 < z.length; i++) if (z[i + 1] >= h) {
            double f = (h - z[i]) / (z[i + 1] - z[i]);
            return new double[]{u[i] + (u[i + 1] - u[i]) * f, v[i] + (v[i + 1] - v[i]) * f};
        }
        return new double[]{u[u.length - 1], v[v.length - 1]};
    }

    /**
     * Hodograph 0-10 km, zoomed to the trace: rings around calm with speed labels, trace coloured 0-1 / 1-3 / 3-6 /
     * 6-10 km with labelled km marks, Bunkers right mover (RM), legend underneath.
     */
    private void hodograph(GuiGraphics g, int x, int y, int sz, double[] u, double[] v, double[] z, double rx, double ry) {
        double u0 = Math.min(0, rx), u1 = Math.max(0, rx), v0 = Math.min(0, ry), v1 = Math.max(0, ry);
        for (int i = 0; i < u.length; i++) { u0 = Math.min(u0, u[i]); u1 = Math.max(u1, u[i]); v0 = Math.min(v0, v[i]); v1 = Math.max(v1, v[i]); }
        double span = Math.max(16, Math.max(u1 - u0, v1 - v0)) * 1.15, sc = sz / span;
        double ox = x + sz / 2.0 - (u0 + u1) / 2 * sc, oy = y + sz / 2.0 + (v0 + v1) / 2 * sc;
        double step = span <= 30 ? 5 : span <= 70 ? 10 : 20;
        fill(g, x, y, x + sz, y + sz, 0xE8080A0E);
        fill(g, x, y, x + sz, y + 1, 0x60FFFFFF); fill(g, x, y + sz - 1, x + sz, y + sz, 0x60FFFFFF);
        fill(g, x, y, x + 1, y + sz, 0x60FFFFFF); fill(g, x + sz - 1, y, x + sz, y + sz, 0x60FFFFFF);
        to.clip(x + 1, y + 1, x + sz - 1, y + sz - 1);
        double far = Math.hypot(Math.max(Math.abs(u0), Math.abs(u1)), Math.max(Math.abs(v0), Math.abs(v1))) * 1.5 + span;
        for (double r = step; r <= far; r += step) {
            double rr = r * sc, a0 = 0;
            int col = ((int) Math.round(r)) % 20 == 0 ? 0x50FFFFFF : 0x2CFFFFFF;
            for (int k = 1; k <= 64; k++) { double a1 = k * Math.PI / 32; line(g, ox + rr * Math.cos(a0), oy + rr * Math.sin(a0), ox + rr * Math.cos(a1), oy + rr * Math.sin(a1), col, 1); a0 = a1; }
        }
        fill(g, x, (int) oy, x + sz, (int) oy + 1, 0x40FFFFFF); fill(g, (int) ox, y, (int) ox + 1, y + sz, 0x40FFFFFF);
        for (int i = 0; i + 1 < u.length; i++) {
            double zm = (z[i] + z[i + 1]) / 2;
            line(g, ox + u[i] * sc, oy - v[i] * sc, ox + u[i + 1] * sc, oy - v[i + 1] * sc, hodoCol(zm), 2);
        }
        if (u.length > 0) { int qx = (int) (ox + u[0] * sc), qy = (int) (oy - v[0] * sc); fill(g, qx - 2, qy - 2, qx + 2, qy + 2, 0xFFFF4040); }
        int rmx = (int) (ox + rx * sc), rmy = (int) (oy - ry * sc);
        line(g, rmx - 3, rmy - 3, rmx + 3, rmy + 3, 0xFFFF80FF, 1); line(g, rmx - 3, rmy + 3, rmx + 3, rmy - 3, 0xFFFF80FF, 1);
        to.unclip();
        // labels at 3/4 size: ring speeds along the upper-right diagonal, km marks beside the trace, RM
        to.scale = 0.75f;
        for (double r = step; r <= far; r += step) {
            double lx = ox + r * sc * 0.7071 + 1, ly = oy - r * sc * 0.7071 - 7;
            String sp = String.valueOf((int) Math.round(r));
            if (lx > x + 1 && lx + font.width(sp) * 0.75 < x + sz - 1 && ly > y + 1 && ly + 7 < y + sz - 1)
                text(g, sp, (int) (lx / 0.75), (int) (ly / 0.75), 0xFF9098A0, false);
        }
        for (int km : new int[]{1, 3, 6, 9}) {
            if (z.length == 0 || z[z.length - 1] < km * 1000.0) continue;
            double[] w = windAt(u, v, z, km * 1000.0);
            int qx = (int) (ox + w[0] * sc), qy = (int) (oy - w[1] * sc);
            fill(g, qx - 1, qy - 1, qx + 2, qy + 2, 0xFFFFFFFF);
            // label off the trace: perpendicular to the local direction, on the side away from calm
            double[] wa = windAt(u, v, z, km * 1000.0 - 300), wb = windAt(u, v, z, km * 1000.0 + 300);
            double tx = wb[0] - wa[0], ty = wb[1] - wa[1], tl = Math.hypot(tx, ty);
            double nx = tl > 1e-3 ? -ty / tl : 1, ny = tl > 1e-3 ? tx / tl : 0;
            if (nx * w[0] + ny * w[1] < 0) { nx = -nx; ny = -ny; }
            String lab = String.valueOf(km);
            double lx = qx + nx * 7 - font.width(lab) * 0.375, ly = qy - ny * 7 - 3;
            lx = Math.max(x + 2, Math.min(x + sz - 2 - font.width(lab) * 0.75, lx)); ly = Math.max(y + 2, Math.min(y + sz - 8, ly));
            text(g, lab, (int) (lx / 0.75), (int) (ly / 0.75), hodoCol(km * 1000.0 - 1), true);
        }
        if (rmx > x && rmx < x + sz - 12 && rmy > y + 4 && rmy < y + sz - 4)
            text(g, "RM", (int) ((rmx + 4) / 0.75), (int) ((rmy + 2) / 0.75), 0xFFFF80FF, false);
        text(g, "m/s", (int) ((x + 3) / 0.75), (int) ((y + 3) / 0.75), 0xFF707880, false);
        // legend under the box
        int lx = x + 1, ly = y + sz + 2;
        String[] kl = {"0-1", "1-3", "3-6", "6-10 km"}; double[] km = {500, 2000, 4000, 8000};
        for (int k = 0; k < 4; k++) { text(g, kl[k], (int) (lx / 0.75), (int) (ly / 0.75), hodoCol(km[k]), true); lx += (int) Math.ceil((font.width(kl[k]) + 4) * 0.75); }
        to.scale = 1;
    }

    private static int hodoCol(double zm) {
        return zm < 1000 ? 0xFFFF5050 : zm < 3000 ? 0xFF50E070 : zm < 6000 ? 0xFFF0E040 : 0xFF50C8F8;
    }

    /** Wind barb: staff toward where the wind comes from, half barb 5 kt, full 10 kt, pennant 50 kt. North is up. */
    private static void barb(GuiGraphics g, double cx, double cy, float wx, float wz) {
        double kt = Math.sqrt(wx * wx + wz * wz) * 1.94384;
        if (kt < 2.5) { fill(g, (int) cx - 1, (int) cy - 1, (int) cx + 2, (int) cy + 2, 0xFFD0D0D0); return; }
        double sx = -wx, sz = -wz, l = Math.hypot(sx, sz); sx /= l; sz /= l;
        double fx = -sz, fz = sx;
        int col = 0xFFD0D0D0; double len = 14;
        double ex = cx + sx * len, ez = cy + sz * len;
        line(g, cx, cy, ex, ez, col, 1);
        int r = (int) Math.round(kt / 5) * 5; double pos = 0;
        while (r >= 50) {
            double ax = ex - sx * pos, az = ez - sz * pos, bx = ax - sx * 3, bz = az - sz * 3;
            for (int k = 0; k <= 3; k++) line(g, ax - sx * k, az - sz * k, ax + fx * 6 - sx * 1.5, az + fz * 6 - sz * 1.5, col, 1);
            line(g, bx, bz, ax + fx * 6 - sx * 1.5, az + fz * 6 - sz * 1.5, col, 1);
            r -= 50; pos += 4;
        }
        while (r >= 10) {
            double ax = ex - sx * pos, az = ez - sz * pos;
            line(g, ax, az, ax + fx * 6 + sx * 2, az + fz * 6 + sz * 2, col, 1);
            r -= 10; pos += 2.5;
        }
        if (r >= 5) {
            if (pos == 0) pos = 2.5;
            double ax = ex - sx * pos, az = ez - sz * pos;
            line(g, ax, az, ax + fx * 3 + sx, az + fz * 3 + sz, col, 1);
        }
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
        if (sliding) { slideTo(e.x()); return true; }
        if (pressX < 0) return super.mouseDragged(e, dx, dy);
        if (dSpan > 0) { cx -= dx / ms * dSpan; cz -= dy / ms * dSpan; }
        return true;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double sx, double sy) {
        double f = sy > 0 ? 1.25 : 0.8, nz = Math.max(0.5, Math.min(16, zoom * f));
        if (dSpan > 0 && x >= mx0 && y >= my0 && x < mx0 + ms && y < my0 + ms) {
            double wx = dX0 + (x - mx0) / ms * dSpan, wz = dZ0 + (y - my0) / ms * dSpan, r = zoom / nz;
            cx = wx + (cx - wx) * r; cz = wz + (cz - wz) * r;
        }
        zoom = nz;
        return true;
    }
}
