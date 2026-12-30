package dev.mcweather.client;

import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Flash rates come from the model's lightning threat field (`ltg`, flashes per km2 per model minute, McCaul et al.
 * 2009). Three quarters of the flashes stay inside the cloud: a long flickering glow (0.2-0.8 s of pulses) high in
 * the storm. Cloud-to-ground flashes are 1-6 return strokes 40-90 ms apart along one channel, some with continuing
 * current; within 160 blocks the server spawns them as vanilla bolts (WorldWeather), further out the cloud shader
 * draws the channel.
 */
public final class ClientLightning {
    private ClientLightning() {}

    private static final RandomSource RNG = RandomSource.create();
    static final double FAR_M = 22000.0;
    static final double IC_FRACTION = 0.85;
    /** Flashes actually shown per flash of the model's rate: a game storm reads busier than a real one. */
    public static final double RATE = 0.6;
    /**
     * Share of the due flashes the sampling in tick() really draws (one per sample and tick at most) at this rate and
     * speed.
     */
    static double shown(float rate, double speed) {
        double p = RATE * rate * (Math.PI * FAR_M * FAR_M / 1e6 / SAMPLES) * speed / 1200.0;
        return p <= 1 ? 1 : 1 / p;
    }
    private static final double SERVER_R = 160.0;     // blocks: CG strikes inside this come from the server
    private static final double SURE_M = 8000.0;
    static final double ALL_M = 96000.0;
    static final double SEE_M = 60000.0;
    private static final int SAMPLES = 8, MAX_VOICES = 6;

    private static final String[] CLS = {"close", "near", "mid", "far", "vfar", "roll", "bang", "peal", "growl"};
    private static final double[] CLS_MAX = {400, 1400, 4000, 9500, 1e9};   // slant distance upper bounds (m): timbre only
    private static final int ROLL = 5;
    private static final int PEAL = 7, GROWL = 8;                           // 15-28 s: claps that roll off for long; one long growl
    private static final int BANG = 6;
    private static final double BANG_BLOCKS = 48;                           // by blocks, like the screen flash
    private static final SoundEvent EXPLODE = net.minecraft.sounds.SoundEvents.GENERIC_EXPLODE.value();
    private static final SoundEvent[] EV = new SoundEvent[CLS.length], EV_IN = new SoundEvent[CLS.length];
    static {
        for (int i = 0; i < CLS.length; i++) {
            EV[i] = SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("arwenweather", "thunder." + CLS[i]));
            // heard from inside a house: low-passed, room reverb, panes rattling for the close ones
            EV_IN[i] = SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("arwenweather", "thunder." + CLS[i] + "_in"));
        }
    }

    private static final SoundEvent ZAP = SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("arwenweather", "strike.zap"));
    private static final double ZAP_BLOCKS = 96;
    private record Zap(int due, double x, double y, double z, float vol) {}
    private static final List<Zap> ZAPS = new ArrayList<>();

    /** The crack and sizzle of a strike within ~96 blocks, at the strike point, after the sound's travel time. */
    public static void zap(double x, double y, double z, float amp) {
        double d = Math.sqrt((x - cameraX) * (x - cameraX) + (y - cameraY) * (y - cameraY) + (z - cameraZ) * (z - cameraZ));
        if (d > ZAP_BLOCKS || ZAPS.size() > 8) return;
        float vol = (float) Math.min(1.0, (0.55 + 0.45 * Math.min(1.5, amp)) * Math.pow(1.0 - d / ZAP_BLOCKS, 1.3));
        ZAPS.add(new Zap(tick + (int) Math.round(d * WorldScale.h / 343.0 * 20.0), x, y, z, vol));
    }

    private record Pending(int due, double dx, double dz, double dist, boolean bolt) {}
    private static final List<Pending> QUEUE = new ArrayList<>();
    private static final List<SoundInstance> VOICES = new ArrayList<>();
    private static int tick, flashFree, sheetFree, midFree, farFree, longFree;

    /**
     * The flash lighting the clouds: world position and height of its light, start time, pulse times (ms), strengths
     * and decay times.
     */
    public static volatile double flashX, flashZ, flashY, groundY;
    /** Seed of the visible channel's shape; > 0 while the shader should draw a channel (distant CG). */
    public static volatile float boltSeed;
    private static volatile boolean channel;
    public static volatile boolean devFreeze;
    private static volatile long flashT0;
    private static volatile float[] pulses = new float[0];
    /**
     * 0..1: how much a close strike whites out the screen (0.85 at 10 blocks, 0.6 at 30, 0.2 at 100); its peak
     * brightness.
     */
    private static volatile float dazzle, peak = 1f;

    /**
     * A flash at world (x, z), its light at height y, brightness b (1 = close). cg: return strokes, else an
     * intra-cloud flicker. drawChannel: the cloud shader draws the bolt down to groundY.
     */
    public static void lightUp(double x, double y, double z, float b, boolean cg, boolean drawChannel, double gy) {
        if (pulses.length > 0 && envelope(1f) > b * 0.6f) return;
        float[] p;
        float slow = 1f + 0.8f * Math.max(0f, Math.min(1f, b - 1.1f));
        if (cg) {
            int n = 1;
            while (n < 6 && RNG.nextFloat() < 0.72f) n++;
            p = new float[3 * (n + 1)];
            float t = 0;
            for (int i = 0; i < n; i++) {
                p[3 * i] = t; p[3 * i + 1] = b * (i == 0 ? 1f : 0.35f + 0.6f * RNG.nextFloat()); p[3 * i + 2] = slow * (25f + 20f * RNG.nextFloat());
                t += 40f + 50f * RNG.nextFloat();
            }
            // stepped-leader / continuing current glow under the strokes
            p[3 * n] = 0f; p[3 * n + 1] = RNG.nextFloat() < 0.35f ? 0.25f * b : 0.08f * b; p[3 * n + 2] = 90f + 160f * RNG.nextFloat();
        } else {
            // intra-cloud: many weak pulses (recoil leaders, K-changes) over a few hundred ms
            int n = 5 + RNG.nextInt(14);
            float len = 200f + 600f * RNG.nextFloat();
            p = new float[3 * n];
            for (int i = 0; i < n; i++) {
                float u = (float) i / n;
                p[3 * i] = u * len + 25f * RNG.nextFloat();
                p[3 * i + 1] = b * (0.15f + 0.55f * RNG.nextFloat()) * (i == 0 ? 1.4f : 1f) * (1f - 0.4f * u);
                p[3 * i + 2] = 15f + 35f * RNG.nextFloat();
            }
        }
        flashX = x; flashZ = z; flashY = y; groundY = gy;
        channel = drawChannel;
        if (drawChannel) boltSeed = 1f + RNG.nextFloat() * 997f;
        // by blocks, not metres: what the player sees as "right next to me" whatever the world scale
        double db = Math.hypot(x - cameraX, z - cameraZ);
        dazzle = cg ? (float) Math.exp(-db / 60.0) : 0f;
        peak = Math.max(0.1f, b);
        pulses = p; flashT0 = System.nanoTime();
    }

    /** Back-compatible entry (server bolts): a CG flash lit at a few hundred metres above the strike. */
    public static void lightUp(double x, double z, float b) {
        lightUp(x, cameraY + 40, z, b, true, false, cameraY);
    }

    private static float envelope(float scaleDecay) {
        float[] p = pulses;
        if (p.length == 0) return 0f;
        float ms = devFreeze ? p[0] + 3f : (System.nanoTime() - flashT0) / 1e6f, v = 0f, last = 0f;
        for (int i = 0; i < p.length; i += 3) {
            float d = ms - p[i];
            last = Math.max(last, p[i] + 6f * p[i + 2] * scaleDecay);
            if (d < 0) continue;
            // ~1 ms rise, exponential fall
            v += p[i + 1] * Math.min(1f, d / 1.5f) * (float) Math.exp(-d / (p[i + 2] * scaleDecay));
        }
        if (ms > last + 200f) { pulses = new float[0]; channel = false; }
        return v;
    }

    /** 0..~1.5: the current return stroke relative to the flash's first (0 between flashes), for the bolt's glow. */
    public static float strokeNow() {
        if (pulses.length == 0) return 0f;
        return Math.min(1.5f, envelope(1f) / Math.max(0.1f, peak));
    }

    /** Current flash brightness for the cloud shader. */
    public static float flashNow() {
        // vanilla's accessibility option "Hide Lightning Flashes" keeps only a faint glow
        return envelope(1f) * (Minecraft.getInstance().options.hideLightningFlash().get() ? 0.4f : 3.0f);
    }

    /** Vanilla's "Hide Lightning Flashes" keeps it faint. */
    public static float screenFlash() {
        float d = dazzle;
        if (d < 0.02f || pulses.length == 0) return 0f;
        float v = Math.min(1f, envelope(1.6f) / peak) * d;
        if (Minecraft.getInstance().options.hideLightningFlash().get()) v *= 0.15f;
        return Math.min(0.97f, v);
    }

    static void renderFlash(net.minecraft.client.gui.GuiGraphics g, net.minecraft.client.DeltaTracker dt) {
        float a = screenFlash();
        if (a <= 0.004f) return;
        int al = Math.round(a * 255f);
        g.fill(0, 0, g.guiWidth(), g.guiHeight(), (al << 24) | 0xF4F6FF);
    }

    /**
     * Brightness of the visible channel (0 when there is none): the hot channel glows a little longer than the light
     * scattered in the cloud.
     */
    public static float channelNow() { return channel ? Math.min(1.5f, envelope(1.6f) * 2.2f) : 0f; }

    static void tick(Minecraft mc) {
        tick++;
        ClientLevel lvl = mc.level;
        if (lvl == null || mc.gameRenderer == null) { QUEUE.clear(); VOICES.clear(); ZAPS.clear(); return; }
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        cameraX = c.x; cameraY = c.y; cameraZ = c.z;
        WeatherState.Snapshot s = ClientWeather.active ? ClientWeather.snap() : null;
        if (s != null) {
            double speed = Double.isFinite(WeatherState.achieved) && WeatherState.achieved >= 0 ? WeatherState.achieved : 1.0;
            double rb = FAR_M / WorldScale.h;                                  // radius in blocks
            double areaKm2 = Math.PI * FAR_M * FAR_M / 1e6;
            for (int i = 0; i < SAMPLES; i++) {
                double a = RNG.nextDouble() * Math.PI * 2, r = rb * Math.sqrt(RNG.nextDouble());
                double x = c.x + r * Math.cos(a), z = c.z + r * Math.sin(a);
                WeatherState.Grid g = s.at(x, z);
                if (g == null) continue;
                float l = g.sample("ltg", x, z);
                if (!(l > 0)) continue;
                // expected flashes this tick in this sample's share of the disc (model minutes -> real ticks)
                double p = RATE * l * (areaKm2 / SAMPLES) * speed / 60.0 / 20.0;
                if (RNG.nextDouble() >= Math.min(1.0, p)) continue;
                boolean ic = RNG.nextDouble() < IC_FRACTION;
                if (!ic && r < SERVER_R) continue;
                float bb = g.sample("base", x, z), tt = g.sample("top", x, z);
                double base = Float.isFinite(bb) ? bb : s.seaY() + 1500 / Math.max(1e-6, s.k());
                double top = Float.isFinite(tt) ? Math.max(tt, base + 10) : base + 6000 / Math.max(1e-6, s.k());
                flash(lvl, s, x, z, base, top, ic, c);
            }
            // sheet lightning: the glow of storms too far away to hear
            double r0 = rb, r1 = SEE_M / WorldScale.h, ring = Math.PI * (SEE_M * SEE_M - FAR_M * FAR_M) / 1e6;
            for (int i = 0; i < SAMPLES; i++) {
                double a = RNG.nextDouble() * Math.PI * 2, r = Math.sqrt(r0 * r0 + (r1 * r1 - r0 * r0) * RNG.nextDouble());
                double x = c.x + r * Math.cos(a), z = c.z + r * Math.sin(a);
                WeatherState.Grid g = s.at(x, z);
                if (g == null) continue;
                float l = g.sample("ltg", x, z);
                if (!(l > 0) || tick < sheetFree || RNG.nextDouble() >= Math.min(1.0, RATE * l * (ring / SAMPLES) * speed / 1200.0)) continue;
                float bb = g.sample("base", x, z), tt = g.sample("top", x, z);
                double base = Float.isFinite(bb) ? bb : s.seaY() + 1500 / Math.max(1e-6, s.k());
                double top = Float.isFinite(tt) ? Math.max(tt, base + 10) : base + 6000 / Math.max(1e-6, s.k());
                lightUp(x, base + 0.6 * (top - base), z, 0.4f + 0.3f * RNG.nextFloat(), false, false, s.seaY());
                StrikeLog.client(true, x, base + 0.6 * (top - base), z, 0);
                sheetFree = tick + 8 + RNG.nextInt(40);
            }
            // ground strikes out there: unseen, but they hit the land (FarStrikes)
            double r2 = ALL_M / WorldScale.h, out = Math.PI * (ALL_M * ALL_M - FAR_M * FAR_M) / 1e6;
            for (int i = 0; i < SAMPLES; i++) {
                double a = RNG.nextDouble() * Math.PI * 2, r = Math.sqrt(r0 * r0 + (r2 * r2 - r0 * r0) * RNG.nextDouble());
                double x = c.x + r * Math.cos(a), z = c.z + r * Math.sin(a);
                WeatherState.Grid g = s.at(x, z);
                float l = g == null ? 0 : g.sample("ltg", x, z);
                if (l > 0 && RNG.nextDouble() < Math.min(1.0, RATE * (1 - IC_FRACTION) * l * (out / SAMPLES) * speed / 1200.0)) StrikeLog.client(false, x, ground(lvl, s, x, z), z, rain(s, x, z));
            }
        }
        for (Iterator<Zap> it = ZAPS.iterator(); it.hasNext(); ) {
            Zap zp = it.next();
            if (zp.due > tick) continue;
            it.remove();
            float vol = zp.vol * Indoor.air;
            if (vol < 0.02f) continue;
            // placed toward the strike a few blocks from the camera so it pans; level set here, not by Minecraft
            double ddx = zp.x - c.x, ddy = zp.y - c.y, ddz = zp.z - c.z, dd = Math.max(1e-3, Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz));
            double f = Math.min(1.0, 4.0 / dd);
            voice(mc, ZAP, vol, 0.9f + RNG.nextFloat() * 0.2f, c.x + ddx * f, c.y + ddy * f, c.z + ddz * f);
        }
        for (Iterator<Pending> it = QUEUE.iterator(); it.hasNext(); ) {
            Pending q = it.next();
            if (q.due > tick) continue;
            it.remove();
            play(mc, c, q);
        }
    }

    private static float rain(WeatherState.Snapshot s, double x, double z) { WeatherState.Grid g = s.at(x, z); return g == null ? 0 : g.sample("rain", x, z); }

    private static double ground(ClientLevel lvl, WeatherState.Snapshot s, double x, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (lvl.getChunkSource().getChunk(bx >> 4, bz >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) != null) return lvl.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
        float h = TerrainDetail.height(s, x, z);
        return s.seaY() + (Float.isFinite(h) ? Math.max(0, h) / Math.max(1e-6, s.k()) : 0);
    }

    private static void flash(ClientLevel lvl, WeatherState.Snapshot s, double x, double z, double base, double top, boolean ic, Vec3 c) {
        double dx = x - c.x, dz = z - c.z, hb = Math.hypot(dx, dz), hm = hb * WorldScale.h;
        double k = Math.max(1e-6, s.k());
        // IC light sits ~60 % up the cloud, a CG's below the base where the channel leaves the cloud
        double ly = ic ? base + 0.6 * (top - base) : base - 2;
        double gy = ground(lvl, s, x, z);
        if (hm < 10000.0 && tick >= flashFree) {
            // vanilla's sky flash is all-or-nothing; far flashes light the sky for fewer ticks and less often
            double near = 1.0 - hm / 10000.0;
            if (RNG.nextDouble() < (ic ? 0.2 : 0.3) + 0.7 * near) { lvl.setSkyFlashTime(1 + (int) Math.round(near)); flashFree = tick + 4; }
        }
        float b = (float) Math.max(0.45, 1.0 - hm / FAR_M) * (ic ? 0.8f : 1.1f) * closeBoost(hm);
        lightUp(x, ly, z, b, !ic, !ic, gy);
        StrikeLog.client(ic, x, ic ? ly : gy, z, rain(s, x, z));
        // sound comes from the whole channel; its nearest part sets the onset: a CG's runs to the ground, an IC's
        // branches reach down to about the cloud base
        double vy = (ic ? Math.max(0, base - c.y) : Math.max(0, Math.min(base, c.y) - c.y)) * k;
        thunder(dx, dz, Math.hypot(hm, vy), !ic);
    }
    private static double cameraX, cameraY, cameraZ;

    /** Extra brightness of a close flash: 4.4x overhead, 2.1x at 1 km, gone by ~4 km. */
    public static float closeBoost(double m) { return 1f + 3.4f * (float) Math.exp(-m / 900.0); }

    /** Queue the thunder of a flash or strike at (dx, dz) blocks, dist metres from the camera. */
    public static void thunder(double dx, double dz, double dist, boolean bolt) {
        if (dist > FAR_M || QUEUE.size() > 64) return;
        // refraction bends far thunder over the listener's head: past SURE_M it is heard less and less often
        if (dist > SURE_M && RNG.nextDouble() > Math.pow(1.0 - (dist - SURE_M) / (FAR_M - SURE_M), 1.5)) return;
        int delay = (int) Math.round(dist / 343.0 * 20.0);
        QUEUE.add(new Pending(tick + delay, dx, dz, dist, bolt));
    }

    /**
     * Playback level at slant distance d (m): 1 up to 900 m, then -2.6 dB per doubling (0.64 at 2.5 km, 0.41 at 7 km,
     * 0.26 at 20 km). Flatter than nature's -6 dB, which a game's volume range cannot show.
     */
    static float level(double d) { return (float) Math.min(1.0, Math.pow(900.0 / d, 0.43)); }
    /**
     * A strike within 48 blocks: the explosion file at full level, with vanilla's explosion pitched low for the push.
     */
    private static void bang(Minecraft mc, Vec3 c, Pending q, double h) {
        double ux = h > 1e-3 ? q.dx / h : 0, uz = h > 1e-3 ? q.dz / h : 0;
        double sx = c.x + ux * 4, sz = c.z + uz * 4;
        float near = (float) Math.min(1.0, 16.0 / Math.max(1.0, h));       // 1 within 16 blocks
        thunder(mc, BANG, 1f, 0.94f + RNG.nextFloat() * 0.12f, sx, c.y + 1, sz);
        voice(mc, EXPLODE, (0.4f + 0.4f * near) * Math.max(Indoor.air, 0.4f * Indoor.low), 0.5f + RNG.nextFloat() * 0.08f, sx, c.y + 1, sz);
    }

    /**
     * A thunder voice of class ci, crossfaded between the open-air file and the muffled indoor one: the sharp one
     * only comes in through openings and panes, the rumble also through the walls, weaker the thicker they are.
     */
    private static void thunder(Minecraft mc, int ci, float vol, float pitch, double x, double y, double z) {
        float ind = Indoor.amount;
        float out = vol * Indoor.air, in = vol * ind * Indoor.low;
        if (out >= 0.01f) voice(mc, EV[ci], out, pitch, x, y, z);
        if (in >= 0.01f) voice(mc, EV_IN[ci], in, pitch, x, y, z);
    }

    private static void voice(Minecraft mc, SoundEvent ev, float vol, float pitch, double x, double y, double z) {
        SoundInstance si = new SimpleSoundInstance(ev.location(), SoundSource.WEATHER, Math.min(1f, vol), pitch,
                RNG, false, 0, SoundInstance.Attenuation.NONE, x, y, z, false);
        mc.getSoundManager().play(si);
        VOICES.add(si);
    }

    private static void play(Minecraft mc, Vec3 c, Pending q) {
        VOICES.removeIf(v -> !mc.getSoundManager().isActive(v));
        double d = Math.max(q.dist, 30.0), h = Math.hypot(q.dx, q.dz);
        int ci = 0;
        while (d > CLS_MAX[ci]) ci++;
        if (!q.bolt && ci <= 3) ci = d < 2600 && RNG.nextFloat() < 0.35f ? Math.max(1, ci) : ROLL;
        if (q.bolt && h < BANG_BLOCKS) { bang(mc, c, q, h); return; }
        if (d > 1400) {
            if (VOICES.size() >= MAX_VOICES || tick < (d > 4000 ? farFree : midFree)) return;
            midFree = tick + 70 + RNG.nextInt(100);
            farFree = tick + 240 + RNG.nextInt(260);
        } else { midFree = Math.max(midFree, tick + 60); farFree = Math.max(farFree, tick + 200); }
        // some flashes run for ten kilometres and more through the cloud: theirs growls on and on
        // (tools/gen_growl.py), alone
        boolean on = q.bolt ? d > 600 && RNG.nextFloat() < 0.35f : ci == ROLL && RNG.nextFloat() < 0.45f;
        if (on && tick >= longFree) {
            ci = q.bolt && d < 4000 ? PEAL : GROWL;
            longFree = tick + 500 + RNG.nextInt(500);
            midFree = Math.max(midFree, tick + 200); farFree = Math.max(farFree, tick + 460);
        }
        float vol = level(d) * (0.9f + 0.2f * RNG.nextFloat());
        // placed a few blocks toward the flash and not attenuated by Minecraft: it pans, the level is set here
        double ux = h > 1e-3 ? q.dx / h : 0, uz = h > 1e-3 ? q.dz / h : 0;
        // one file is the whole thunder, claps and rumble together: layered files sounded like repeated knocks
        thunder(mc, ci, vol, 0.94f + RNG.nextFloat() * 0.12f, c.x + ux * 8, c.y + 2, c.z + uz * 8);
    }
}
