package dev.mcweather.hail;

import com.mojang.serialization.MapCodec;
import dev.mcweather.link.HailMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

public class HailLayerBlock extends SnowLayerBlock {
    public static final MapCodec<SnowLayerBlock> CODEC = simpleCodec(HailLayerBlock::new);

    public HailLayerBlock(Properties p) { super(p); }

    @Override
    public MapCodec<SnowLayerBlock> codec() { return CODEC; }

    @Override
    protected void randomTick(BlockState st, ServerLevel l, BlockPos pos, RandomSource r) {
        int want = HailMap.layers(pos.getX() + 0.5, pos.getZ() + 0.5, pos.getX(), pos.getZ());
        int have = st.getValue(LAYERS);
        if (want >= have) return;
        if (have <= 1 || want <= 0) l.setBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        else l.setBlock(pos, st.setValue(LAYERS, have - 1), Block.UPDATE_ALL);
    }
}
