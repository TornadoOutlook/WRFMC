package dev.mcweather.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * Break sounds of blocks the weather takes. A flood or hail can take dozens of plants in one tick, and the same few
 * clips started together at the same pitch add up to one loud, hollow burst. Each kind of sound may start twice in a
 * row, then once every PER ms, at slightly different pitches. What the player breaks is always heard.
 */
public final class BreakSounds {
    private BreakSounds() {}

    static final double BURST = 2, PER = 220;
    private static final Map<Object, double[]> LEFT = new HashMap<>();

    static boolean take(Object key, double ms) {
        double[] b = LEFT.computeIfAbsent(key, k -> new double[]{BURST, ms});
        b[0] = Math.min(BURST, b[0] + Math.max(0, ms - b[1]) / PER); b[1] = ms;
        if (b[0] < 1) return false;
        b[0]--;
        return true;
    }

    /** Pitch factor to play this break sound with, 0: leave it out. */
    public static float pitch(BlockPos p, SoundEvent ev) {
        Minecraft mc = Minecraft.getInstance();
        if (!ClientWeather.active || mc.player == null) return 1f;
        if (mc.options.keyAttack.isDown() && mc.player.getEyePosition().distanceToSqr(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5) < 36) return 1f;
        if (!take(ev.location(), System.nanoTime() / 1e6)) return 0f;
        return 0.85f + 0.3f * mc.player.getRandom().nextFloat();
    }
}
