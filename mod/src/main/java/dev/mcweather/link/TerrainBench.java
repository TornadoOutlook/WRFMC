package dev.mcweather.link;

import com.google.gson.JsonObject;
import dev.mcweather.ArwenWeather;
import net.minecraft.server.level.ServerLevel;

import java.util.Arrays;

/** /arwen bench n: samples an n x n grid (300-block spacing) around spawn both ways and compares. */
public final class TerrainBench {
    private TerrainBench() {}

    public static String run(ServerLevel level, int n) {
        return one(level, n, TerrainSampler.PRELIM) + "\n" + one(level, n, TerrainSampler.REFINE);
    }

    static String one(ServerLevel level, int n, int how) {
        int sea = level.getChunkSource().getGenerator().getSeaLevel();
        JsonObject req = new JsonObject();
        req.addProperty("id", 0); req.addProperty("n", n); req.addProperty("sub", 1);
        req.addProperty("dx", 300.0); req.addProperty("x0", -n * 150.0); req.addProperty("z0", -n * 150.0);
        TerrainSampler.Result fast = TerrainSampler.sample(level, req, how);
        TerrainSampler.Result ex = TerrainSampler.sample(level, req, TerrainSampler.EXACT);
        int cnt = n * n, land = 0, wrongWet = 0, maxY = Integer.MIN_VALUE, maxYex = Integer.MIN_VALUE;
        double[] err = new double[cnt];
        double bias = 0;
        for (int i = 0; i < cnt; i++) {
            int e = ex.ground()[i], f = fast.ground()[i];
            err[i] = Math.abs(f - e);
            bias += f - e;
            if (ex.surface()[i] > sea) land++;
            if ((ex.surface()[i] > sea) != (fast.surface()[i] > sea)) wrongWet++;
            maxY = Math.max(maxY, f); maxYex = Math.max(maxYex, e);
        }
        double[] s = err.clone();
        Arrays.sort(s);
        String msg = String.format("bench %dx%d method %d: fast %s ms, exact %s ms | ground |err| mean %.1f p95 %.0f max %.0f, bias %+.1f | land/sea flips %d of %d (land %d) | max y prelim %d exact %d",
                n, n, how, fast.head().get("ms"), ex.head().get("ms"), Arrays.stream(err).average().orElse(0), s[(int) (0.95 * (cnt - 1))],
                s[cnt - 1], bias / cnt, wrongWet, cnt, land, maxY, maxYex);
        ArwenWeather.LOG.info(msg);
        return msg;
    }
}
