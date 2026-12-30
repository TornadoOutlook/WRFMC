package dev.mcweather.client;

import dev.mcweather.ArwenWeather;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

public final class DevShots {
    private static final java.util.List<net.minecraft.client.particle.Particle> LEAVES = new java.util.ArrayList<>();
    private DevShots() {}

    static final boolean ON = Boolean.getBoolean("arwen.devShots");
    private static boolean survival, hud;
    private static final Deque<String[]> queue = new ArrayDeque<>();
    private static int wait, poll, spec;
    private static String[] cur;

    private static boolean sceneFake; private static long sceneSeen;
    /**
     * No sidecar running: an empty, flat snapshot so a runc/cloudscene.bin can be drawn (shader work without a
     * model).
     */
    private static float[] devPrecip = {0f, 0f, 15f, 0f};
    static float devWind = -1;
    static int[] devMouse;
    /** "wind V": a uniform westerly of V m/s (gusts 1.4 V) as the model's answer; "wind off" drops it. */
    private static void windSnapshot(Minecraft mc) {
        if (devWind < 0 || (dev.mcweather.link.WeatherState.latest != null && mc.level.getGameTime() % 20 != 0)) return;
        int n = 64; double dx = 400;
        java.util.Map<String, float[]> f = new java.util.HashMap<>();
        for (String k : new String[]{"elev", "rain", "snow", "cover", "path", "wx", "wz", "gust", "t2", "ltg"}) f.put(k, new float[n * n]);
        java.util.Arrays.fill(f.get("wx"), devWind); java.util.Arrays.fill(f.get("gust"), devWind * 1.4f);
        java.util.Arrays.fill(f.get("t2"), devPrecip[2] + 273.15f);
        java.util.Arrays.fill(f.get("rain"), devPrecip[0]); java.util.Arrays.fill(f.get("snow"), devPrecip[1]);
        java.util.Arrays.fill(f.get("ltg"), devPrecip[3]);
        if (devPrecip[0] + devPrecip[1] > 0) { java.util.Arrays.fill(f.get("cover"), 1f); java.util.Arrays.fill(f.get("path"), 0.3f); }
        if (devPrecip.length > 4 && devPrecip[4] > 0) for (String k : new String[]{"fogvis", "fogtop", "td2", "base", "top"}) {
            float[] a = new float[n * n]; java.util.Arrays.fill(a, switch (k) { case "fogvis" -> devPrecip[4]; case "fogtop" -> 3000f; case "td2" -> devPrecip[2]; case "base" -> 100f; default -> 900f; }); f.put(k, a);
        }
        double x0 = mc.player.getX() - n * dx / 2, z0 = mc.player.getZ() - n * dx / 2;
        dev.mcweather.link.WeatherState.latest = new dev.mcweather.link.WeatherState.Snapshot(0, mc.level.getSeaLevel(),
                dev.mcweather.link.WorldScale.k, new dev.mcweather.link.WeatherState.Grid(1, n, dx, x0, z0, f, null), null, System.nanoTime());
    }

    private static void sceneSnapshot(Minecraft mc) {
        Path bin = mc.gameDirectory.toPath().resolve("cloudscene.bin");
        if (!Files.exists(bin) || (dev.mcweather.link.WeatherState.latest != null && !sceneFake)) return;
        long mt; try { mt = Files.getLastModifiedTime(bin).toMillis(); } catch (Exception e) { return; }
        if (mt == sceneSeen) return;
        sceneSeen = mt; sceneFake = true;
        int n = 128; double dx = 400;
        java.util.Map<String, float[]> f = new java.util.HashMap<>();
        for (String k : new String[]{"elev", "rain", "snow", "cover", "path", "wx", "wz"}) f.put(k, new float[n * n]);
        var g = new dev.mcweather.link.WeatherState.Grid(1, n, dx, -n * dx / 2, -n * dx / 2, f, null);
        dev.mcweather.link.WeatherState.latest = new dev.mcweather.link.WeatherState.Snapshot(0, mc.level.getSeaLevel(),
                dev.mcweather.link.WorldScale.k, g, null, System.nanoTime());
    }

    private static double[] panPose;
    static double[] panStep;
    private static int panLeft, panRef;
    private static String panName;
    private static boolean panReuse;

    /** Every rendered frame (VolClouds.render): the pan command's per-frame camera step. */
    static void frame(Minecraft mc) {
        if (mc.player == null) return;
        var p = mc.player;
        if (panName != null) panPose = new double[]{p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot()};
        if (panStep == null || panLeft <= 0) return;
        p.snapTo(p.getX() + panStep[0], p.getY() + panStep[1], p.getZ() + panStep[2], p.getYRot() + (float) panStep[3], p.getXRot() + (float) panStep[4]);
        panLeft--;
    }

    private static boolean spawnRead;
    static void tick(Minecraft mc) {
        if (!ON) return;
        if (mc.screen instanceof net.minecraft.client.gui.screens.BackupConfirmScreen b) {
            try {
                var f = net.minecraft.client.gui.screens.BackupConfirmScreen.class.getDeclaredField("onProceed");
                f.setAccessible(true);
                ((net.minecraft.client.gui.screens.BackupConfirmScreen.Listener) f.get(b)).proceed(false, false);
            } catch (Exception e) { ArwenWeather.LOG.warn("devshots backup screen", e); }
            return;
        }
        if (mc.level == null && !spawnRead) {
            spawnRead = true; Path f = mc.gameDirectory.toPath().resolve("spawn.dev");
            if (Files.exists(f)) try { String[] q = Files.readString(f).trim().split(" "); dev.mcweather.synop.Spawn.x = Integer.parseInt(q[1]); dev.mcweather.synop.Spawn.z = Integer.parseInt(q[2]); dev.mcweather.synop.Spawn.mode = dev.mcweather.synop.Spawn.Mode.valueOf(q[0]); }
            catch (Exception e) { ArwenWeather.LOG.warn("spawn.dev", e); }
        }
        if (mc.player == null || mc.level == null) return;
        mc.options.hideGui = !hud;
        sceneSnapshot(mc); windSnapshot(mc);
        Path dir = mc.gameDirectory.toPath();
        if (!mc.player.isAlive() || mc.player.isDeadOrDying()) { mc.player.respawn(); mc.setScreen(null); return; }
        if (mc.screen instanceof net.minecraft.client.gui.screens.DeathScreen) mc.setScreen(null);
        if (!survival && !mc.player.isSpectator() && ++spec % 40 == 1) {
            var srv0 = mc.getSingleplayerServer(); var id0 = mc.player.getUUID();
            if (srv0 != null) srv0.execute(() -> { ServerPlayer sp = srv0.getPlayerList().getPlayer(id0); if (sp != null) sp.setGameMode(GameType.SPECTATOR); });
        }
        if (panName != null && panLeft <= 0) {
            String n = panName;
            if (panRef == 0) {
                panStep = null;
                double[] q = panPose;
                String msg = "done " + n + " fps " + mc.getFps() + " cms " + String.format("%.1f", VolClouds.devMs)
                        + " pose " + String.format("%.2f %.2f %.2f %.2f %.2f", q[0], q[1], q[2], q[3], q[4]);
                mc.player.snapTo(q[0], q[1], q[2], (float) q[3], (float) q[4]);
                Screenshot.grab(mc.gameDirectory, n + ".png", mc.getMainRenderTarget(), 1, m -> log(dir, msg));
                panReuse = CloudSettings.cloudReuse; CloudSettings.cloudReuse = false; panRef = 8;
            } else if (--panRef == 0) {
                var p = mc.player; String msg = "done " + n + "_ref pose " + String.format("%.2f %.2f %.2f %.2f %.2f", p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
                Screenshot.grab(mc.gameDirectory, n + "_ref.png", mc.getMainRenderTarget(), 1, m -> log(dir, msg));
                CloudSettings.cloudReuse = panReuse; panName = null; cur = null; wait = 0;
            }
            return;
        }
        if (cur != null) {
            if ("shot".equals(cur[0])) mc.player.snapTo(mc.player.getX(), mc.player.getY(), mc.player.getZ(), Float.parseFloat(cur[5]), Float.parseFloat(cur[6]));
            if (WeatherMapScreen.benchLeft > 0 && mc.screen instanceof WeatherMapScreen || --wait > 0) return;
            String[] c = cur; cur = null;
            if (c[0].equals("mapbench")) { double[] b = WeatherMapScreen.bench; log(dir, String.format("bench %s: draw %.2f ms mean, %.1f worst; %.0f boxes; frame %.1f ms mean, %.1f worst", c[1], b[1] / b[0], b[2], b[3], b[4] / (b[0] - 1), b[5])); }
            if ("shot".equals(c[0]) || (c[0].startsWith("map") && !c[1].equals("off"))) {
                String msg = "done " + c[1] + " fps " + mc.getFps() + " cms " + String.format("%.1f", VolClouds.devMs) + String.format(" march %.2f resolve %.2f far %.2f (march %.2f) blend %.2f", VolClouds.devMsM, VolClouds.devMsR, FarTerrain.devMs, FarTerrain.devMarch, FarTerrain.devBlend);
                Screenshot.grab(mc.gameDirectory, c[1] + ".png", mc.getMainRenderTarget(), 1, m -> log(dir, msg));
            } else if (c[0].equals("leaves")) {
                double a = 0, hi = 0; int n = 0;
                for (var q : LEAVES) if (q.isAlive()) { var w = (dev.mcweather.client.mixin.ParticleAccessor) q; double h = 20 * Math.hypot(w.arwen$xd(), w.arwen$zd()); a += h; hi = Math.max(hi, h); n++; }
                log(dir, String.format("leaves alive %d of %d, mean %.1f m/s, max %.1f; wind there %.1f, blowing %b", n, LEAVES.size(), a / Math.max(1, n), hi, ClientWind.air, ClientWind.blowing));
            } else log(dir, "done " + c[0]);
            return;
        }
        if (queue.isEmpty()) {
            if (++poll % 20 != 0) return;
            Path req = dir.resolve("shot.req");
            if (!Files.exists(req)) return;
            try {
                List<String> lines = Files.readAllLines(req);
                Files.delete(req);
                for (String l : lines) if (!l.isBlank() && !l.startsWith("#")) queue.add(l.trim().split("\\s+"));
            } catch (Exception e) { ArwenWeather.LOG.warn("shot.req", e); }
            return;
        }
        String[] c = queue.poll();
        try {
            switch (c[0]) {
                case "shot" -> {
                    double x = c[2].equals("~") ? mc.player.getX() : Double.parseDouble(c[2]);
                    // y "g2" = 2 blocks over the ground (motion-blocking heightmap) at x z
                    double y = c[3].equals("~") ? mc.player.getY() : c[3].startsWith("g")
                            ? mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                                (int) Math.floor(Double.parseDouble(c[2])), (int) Math.floor(Double.parseDouble(c[4]))) + Double.parseDouble(c[3].substring(1))
                            : Double.parseDouble(c[3]);
                    double z = c[4].equals("~") ? mc.player.getZ() : Double.parseDouble(c[4]);
                    var srv = mc.getSingleplayerServer();
                    var id = mc.player.getUUID();
                    if (srv != null) srv.execute(() -> {
                        ServerPlayer sp = srv.getPlayerList().getPlayer(id);
                        if (sp == null) return;
                        if (!survival) sp.setGameMode(GameType.SPECTATOR);
                        sp.teleportTo(x, y, z);
                    });
                    wait = c.length > 7 ? Integer.parseInt(c[7]) : 100;
                    cur = c;
                }
                case "freeze" -> { VolClouds.devFreeze = !"off".equals(c.length > 1 ? c[1] : "on"); wait = 20; cur = c; }
                case "wind" -> { devWind = "off".equals(c[1]) ? -1 : Float.parseFloat(c[1]); if (devWind < 0) dev.mcweather.link.WeatherState.latest = null; wait = 5; cur = c; }
                case "felled" -> { var d = "wind chunks %d, mean %.1f ms, worst %.1f ms, worst loose-leaf part %.1f ms".formatted(dev.mcweather.wind.WindDamage.chunks, dev.mcweather.wind.WindDamage.sum / 1e6 / Math.max(1, dev.mcweather.wind.WindDamage.chunks), dev.mcweather.wind.WindDamage.worst / 1e6, dev.mcweather.wind.WindDamage.worstLoose / 1e6); ArwenWeather.LOG.info(d); dev.mcweather.wind.WindDamage.chunks = dev.mcweather.wind.WindDamage.sum = dev.mcweather.wind.WindDamage.worst = dev.mcweather.wind.WindDamage.worstLoose = 0; ArwenWeather.LOG.info("felled {} of {} trees seen, glass {} cracked {} doors {} roofs {} walls {}", dev.mcweather.wind.WindDamage.felled, dev.mcweather.wind.WindDamage.seenTrees, dev.mcweather.wind.WindDamage.panes, dev.mcweather.wind.WindDamage.cracked, dev.mcweather.wind.WindDamage.doors, dev.mcweather.wind.WindDamage.roofs, dev.mcweather.wind.WindDamage.walls); dev.mcweather.wind.WindDamage.felled = dev.mcweather.wind.WindDamage.seenTrees = 0; wait = 2; cur = c; }
                case "precip" -> {
                    devPrecip = new float[]{Float.parseFloat(c[1]), Float.parseFloat(c[2]), Float.parseFloat(c[3]), c.length > 5 ? Float.parseFloat(c[5]) : 0f, c.length > 6 ? Float.parseFloat(c[6]) : 0f};
                    devWind = Float.parseFloat(c[4]); dev.mcweather.link.WeatherState.latest = null; wait = 60; cur = c; }
                case "colour" -> { DebugColours.set("off".equals(c[1]) ? null : DebugColours.find(c[1])); wait = 25; cur = c; }
                case "hud" -> { hud = !"off".equals(c.length > 1 ? c[1] : "on"); wait = 5; cur = c; }
                case "survival" -> { survival = !"off".equals(c.length > 1 ? c[1] : "on"); wait = 5; cur = c; }
                case "reload" -> { mc.reloadResourcePacks(); wait = 100; cur = c; }
                case "cmd" -> {
                    String line = String.join(" ", java.util.Arrays.copyOfRange(c, 1, c.length));
                    var srv = mc.getSingleplayerServer();
                    if (srv != null) srv.execute(() -> srv.getCommands().performPrefixedCommand(srv.createCommandSourceStack(), line));
                    wait = 20; cur = c;
                }
                case "bolt" -> {
                    if (c[1].equals("off")) { ClientLightning.devFreeze = false; mc.level.setSkyFlashTime(0); }
                    else {
                        boolean ic = c.length > 5;
                        ClientLightning.lightUp(Double.parseDouble(c[1]), Double.parseDouble(c[3]), Double.parseDouble(c[2]), 1.1f * ClientLightning.closeBoost(Math.hypot(Double.parseDouble(c[1]) - mc.player.getX(), Double.parseDouble(c[2]) - mc.player.getZ()) * dev.mcweather.link.WorldScale.h), !ic, !ic, Double.parseDouble(c[4]));
                        ClientLightning.devFreeze = true;
                        mc.level.setSkyFlashTime(400);
                    }
                    wait = 5; cur = c;
                }
                case "strike" -> {
                    var srv = mc.getSingleplayerServer();
                    int sx = Integer.parseInt(c[1]), sz = Integer.parseInt(c[2]);
                    float rr = c.length > 3 ? Float.parseFloat(c[3]) : 20f;
                    if (srv != null) srv.execute(() -> dev.mcweather.strike.Strikes.strike(srv.overworld(), sx, sz, rr));
                    wait = c.length > 4 ? Integer.parseInt(c[4]) : 40; cur = c;
                }
                case "rainmode" -> { CloudSettings.rainMode(Integer.parseInt(c[1])); wait = 5; cur = c; }
                case "inner" -> { CloudSettings.innerOnly = !"off".equals(c[1]); wait = 5; cur = c; }
                case "dist" -> { CloudSettings.cloudDist = Integer.parseInt(c[1]); wait = 5; cur = c; }
                case "scale" -> { CloudSettings.cloudScale = Float.parseFloat(c[1]); wait = 5; cur = c; }
                case "map" -> {
                    if (c[1].equals("off")) mc.setScreen(null);
                    else { WeatherMapScreen.preset(c[2]); mc.setScreen(new WeatherMapScreen()); }
                    wait = 20; cur = c;
                }
                case "mapsettings" -> {
                    CloudSettingsScreen.tab = c.length > 2 ? Integer.parseInt(c[2]) : 0;
                    mc.setScreen(new CloudSettingsScreen(null)); wait = 20; cur = c;
                }
                case "zoom" -> { WeatherMapScreen.devZoom(Double.parseDouble(c[1])); wait = 5; cur = c; }
                case "micro" -> {
                    dev.mcweather.micro.Micro.enabled = !"off".equals(c[1]);
                    if (dev.mcweather.micro.Micro.enabled) dev.mcweather.micro.Micro.spacing = Integer.parseInt(c[1]);
                    wait = 40; cur = c;
                }
                case "microbench" -> {
                    var sn = dev.mcweather.link.WeatherState.latest; double px = mc.player.getX(), pz = mc.player.getZ();
                    var gr = sn.at(px, pz); String out = "";
                    boolean was = dev.mcweather.micro.Micro.enabled;
                    for (int k = 0; k < 2; k++) {
                        dev.mcweather.micro.Micro.enabled = k == 0;
                        double ms = 1e9, ns = 1e9;
                        for (int q = 0; q < 8; q++) {
                            long t = System.nanoTime(); WeatherMapScreen.pixels(sn, null, WeatherMapScreen.Layer.TEMP, px - 2500, pz - 2500, 5000, 320);
                            ms = Math.min(ms, (System.nanoTime() - t) / 1e6); t = System.nanoTime(); float z = 0;
                            for (int i = 0; i < 50000; i++) z += dev.mcweather.micro.Micro.at(gr, mc.level, px + i % 100, pz + i / 500).t;
                            ns = Math.min(ns, (System.nanoTime() - t) / 5e4); if (z == 1) out += " ";
                        }
                        out += String.format("%s map %.1f ms, reading %.0f ns; ", k == 0 ? "on:" : "off:", ms, ns);
                    }
                    dev.mcweather.micro.Micro.enabled = was; log(mc.gameDirectory.toPath(), out); wait = 5; cur = c;
                }
                case "mapzoom" -> { WeatherMapScreen.devZoom(Double.parseDouble(c[2])); wait = 20; cur = c; }
                case "mapbench" -> {
                    java.util.Arrays.fill(WeatherMapScreen.bench, 0); WeatherMapScreen.benchPan = Double.parseDouble(c[2]); WeatherMapScreen.benchLeft = 60;
                    wait = 5; cur = c;
                }
                case "mapprobe" -> {
                    int nl = 60; float[] y = new float[nl], hm = new float[nl], pp = new float[nl], tt = new float[nl], dd = new float[nl], rh = new float[nl], wx = new float[nl], wz = new float[nl], cl = new float[nl], pc = new float[nl];
                    for (int i = 0; i < nl; i++) { hm[i] = 20 + 4 * i * i + 60 * i; y[i] = 70 + hm[i] / 5; pp[i] = (float) (1000 * Math.exp(-hm[i] / 7800)); tt[i] = 26 - 0.0068f * hm[i]; dd[i] = tt[i] - 5 - i * 0.3f; rh[i] = 0.7f - i * 0.008f; wx[i] = 3 + i * 0.5f; wz[i] = 6 - i * 0.2f; cl[i] = i > 20 && i < 40 ? 0.3f : 0; }
                    WeatherMapScreen.sndOpen = true; WeatherMapScreen.pickX = mc.player.getX() + 200; WeatherMapScreen.pickZ = mc.player.getZ();
                    dev.mcweather.link.WeatherState.probe = new dev.mcweather.link.WeatherState.Probe(0, WeatherMapScreen.pickX, WeatherMapScreen.pickZ, true, "", 1, 200, 70, y, hm, pp, tt, dd, rh, wx, wz, cl, pc); wait = 5; cur = c;
                }
                case "mapworld" -> { WeatherMapScreen.devWorld(c.length < 3 || !"off".equals(c[2])); wait = 40; cur = c; }
                case "mapcreate" -> {
                    if (mc.screen instanceof net.minecraft.client.gui.screens.worldselection.CreateWorldScreen w) {
                        StringBuilder b = new StringBuilder("world types:");
                        for (var t : w.getUiState().getNormalPresetList()) { b.append(' ').append(t.describePreset().getString()).append(','); if (t.describePreset().getString().equals("ArWen")) w.getUiState().setWorldType(t); }
                        if (c.length > 2) w.getUiState().setSeed(c[2]);
                        if (c.length > 3) { int[] p = dev.mcweather.synop.Land.STD.clone(); String[] q = c[3].split("x"); for (int i = 0; i < q.length && i < p.length; i++) p[i] = Integer.parseInt(q[i]); dev.mcweather.synop.Continent.next = p; if (q.length > 10) dev.mcweather.synop.Continent.nextLat = Double.parseDouble(q[10]); }
                        if (c.length > 4) mc.setScreen(w.getUiState().getPresetEditor().createEditScreen(w, w.getUiState().getSettings()));
                        log(dir, b.toString()); wait = 10;
                    } else { net.minecraft.client.gui.screens.worldselection.CreateWorldScreen.openFresh(mc, () -> {}); wait = 100; }
                    cur = c;
                }
                case "maprecreate" -> {
                    try (var a = mc.getLevelSource().validateAndCreateAccess(c[2])) {
                        var q = mc.createWorldOpenFlows().recreateWorldData(a);
                        var t = net.minecraft.client.gui.screens.worldselection.CreateWorldScreen.createTempDataPackDirFromExistingWorld(a.getLevelPath(net.minecraft.world.level.storage.LevelResource.DATAPACK_DIR), mc);
                        var w = net.minecraft.client.gui.screens.worldselection.CreateWorldScreen.createFromExisting(mc, () -> {}, q.getFirst(), q.getSecond(), t);
                        mc.setScreen(w);
                        if (c.length > 3) mc.setScreen(w.getUiState().getPresetEditor().createEditScreen(w, w.getUiState().getSettings()));
                    }
                    wait = 60; cur = c;
                }
                case "mappast" -> { if (mc.screen instanceof WeatherMapScreen m) log(dir, "past: " + WeatherMapScreen.devPast(m, c[2])); wait = 15; cur = c; }
                case "mapscale" -> { mc.options.guiScale().set(Integer.parseInt(c[2])); mc.resizeDisplay(); wait = 10; cur = c; }
                case "maphover" -> { devMouse = c[2].equals("off") ? null : new int[]{Integer.parseInt(c[2]), Integer.parseInt(c[3])}; wait = 10; cur = c; }   // maphover NAME X Y | off: the map's mouse, GUI px
                case "mapclick" -> {
                    if (mc.screen != null) mc.screen.mouseClicked(new net.minecraft.client.input.MouseButtonEvent(Double.parseDouble(c[2]), Double.parseDouble(c[3]),
                            new net.minecraft.client.input.MouseButtonInfo(0, 0)), false);
                    if (mc.screen != null) mc.screen.mouseReleased(new net.minecraft.client.input.MouseButtonEvent(Double.parseDouble(c[2]), Double.parseDouble(c[3]),
                            new net.minecraft.client.input.MouseButtonInfo(0, 0)));
                    wait = 20; cur = c;
                }
                case "lee" -> { leeDump(mc, Double.parseDouble(c[1]), c.length > 2 ? Integer.parseInt(c[2]) : 160); wait = 2; cur = c; }
                case "leetest" -> { leeTest(mc); wait = 2; cur = c; }
                case "drift" -> { ModelClouds.devDrift = !"off".equals(c[1]); wait = 1; cur = c; }
                case "mix" -> { VolClouds.devNoMix = "off".equals(c[1]); wait = 1; cur = c; }
                case "reuse" -> { CloudSettings.cloudReuse = !"off".equals(c[1]); wait = 10; cur = c; }
                case "pan" -> {
                    panStep = new double[]{Double.parseDouble(c[2]), Double.parseDouble(c[3]), Double.parseDouble(c[4]), Double.parseDouble(c[5]), Double.parseDouble(c[6])};
                    panLeft = Integer.parseInt(c[7]); panName = c[1]; wait = 100000; cur = c;
                }
                case "sky" -> { CloudSettings.realSky = !"off".equals(c[1]); wait = 5; cur = c; }
                case "whiteout" -> { ClientWeather.devCloudIn = "off".equals(c[1]) ? -1f : Float.parseFloat(c[1]); wait = 10; cur = c; }
                case "gfog" -> { VolClouds.devNoFog = "off".equals(c[1]); wait = 10; cur = c; }
                case "farscan" -> { dev.mcweather.client.far.FarWeather.rescan(); wait = 100; cur = c; }
                case "horizon" -> { CloudSettings.horizon = !"off".equals(c[1]); wait = 5; cur = c; }
                case "farweather" -> { CloudSettings.farWeather = !"off".equals(c[1]); wait = 5; cur = c; }
                case "mapstation" -> {   // mapstation NAME X Y Z [CLICKX CLICKY]: the station's screen
                    if (c.length > 5) mc.screen.mouseClicked(new net.minecraft.client.input.MouseButtonEvent(Double.parseDouble(c[5]), Double.parseDouble(c[6]), new net.minecraft.client.input.MouseButtonInfo(0, 0)), false);
                    else mc.setScreen(new StationScreen(new net.minecraft.core.BlockPos(Integer.parseInt(c[2]), Integer.parseInt(c[3]), Integer.parseInt(c[4]))));
                    wait = 20; cur = c; }
                case "mapback" -> { mc.screen.onClose(); wait = 20; cur = c; }
                case "maptype" -> {
                    for (char ch : c[2].replace('_', ' ').toCharArray()) mc.screen.charTyped(new net.minecraft.client.input.CharacterEvent(ch, 0));
                    if (c.length > 3) mc.screen.keyPressed(new net.minecraft.client.input.KeyEvent(c[3].equals("esc") ? 256 : 257, 0, 0));
                    wait = 20; cur = c; }
                case "go" -> {
                    mc.options.keyUp.setDown(!"off".equals(c[1])); mc.options.keySprint.setDown("run".equals(c[1])); mc.options.autoJump().set(true); wait = 1; cur = c; }
                case "quit" -> mc.stop();
                case "maplist" -> { mc.setScreen(new StationListScreen(mc.screen)); wait = 20; cur = c; }
                case "farstrike" -> {
                    if (c.length > 3) StrikeLog.dev(Double.parseDouble(c[1]), Double.parseDouble(c[2]), Float.parseFloat(c[3]));
                    log(mc.gameDirectory.toPath(), "farstrike waiting " + dev.mcweather.strike.FarStrikes.waiting() + " " + StrikeLog.devLast()); wait = 5; cur = c; }
                case "leaves" -> {
                    LEAVES.clear(); var v = mc.player.getEyePosition().add(mc.player.getLookAngle().scale(7)); var rnd = new java.util.Random(1);
                    for (int i = 0; i < 80; i++) { var q = mc.particleEngine.createParticle(net.minecraft.core.particles.ParticleTypes.CHERRY_LEAVES, v.x + rnd.nextDouble() * 8 - 4, v.y + rnd.nextDouble() * 4 - 1, v.z + rnd.nextDouble() * 8 - 4, 0, 0, 0);
                        if (q != null) LEAVES.add(q); }
                    wait = Integer.parseInt(c[1]); cur = c; }
                case "station" -> {
                    var bp = new net.minecraft.core.BlockPos(Integer.parseInt(c[1]), Integer.parseInt(c[2]), Integer.parseInt(c[3]));
                    if (c.length > 4) { var sv = mc.getSingleplayerServer(); sv.execute(() -> dev.mcweather.station.StationLog.add(sv.overworld(), bp)); }
                    var sl = dev.mcweather.station.StationLog.get(bp);
                    StringBuilder b = new StringBuilder("station n " + sl.size() + " paused " + mc.isPaused() + " world " + mc.getSingleplayerServer().overworld().getDayTime() + " last");
                    for (var q : sl.subList(Math.max(0, sl.size() - 12), sl.size())) b.append(String.format(" %d:%.2f/%.1f", q.t(), q.v()[0], q.v()[4]));
                    log(mc.gameDirectory.toPath(), b.toString()); wait = 2; cur = c; }
                case "pause" -> { mc.setScreen("off".equals(c.length > 1 ? c[1] : "on") ? null : new net.minecraft.client.gui.screens.PauseScreen(true)); wait = 5; cur = c; }
                case "bed" -> {
                    var bp = new net.minecraft.core.BlockPos(Integer.parseInt(c[1]), Integer.parseInt(c[2]), Integer.parseInt(c[3])); var srv = mc.getSingleplayerServer(); var id = mc.player.getUUID();
                    srv.execute(() -> { var sp = srv.getPlayerList().getPlayer(id); var r = sp.startSleepInBed(bp);
                        ArwenWeather.LOG.info("bed: {} | spawn {}", r.map(q -> "refused: " + (q.message() == null ? "?" : q.message().getString()), q -> "asleep"), sp.getRespawnConfig() == null ? "none" : sp.getRespawnConfig().respawnData().pos()); });
                    wait = 20; cur = c;
                }
                case "wait" -> { wait = Integer.parseInt(c[1]); cur = c; }
                default -> log(dir, "unknown " + c[0]);
            }
        } catch (Exception e) { log(dir, "error " + String.join(" ", c) + ": " + e); }
    }

    private static void log(Path dir, String s) {
        try {
            Files.writeString(dir.resolve("shot.log"), s + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("unused")
    private static File gameDir(Minecraft mc) { return mc.gameDirectory; }

    /** Shelter factor around the player for wind blowing towards DEG (0 = +x/east, 90 = +z/south): runc/lee-DEG.bin. */
    private static void leeDump(Minecraft mc, double deg, int r) {
        var lv = mc.level;
        dev.mcweather.wind.Lee.Heights h = (x, z) -> lv.hasChunk(x >> 4, z >> 4)
                ? lv.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) : dev.mcweather.wind.Lee.UNKNOWN;
        double ux = Math.cos(Math.toRadians(deg)), uz = Math.sin(Math.toRadians(deg));
        int px = (int) Math.floor(mc.player.getX()), pz = (int) Math.floor(mc.player.getZ()), n = 2 * r + 1;
        long t0 = System.nanoTime();
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(24 + n * n * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(n).putInt(px - r).putInt(pz - r).putFloat((float) deg).putFloat((float) dev.mcweather.link.WorldScale.h).putFloat((float) dev.mcweather.link.WorldScale.k);
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) b.putInt(h.at(px - r + i, pz - r + j));
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++)
            b.putFloat(dev.mcweather.wind.Lee.factor(h, px - r + i + 0.5, pz - r + j + 0.5, ux, uz));
        try { java.nio.file.Files.write(mc.gameDirectory.toPath().resolve("lee-" + (int) deg + ".bin"), b.array()); }
        catch (java.io.IOException e) { ArwenWeather.LOG.warn("lee dump", e); }
        ArwenWeather.LOG.info("lee dump {} deg r {} in {} ms", deg, r, (System.nanoTime() - t0) / 1_000_000);
    }

    /** Synthetic terrain profiles (wind towards +x, obstacle upwind at x < 0): factor vs distance, in metres. */
    private static void leeTest(Minecraft mc) {
        double hs = dev.mcweather.link.WorldScale.h, k = dev.mcweather.link.WorldScale.k;
        StringBuilder o = new StringBuilder("case,dist_m,factor\n");
        record Case(String name, java.util.function.DoubleUnaryOperator z) {}
        Case[] cs = {
            new Case("cliff 150 m", x -> x < 0 ? 150 : 0),
            new Case("cliff 60 m", x -> x < 0 ? 60 : 0),
            new Case("steep ridge 300 m", x -> Math.max(0, 300 - Math.abs(x + 400) * 1.2)),
            new Case("gentle hill 150 m", x -> 150 * Math.exp(-Math.pow((x + 800) / 450, 2))),
            new Case("mountain 600 m (lee slope 40 deg)", x -> Math.max(0, 600 - Math.abs(x + 700) * 0.857)),
            new Case("big gentle mountain 600 m (lee slope 12 deg)", x -> Math.max(0, 600 - Math.abs(x + 2800) * 0.214)),
            new Case("flat", x -> 0),
            new Case("hilltop (wind up the slope)", x -> x < 0 ? Math.max(0, 200 + x * 0.25) : 200),
        };
        for (Case c : cs) {
            dev.mcweather.wind.Lee.Heights h = (bx, bz) -> (int) Math.round(c.z.applyAsDouble((bx + 0.5) * hs) / k);
            for (double d = 0; d <= 2500; d += Math.max(hs, 15)) {
                double x = d / hs;
                o.append(c.name).append(',').append(Math.round(d)).append(',')
                        .append(dev.mcweather.wind.Lee.factor(h, x + 0.5, 0.5, 1, 0)).append('\n');
            }
        }
        try { java.nio.file.Files.writeString(mc.gameDirectory.toPath().resolve("leetest.csv"), o); }
        catch (java.io.IOException e) { ArwenWeather.LOG.warn("leetest", e); }
        ArwenWeather.LOG.info("leetest written (h {} k {})", hs, k);
    }
}
