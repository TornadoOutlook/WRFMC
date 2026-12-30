package dev.mcweather.link;

import dev.mcweather.ArwenWeather;
import net.minecraft.server.level.ServerLevel;

/** Metres per block for the model. The sidecar works in model metres; only the link layer converts. */
public final class WorldScale {
    private WorldScale() {}

    public static volatile boolean td = false;
    public static volatile double h = 2.0, k = 2.0;
    public static volatile int tdScale = 0;
    private static volatile int sea = 63;
    /** Sea level: y of the first free block above the sea. */
    public static int sea() { return sea; }

    public static void detect(ServerLevel level) {
        String cls = level.getChunkSource().getGenerator().getBiomeSource().getClass().getName();
        sea = level.getChunkSource().getGenerator().getSeaLevel();
        td = cls.toLowerCase().contains("terraindiffusion");
        if (td) {
            tdScale = TdSampler.scale();
            h = k = 30.0 / tdScale;
        } else {
            tdScale = 0; h = 2.0; k = 2.0;
        }
        ArwenWeather.LOG.info("ArWen world scale: {} (biome source {}), {} m/block horizontal, {} m/block vertical",
                td ? "Terrain Diffusion x" + tdScale : "vanilla/Tectonic", cls, h, k);
    }
}
