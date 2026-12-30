package dev.mcweather.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Samples world-generation terrain (no chunks are generated or loaded): ground = OCEAN_FLOOR_WG, surface =
 * WORLD_SURFACE_WG (top of water where there is water), biome at the surface. Rows run along increasing z.
 */
public final class TerrainSampler {
    private TerrainSampler() {}

    /** climate: optional extra planes (name -> signed shorts), e.g. Terrain Diffusion's sea-level temperature. */
    public record Result(JsonObject head, short[] ground, short[] surface, short[] biome, int side,
                         java.util.Map<String, short[]> climate) {
        public Result(JsonObject head, short[] ground, short[] surface, short[] biome, int side) {
            this(head, ground, surface, biome, side, java.util.Map.of());
        }
    }

    /**
     * prelim = router.preliminarySurfaceLevel (one top-surface search per column, ~cell accuracy); exact =
     * ChunkGenerator.getBaseHeight (builds a noise column per call; slow with tall worlds).
     */
    public static final int PRELIM = 0, REFINE = 1, EXACT = 2;
    public static volatile int method = Integer.getInteger("arwen.terrainMethod", REFINE);

    public static Result sample(ServerLevel level, JsonObject req) { return sample(level, req, method); }

    /** Highest solid block: finalDensity > 0 at single points, searched upward from the prelim guess, then bisected. */
    static int refine(DensityFunction fd, int x, int z, int guess, int minY, int maxY) {
        int y = Math.max(minY, Math.min(maxY - 1, guess));
        // go down until solid (prelim can sit above a valley floor)
        while (y > minY && fd.compute(new DensityFunction.SinglePointContext(x, y, z)) <= 0) y -= 8;
        int solid = y, air = -1, clear = 0;
        for (int yy = y + 8; yy < maxY; yy += 8) {
            if (fd.compute(new DensityFunction.SinglePointContext(x, yy, z)) > 0) { solid = yy; air = -1; clear = 0; }
            else { if (air < 0) air = yy; if (++clear >= 6) break; }
        }
        if (air < 0) return Math.min(solid, maxY - 1);
        int lo = solid, hi = air;
        while (hi - lo > 1) {
            int m = (lo + hi) >>> 1;
            if (fd.compute(new DensityFunction.SinglePointContext(x, m, z)) > 0) lo = m; else hi = m;
        }
        return lo + 1;                      // first air block, like heightmaps
    }

    public static Result sample(ServerLevel level, JsonObject req, int how) {
        long t0 = System.nanoTime();
        int n = req.get("n").getAsInt(), sub = req.get("sub").getAsInt();
        double dx = req.get("dx").getAsDouble(), x0 = req.get("x0").getAsDouble(), z0 = req.get("z0").getAsDouble();
        int side = n * sub;
        double step = dx / sub;
        ChunkGenerator gen = level.getChunkSource().getGenerator();
        RandomState rs = level.getChunkSource().randomState();
        BiomeSource bs = gen.getBiomeSource();
        Climate.Sampler sampler = rs.sampler();
        DensityFunction prelim = rs.router().preliminarySurfaceLevel(), fd = rs.router().finalDensity();
        int minY = level.getMinY(), maxY = minY + level.getHeight();
        int sea = gen.getSeaLevel();
        short[] ground = new short[side * side], surface = new short[side * side], biome = new short[side * side];
        Map<Holder<Biome>, Integer> ids = new HashMap<>();
        List<Holder<Biome>> order = new ArrayList<>();
        Object lock = new Object();

        IntStream.range(0, side).parallel().forEach(r -> {
            int z = (int) Math.floor(z0 + (r + 0.5) * step);
            for (int c = 0; c < side; c++) {
                int x = (int) Math.floor(x0 + (c + 0.5) * step);
                int top, floor;
                if (how == EXACT) {
                    top = gen.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, rs);
                    // WG heightmaps have no trees; only probe the floor where the top could be water.
                    floor = top <= sea + 1 ? gen.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) : top;
                } else {
                    floor = (int) Math.floor(prelim.compute(new DensityFunction.SinglePointContext(x, 0, z)));
                    if (how == REFINE) floor = refine(fd, x, z, floor, minY, maxY);
                    top = Math.max(floor, sea);
                }
                Holder<Biome> b = bs.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(Math.max(floor, sea)),
                        QuartPos.fromBlock(z), sampler);
                int id;
                synchronized (lock) {
                    Integer known = ids.get(b);
                    if (known == null) { known = order.size(); ids.put(b, known); order.add(b); }
                    id = known;
                }
                int i = r * side + c;
                ground[i] = (short) floor; surface[i] = (short) top; biome[i] = (short) id;
            }
        });

        JsonArray biomes = new JsonArray();
        for (Holder<Biome> h : order) {
            JsonObject o = new JsonObject();
            o.addProperty("name", h.unwrapKey().map(k -> k.identifier().toString()).orElse("unknown"));
            o.addProperty("temp", h.value().getBaseTemperature());
            o.addProperty("downfall", downfall(h.value()));
            o.addProperty("precip", h.value().hasPrecipitation());
            biomes.add(o);
        }
        JsonObject head = new JsonObject();
        head.add("id", req.get("id"));
        head.addProperty("n", n);
        head.addProperty("sub", sub);
        head.add("biomes", biomes);
        head.addProperty("ms", (System.nanoTime() - t0) / 1_000_000);
        return new Result(head, ground, surface, biome, side);
    }

    private static Field climateField;
    private static Method downfallMethod;

    static float downfall(Biome b) {
        try {
            if (climateField == null) {
                for (Field f : Biome.class.getDeclaredFields())
                    if (f.getType().isRecord() && f.getType().getDeclaringClass() == Biome.class) { climateField = f; break; }
                climateField.setAccessible(true);
                var comps = climateField.getType().getRecordComponents();
                downfallMethod = comps[3].getAccessor();
                downfallMethod.setAccessible(true);
            }
            return (float) downfallMethod.invoke(climateField.get(b));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0.4f;
        }
    }
}
