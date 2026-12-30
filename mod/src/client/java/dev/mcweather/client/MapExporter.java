package dev.mcweather.client;

import dev.mcweather.ArwenWeather;
import dev.mcweather.link.WeatherState;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Saves every weather map layer as PNG: arwen-maps/&lt;session&gt;/&lt;layer&gt;/&lt;number&gt;_&lt;model
 * time&gt;.png, the whole outer model domain (or the inner one alone, CloudSettings.exportInner) with legend and
 * time. Runs on its own thread, one frame at a time; frames that arrive while it is busy are skipped. Floods are a
 * few pixels wide on that, so the flood maps come a second time close up: the land around the player, one pixel a
 * block (&lt;layer&gt;_close).
 */
final class MapExporter {
    private MapExporter() {}

    private static final int RES = 720, TOP = 28, RIGHT = 96;
    private static final long MIN_FREE = 5L << 30;
    private static WeatherState.Snapshot seen;
    private static double lastT = Double.NaN, since;
    private static Path session;
    private static int frame;
    private static boolean wasOn, wasInner;
    private static volatile boolean busy, failed;

    static Path root() { return FabricLoader.getInstance().getGameDir().resolve("arwen-maps"); }

    static void openFolder() {
        try {
            Files.createDirectories(root());
            net.minecraft.util.Util.getPlatform().openPath(root());
        } catch (Exception e) { ArwenWeather.LOG.warn("opening {}", root(), e); }
    }

    static void tick(Minecraft mc) {
        StrikeLog.clock();
        // also while the export is off: the first lightning map then has its hour already
        if (mc.level == null) StrikeMap.tick(null, 0, 0, 1);
        else if (mc.player != null) StrikeMap.tick(WeatherState.latest, mc.player.getX(), mc.player.getZ(),
                Double.isFinite(WeatherState.achieved) && WeatherState.achieved >= 0 ? WeatherState.achieved : 1.0);
        boolean on = CloudSettings.exportMaps && mc.level != null;
        if (!on) { wasOn = false; session = null; failed = false; seen = WeatherState.latest; return; }
        if (wasInner != CloudSettings.exportInner) { wasInner = CloudSettings.exportInner; wasOn = false; session = null; }
        WeatherState.Snapshot s = WeatherState.latest;
        if (s == null || (wasOn && s == seen) || failed || System.currentTimeMillis() < fullUntil) return;
        // before the first physics step the diagnostics are empty (the frame would be all black)
        WeatherState.Grid g0 = s.outer() != null ? s.outer() : s.inner();
        float[] t2 = g0 == null ? null : g0.fields().get("t2");
        if (t2 == null || Float.isNaN(t2[t2.length / 2 + g0.n() / 2])) return;
        // model time since the last export; the model clock restarts at 0 when the domain is rebuilt
        double t = s.modelSeconds();
        if (wasOn && s != seen && !Double.isNaN(lastT)) since += t >= lastT ? t - lastT : t;
        lastT = t; seen = s;
        int every = CloudSettings.exportEvery;
        if (wasOn && since < every - 0.5) return;
        if (busy) return;
        if (session == null) {
            session = root().resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            frame = 0;
        }
        since = wasOn && every > 0 ? since % every : 0;
        wasOn = true;
        busy = true;
        final boolean inner = wasInner && s.inner() != null; final Path dir = session; final int no = ++frame; final String time = WeatherState.modelTime;
        final WeatherState.Grid syn = WeatherState.synoptic;
        final double pX = mc.player != null ? mc.player.getX() : Double.NaN, pZ = mc.player != null ? mc.player.getZ() : Double.NaN;
        final java.util.List<StrikeMap.Hit> hits = StrikeMap.recent();
        Thread th = new Thread(() -> {
            try { save(dir, no, time, s, syn, pX, pZ, hits, inner); }
            catch (Throwable e) { failed = true; ArwenWeather.LOG.warn("map export stopped (switch it off and on to retry)", e); }
            finally { busy = false; }
        }, "ArWen map export");
        th.setDaemon(true); th.setPriority(Thread.MIN_PRIORITY);
        th.start();
    }

    private static WeatherState.Grid zonesDone; private static Path zonesDir;
    private static WeatherState.Grid synDone; private static Path synDir;
    private static volatile long fullUntil;
    private static boolean told;

    private static boolean full(Path dir) throws IOException {
        long free = Files.getFileStore(dir).getUsableSpace();
        if (free >= MIN_FREE) {
            if (told) say("Map images are being saved again.");
            told = false;
            return false;
        }
        fullUntil = System.currentTimeMillis() + 60_000L;
        if (!told) {
            ArwenWeather.LOG.warn("map export waits: {} MB free on the disk of {}", free >> 20, dir);
            say(String.format(Locale.ROOT, "No map images: only %.1f GB free on the disk, at least 5 GB are needed. They start again by themselves.", free / 1073741824.0));
        }
        told = true;
        return true;
    }
    private static void say(String m) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> mc.gui.getChat().addMessage(net.minecraft.network.chat.Component.literal("[ArWen] " + m)));
    }

    private static void save(Path dir, int no, String time, WeatherState.Snapshot s, WeatherState.Grid syn,
                             double pX, double pZ, java.util.List<StrikeMap.Hit> hits, boolean inner) throws IOException {
        Files.createDirectories(dir);
        if (full(dir)) return;
        WeatherState.Grid o = s.outer() != null && !inner ? s.outer() : s.inner();
        if (o == null) return;
        String stamp = time.isEmpty() ? String.format(Locale.ROOT, "t%08.0fs", s.modelSeconds()) : time.replaceAll("[^0-9A-Za-z+-]", "-");
        for (WeatherMapScreen.Layer l : WeatherMapScreen.Layer.values()) {
            boolean sy = WeatherMapScreen.wide(l);
            if (!WeatherMapScreen.available(l, syn) || sy && MapHistory.same(syn, synDone) && dir.equals(synDir)) continue;     // the synoptic maps change every quarter hour or so: once each
            if (l == WeatherMapScreen.Layer.KOPPEN) { if (WeatherState.terrain == zonesDone && dir.equals(zonesDir)) continue; zonesDone = WeatherState.terrain; zonesDir = dir; }
            WeatherState.Grid g = sy ? syn : o;
            write(dir.resolve(WeatherMapScreen.folder(l)), no, stamp, draw(s, syn, l, g.x0(), g.z0(), g.n() * g.dx(), time, pX, pZ, false));
            if ((l == WeatherMapScreen.Layer.FLOOD || l == WeatherMapScreen.Layer.FLOODV) && !Double.isNaN(pX))
                write(dir.resolve(WeatherMapScreen.folder(l) + "_close"), no, stamp, draw(s, syn, l, Math.floor(pX) - RES / 2.0, Math.floor(pZ) - RES / 2.0, RES, time, pX, pZ, true));
        }
        synDone = syn; synDir = dir;
        write(dir.resolve("lightning"), no, stamp, lightning(s, hits, o.x0(), o.z0(), o.n() * o.dx(), time, pX, pZ));
    }

    static BufferedImage lightning(WeatherState.Snapshot s, java.util.List<StrikeMap.Hit> hits, double x0, double z0, double span,
                                   String time, double pX, double pZ) {
        BufferedImage img = new BufferedImage(RES + RIGHT, RES + TOP, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, TOP, RES, RES, StrikeMap.ground(s, x0, z0, span, RES), 0, RES);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            double px = RES / span;
            g.setClip(0, TOP, RES, RES);
            nest(g, s, x0, z0, px);
            StrikeMap.hits(g, hits, s.modelSeconds(), x0, z0, px, TOP, RES);
            player(g, x0, z0, px, pX, pZ);
            g.setClip(null);
            StrikeMap.legend(g, RES + 6, TOP + 24, false);
            try {
                StrikeMap.legend(g, RES + 6, TOP + 24, true);
                g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
                g.setColor(Color.WHITE);
                g.drawString("Lightning, last hour: " + StrikeMap.counts(hits), 8, 19);
                String t = time.replace('T', ' ');
                g.drawString(t, RES - g.getFontMetrics().stringWidth(t) - 8, 19);
            } catch (Throwable e) {
                if (!fontWarned) { fontWarned = true; ArwenWeather.LOG.warn("map export: no fonts, images have no labels", e); }
            }
        } finally { g.dispose(); }
        return img;
    }

    private static void nest(Graphics2D g, WeatherState.Snapshot s, double x0, double z0, double px) {
        WeatherState.Grid i = s.inner();
        if (i == null || i.x0() == x0 && i.z0() == z0) return;
        g.setStroke(new BasicStroke(1f));
        g.setColor(new Color(255, 255, 255, 190));
        g.drawRect((int) Math.round((i.x0() - x0) * px), TOP + (int) Math.round((i.z0() - z0) * px),
                (int) Math.round(i.n() * i.dx() * px), (int) Math.round(i.n() * i.dx() * px));
    }

    /** White dot, dark rim. */
    private static void player(Graphics2D g, double x0, double z0, double px, double pX, double pZ) {
        if (Double.isNaN(pX)) return;
        double qx = (pX - x0) * px, qy = TOP + (pZ - z0) * px;
        g.setColor(Color.BLACK);
        g.fill(new java.awt.geom.Ellipse2D.Double(qx - 4.5, qy - 4.5, 9, 9));
        g.setColor(Color.WHITE);
        g.fill(new java.awt.geom.Ellipse2D.Double(qx - 3, qy - 3, 6, 6));
    }

    private static void write(Path d, int no, String stamp, BufferedImage img) throws IOException {
            Files.createDirectories(d);
            Path f = d.resolve(String.format(Locale.ROOT, "%06d_%s.png", no, stamp)), part = d.resolve("frame.part");
            try (OutputStream out = Files.newOutputStream(part); var ios = new javax.imageio.stream.MemoryCacheImageOutputStream(out)) {
                if (!ImageIO.write(img, "png", ios)) throw new IOException("no PNG writer");
            }
            Files.move(part, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** The flood over the shape of the land (light from the north-west), so the valleys can be recognised. */
    private static int[] close(WeatherMapScreen.Layer l, double x0, double z0) {
        int[] o = new int[RES * RES]; boolean speed = l == WeatherMapScreen.Layer.FLOODV;
        for (int r = 0; r < RES; r++) for (int c = 0; c < RES; c++) {
            double x = x0 + c + 0.5, z = z0 + r + 0.5; int shade = 60;
            float a = dev.mcweather.river.Rivers.groundAt(x - 2, z - 2), b = dev.mcweather.river.Rivers.groundAt(x + 2, z + 2);
            if (a == a && b == b) shade = Math.max(24, Math.min(150, Math.round(78 + (b - a) * 9)));
            float v = speed ? dev.mcweather.river.Rivers.floodSpeed(x, z, 1) : dev.mcweather.river.Rivers.floodDepth(x, z, 1);
            o[r * RES + c] = WeatherMapScreen.over(WeatherMapScreen.colour(l, v), 0xFF000000 | shade << 16 | shade << 8 | shade);
        }
        return o;
    }

    private static BufferedImage draw(WeatherState.Snapshot s, WeatherState.Grid syn, WeatherMapScreen.Layer l,
                                      double x0, double z0, double span, String time, double pX, double pZ, boolean near) {
        BufferedImage img = new BufferedImage(RES + RIGHT, RES + TOP, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, TOP, RES, RES, near ? close(l, x0, z0) : WeatherMapScreen.pixels(s, syn, l, x0, z0, span, RES), 0, RES);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            double px = RES / span;
            boolean sy = l == WeatherMapScreen.Layer.SYNOP;
            g.setClip(0, TOP, RES, RES);
            nest(g, s, x0, z0, px);
            String[] af = WeatherMapScreen.arrowFields(l);
            if (af != null) arrows(g, WeatherMapScreen.gridFor(l, s, syn), af[0], af[1], WeatherMapScreen.fast(l) ? 0.6 : 1.8, x0, z0, span);
            player(g, x0, z0, px, pX, pZ);
            if (near) {                                            // 100 blocks
                g.setColor(Color.BLACK); g.fillRect(13, TOP + RES - 19, 104, 7);
                g.setColor(Color.WHITE); g.fillRect(15, TOP + RES - 17, 100, 3);
            }
            g.setClip(null);
            float lo = WeatherMapScreen.lo(l), hi = WeatherMapScreen.hi(l); Bars.Table tab = Bars.of(l);
            int lh = RES - 40, lx = RES + 12, ly = TOP + 20;
            java.util.List<Integer> zones = Koppen.is(l) ? Koppen.present(l, syn) : null; int zh = zones == null || zones.isEmpty() ? 0 : Math.min(34, lh / zones.size());
            if (zones != null) for (int i = 0; i < zones.size(); i++) { g.setColor(new Color(Koppen.colour(zones.get(i)))); g.fillRect(lx, ly + i * zh, 16, zh - 2); }
            else for (int i = 0; i < lh; i++) {
                int c = tab != null ? tab.c()[Math.min(tab.c().length - 1, (lh - 1 - i) * tab.c().length / lh)] : WeatherMapScreen.colour(l, hi - (hi - lo) * i / (lh - 1));
                g.setColor(new Color(c));
                g.fillRect(lx, ly + i, 16, 1);
            }
            try {
                g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
                g.setColor(Color.WHITE);
                g.drawString(l.unit.isEmpty() ? l.title : l.title + " (" + WeatherMapScreen.unit(l) + ")", 8, 19);
                String t = time.replace('T', ' ');
                g.drawString(t, RES - g.getFontMetrics().stringWidth(t) - 8, 19);
                if (zones != null) for (int i = 0; i < zones.size(); i++) g.drawString(Koppen.CODE[zones.get(i)], lx + 22, ly + i * zh + zh / 2 + 4);
                else if (tab != null) { double end = 1e9; for (float v : Bars.ticks(l)) {
                    double q = ly + (1 - tab.pos(v)) * lh; if (end - q < 13) continue;
                    end = q; g.drawString(Bars.label(l, v), lx + 22, (int) q + 5);
                } }
                else for (int k = 0; k <= 8; k++) {
                    float v = hi - (hi - lo) * k / 8;
                    g.drawString(String.format(Locale.ROOT, hi - lo < 20 ? "%.1f" : "%.0f", v), lx + 22, ly + k * (lh - 1) / 8 + 5);
                }
                if (WeatherMapScreen.wide(l)) for (double d : Latitudes.marks(z0, z0 + span)) {
                    int q = TOP + (int) Math.round((Latitudes.z(d) - z0) * px); String n = Latitudes.name(d, 0); if (q < TOP + 8 || q > TOP + RES - 8) continue;
                    g.setColor(new Color(0, 0, 0, 150)); g.fillRect(0, q - 8, g.getFontMetrics().stringWidth(n) + 13, 16);
                    g.setColor(Color.WHITE); g.fillRect(0, q, 6, 1); g.fillRect(RES - 6, q, 6, 1); g.drawString(n, 9, q + 5);
                }
                if (near) { g.setColor(Color.WHITE); g.drawString("100 blocks", 15, TOP + RES - 24); }
                if (sy) {
                    g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 18));
                    for (WeatherMapScreen.Centre c : WeatherMapScreen.findCentres(syn)) {
                        int qx = (int) ((c.x() - x0) * px), qy = TOP + (int) ((c.z() - z0) * px);
                        String n = String.format(Locale.ROOT, "%s %.0f", c.low() ? "L" : "H", c.hpa());
                        int w = g.getFontMetrics().stringWidth(n);
                        int tx = Math.max(2, Math.min(RES - w - 2, qx - w / 2)), ty = Math.max(TOP + 18, Math.min(TOP + RES - 4, qy + 6));
                        g.setColor(Color.WHITE);
                        for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) g.drawString(n, tx + a, ty + b);
                        g.setColor(new Color(c.low() ? 0xC02020 : 0x2050C0));
                        g.drawString(n, tx, ty);
                    }
                }
            } catch (Throwable e) {
                if (!fontWarned) { fontWarned = true; ArwenWeather.LOG.warn("map export: no fonts, images have no labels", e); }
            }
        } finally { g.dispose(); }
        return img;
    }
    private static boolean fontWarned;

    private static void arrows(Graphics2D g, WeatherMapScreen.GridAt s, String fu, String fw, double perMs, double x0, double z0, double span) {
        int step = 36;
        g.setColor(new Color(0, 0, 0, 220));
        g.setStroke(new BasicStroke(1.3f));
        for (int py = step / 2; py < RES; py += step)
            for (int px = step / 2; px < RES; px += step) {
                double x = x0 + (double) px / RES * span, z = z0 + (double) py / RES * span;
                WeatherState.Grid gr = s.at(x, z);
                if (gr == null) continue;
                float u = gr.sample(fu, x, z), w = gr.sample(fw, x, z);
                double sp = Math.sqrt(u * u + w * w);
                if (!(sp > 0.2)) continue;
                double len = Math.min(step * 0.9, 6 + sp * perMs), ux = u / sp, uz = w / sp;
                double hx = px + ux * len / 2, hz = TOP + py + uz * len / 2;
                g.draw(new java.awt.geom.Line2D.Double(px - ux * len / 2, TOP + py - uz * len / 2, hx, hz));
                g.draw(new java.awt.geom.Line2D.Double(hx, hz, hx - (ux * 0.8 - uz * 0.5) * 6, hz - (uz * 0.8 + ux * 0.5) * 6));
                g.draw(new java.awt.geom.Line2D.Double(hx, hz, hx - (ux * 0.8 + uz * 0.5) * 6, hz - (uz * 0.8 - ux * 0.5) * 6));
            }
    }
}
