package dev.mcweather.client;

import dev.mcweather.link.FloodMap;
import dev.mcweather.river.Hear;
import dev.mcweather.river.Rivers;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.phys.Vec3;

/**
 * Running flood water: gurgling streams, the roar of wild water, and a rumble with rolling boulders that is heard
 * long before the flood is there.
 */
final class FloodSounds {
    private FloodSounds() {}

    private static final SoundEvent[] EV = {ev("flood.stream"), ev("flood.torrent"), ev("flood.rumble")};
    private static final WindSounds.Loop[] LOOP = new WindSounds.Loop[3];
    private static final int[] QUIET = new int[3];
    private static Hear.Sound now = Hear.NONE;
    private static int tick;

    private static SoundEvent ev(String n) { return SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("arwenweather", n)); }

    static void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null) { for (int k = 0; k < 3; k++) if (LOOP[k] != null) { LOOP[k].end(); LOOP[k] = null; } now = Hear.NONE; return; }
        if (mc.isPaused()) return;
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        boolean on = FloodMap.enabled && mc.level.dimension() == net.minecraft.world.level.Level.OVERWORLD && !Rivers.wetChunks().isEmpty();
        if (!on) now = Hear.NONE; else if (tick++ % 5 == 0) now = Rivers.hear(c.x, c.y, c.z);
        boolean under = mc.player.isUnderWater(); float open = (float) Math.sqrt(Math.max(0, Math.min(1, WindSounds.openness())));
        // walls and water take the highs: the rumble comes through both
        float air = under ? 0 : (0.15f + 0.85f * open) * Indoor.air, low = (0.35f + 0.65f * open) * Indoor.low;
        float t = now.torrent(), r = now.rumble();
        float[] vol = {0.32f * now.stream() * (1 - 0.8f * t) * air, 0.85f * (float) Math.pow(t, 1.4) * air, 0.8f * (float) Math.pow(r, 1.4) * low + (under ? 0.35f * t : 0)};
        float[] pitch = {1.08f - 0.12f * now.stream(), 0.92f + 0.14f * t, 0.94f + 0.1f * r}, dx = {now.sx(), now.tx(), now.rx()}, dz = {now.sz(), now.tz(), now.rz()};
        double yaw = Math.toRadians(mc.gameRenderer.getMainCamera().yRot()), fx = -Math.sin(yaw), fz = Math.cos(yaw);
        for (int k = 0; k < 3; k++) {
            WindSounds.Loop l = LOOP[k];
            QUIET[k] = vol[k] > 0.004f ? 0 : QUIET[k] + 1;
            if (l != null && (QUIET[k] > 100 || l.age > 40 && !mc.getSoundManager().isActive(l))) { l.end(); LOOP[k] = l = null; }
            if (l == null && QUIET[k] == 0) { l = LOOP[k] = new WindSounds.Loop(EV[k]); mc.getSoundManager().play(l); }
            if (l == null) continue;
            l.targetVol = Math.min(1, vol[k]); l.targetPitch = pitch[k];
            l.px = (float) (dx[k] * -fz + dz[k] * fx); l.pz = (float) -(dx[k] * fx + dz[k] * fz);
        }
    }
}
