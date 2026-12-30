package dev.mcweather.client;

import dev.mcweather.ArwenWeather;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.fog.FogData;

public final class VoxyFog {
    private VoxyFog() {}
    /** Voxy draws the far land and leaves the fog to us. */
    public static volatile boolean on;

    /** Before any world is loaded: Voxy reads the switch when it builds its renderer. */
    public static void init() {
        if (!FabricLoader.getInstance().isModLoaded("voxy")) return;
        try {
            Class<?> c = Class.forName("me.cortex.voxy.client.config.VoxyConfig");
            Object cfg = c.getField("CONFIG").get(null);
            var f = c.getField("useEnvironmentalFog");
            if (f.getBoolean(cfg)) return;                       // the player wants the game's own haze as well
            f.setBoolean(cfg, true);
            on = true;
            ArwenWeather.LOG.info("weather fog reaches Voxy's land");
        } catch (Throwable t) { ArwenWeather.LOG.warn("Voxy's fog switch not found: no weather fog on land", t); }
    }

    public static void clear(FogData d) {
        if (!on || d.environmentalEnd < 10f) return;
        d.environmentalStart = 1e8f; d.environmentalEnd = 1e9f;
    }
}
