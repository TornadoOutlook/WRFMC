package dev.mcweather.client.far;

import dev.mcweather.ArwenWeather;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** FarOverlay on Voxy's sections. One per mesh thread and use (keeps its buffers). */
public final class FarVoxy {
    private final long[] buf = new long[32768], above = new long[1024];
    private final FarOverlay.Sample sample = new FarOverlay.Sample();

    public long[] weather(WorldEngine world, WorldSection s, boolean beside) {
        long[] raw = s._unsafeGetRawDataArray();
        try {
            if (!FarWeather.on()) { if (!beside) FarWeather.plain(s.key); return raw; }
            if (beside) sample.take(FarWeather.WEATHER, s.lvl, s.x, s.z); else FarWeather.drawn(sample, s.key, s.lvl, s.x, s.z);
            if (sample.sig == 0 || beside && !sample.anyFlood && !sample.anyWind && !sample.anyMud) return raw;
            long[] up = null;
            WorldSection a = world.acquireIfExists(s.lvl, s.x, s.y + 1, s.z);
            if (a != null) try { System.arraycopy(a._unsafeGetRawDataArray(), 0, above, 0, 1024); up = above; } finally { a.release(); }
            long[] out = FarOverlay.apply(raw, up, buf, s.lvl, s.x, s.y, s.z, sample, kinds(world.getMapper()), beside);
            if (out != raw && !beside) FarWeather.changed++;
            return out;
        } catch (Throwable t) { FarWeather.fail(t); return raw; }
    }

    private static final Map<Mapper, Ids> IDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile Ids last;

    private static FarOverlay.Kinds kinds(Mapper m) {
        Ids i = last;
        if (i != null && i.map.get() == m) return i;
        return last = IDS.computeIfAbsent(m, Ids::new);
    }

    /** Block ids of one world's Voxy storage. The three blocks drawn are registered there on first use. */
    private static final class Ids implements FarOverlay.Kinds {
        final java.lang.ref.WeakReference<Mapper> map;
        final int snow, layer, water, mud;
        volatile byte[] kind = new byte[4096];
        Ids(Mapper m) {
            map = new java.lang.ref.WeakReference<>(m);
            snow = m.getIdForBlockState(Blocks.SNOW_BLOCK.defaultBlockState());
            layer = m.getIdForBlockState(Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1));
            water = m.getIdForBlockState(Blocks.WATER.defaultBlockState());
            mud = m.getIdForBlockState(dev.mcweather.client.FloodLook.FAR);
        }
        public int snowBlock() { return snow; }
        public int snowLayer() { return layer; }
        public int water() { return water; }
        public int mud() { return mud; }
        public int kind(int id) {
            byte[] k = kind;
            if (id < k.length && k[id] != 0) return k[id] - 1;
            Mapper m = map.get();
            int v = m == null ? FarOverlay.THIN : of(m.getBlockStateFromBlockId(id));
            synchronized (this) {
                if (id >= kind.length) kind = java.util.Arrays.copyOf(kind, Math.max(id + 1, kind.length * 2));
                kind[id] = (byte) (v + 1);
            }
            return v;
        }
        private static int of(BlockState b) {
            if (b.isAir()) return FarOverlay.AIR;
            if (b.is(Blocks.SNOW) || b.is(ArwenWeather.HAIL_LAYER) || b.is(ArwenWeather.HAIL_SUNKEN) || b.is(ArwenWeather.SNOW_SUNKEN)) return FarOverlay.LAYER;
            if (b.is(Blocks.SNOW_BLOCK) || b.is(Blocks.POWDER_SNOW)) return FarOverlay.WHITE;
            if (b.getBlock() instanceof LeavesBlock) return b.is(Blocks.SPRUCE_LEAVES) ? FarOverlay.NEEDLE : FarOverlay.LEAF;
            if (b.is(BlockTags.LOGS)) return b.is(BlockTags.SPRUCE_LOGS) ? FarOverlay.NEEDLE_LOG : FarOverlay.LOG;
            if (b.is(Blocks.WATER)) return FarOverlay.WATER;
            if (!b.getFluidState().isEmpty() || b.is(BlockTags.ICE)) return FarOverlay.FLUID;
            return b.getLightBlock() >= 15 ? FarOverlay.SOLID : FarOverlay.THIN;
        }
    }
}
