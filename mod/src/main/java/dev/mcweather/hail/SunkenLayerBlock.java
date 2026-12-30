package dev.mcweather.hail;

import com.mojang.serialization.MapCodec;
import dev.mcweather.ArwenWeather;
import dev.mcweather.link.HailMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Snow or hail layers that lie on something ending inside the block below (a bottom slab, thinner snow or hail): the
 * same 1-8 layers, started DROP x 2 px under this block's floor, so they rest on it without a gap. DROP 0: 1 px under
 * it, on a dirt path or farmland.
 */
public class SunkenLayerBlock extends SnowLayerBlock {
    public static final MapCodec<SnowLayerBlock> CODEC = simpleCodec(SunkenLayerBlock::new);
    public static final IntegerProperty DROP = IntegerProperty.create("drop", 0, 8);

    private static final VoxelShape[][] SHAPES = new VoxelShape[9][9];
    static {
        for (int n = 0; n <= 8; n++) SHAPES[0][n] = n == 0 ? Shapes.empty() : Shapes.box(0, -1 / 16.0, 0, 1, (2 * n - 1) / 16.0, 1);
        for (int d = 1; d <= 8; d++) for (int n = 0; n <= 8; n++)
            SHAPES[d][n] = n == 0 ? Shapes.empty() : Shapes.box(0, -d / 8.0, 0, 1, (n - d) / 8.0, 1);
    }

    public SunkenLayerBlock(Properties p) {
        super(p);
        registerDefaultState(defaultBlockState().setValue(DROP, 4));
    }

    @Override public MapCodec<SnowLayerBlock> codec() { return CODEC; }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) { super.createBlockStateDefinition(b); b.add(DROP); }

    @Override protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) { return SHAPES[s.getValue(DROP)][s.getValue(LAYERS)]; }
    @Override protected VoxelShape getCollisionShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) { return SHAPES[s.getValue(DROP)][s.getValue(LAYERS) - 1]; }
    @Override protected VoxelShape getBlockSupportShape(BlockState s, BlockGetter l, BlockPos p) { return Shapes.empty(); }
    @Override protected VoxelShape getVisualShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) { return SHAPES[s.getValue(DROP)][s.getValue(LAYERS)]; }
    @Override protected boolean useShapeForLightOcclusion(BlockState s) { return false; }

    @Override
    protected boolean canSurvive(BlockState s, LevelReader l, BlockPos p) {
        BlockState b = l.getBlockState(p.below());
        return b.getBlock() instanceof SnowLayerBlock || low(b) != 0;
    }

    /**
     * How far the top of this ground ends below a full block: 4 a bottom slab (four layers), 1 a path or farmland (1
     * px), 0 anything else.
     */
    public static int low(BlockState b) { return lowSlab(b) ? 4 : b.is(Blocks.DIRT_PATH) || b.is(Blocks.FARMLAND) ? 1 : 0; }

    private static boolean lowSlab(BlockState b) {
        return b.getBlock() instanceof SlabBlock && b.getValue(SlabBlock.TYPE) == SlabType.BOTTOM && b.getFluidState().isEmpty();
    }

    @Override
    protected void randomTick(BlockState st, ServerLevel l, BlockPos pos, RandomSource r) {
        if (!st.is(ArwenWeather.HAIL_SUNKEN)) return;
        int want = HailMap.layers(pos.getX() + 0.5, pos.getZ() + 0.5, pos.getX(), pos.getZ()), have = st.getValue(LAYERS);
        if (want >= have) return;
        l.setBlock(pos, have <= 1 || want <= 0 ? Blocks.AIR.defaultBlockState() : st.setValue(LAYERS, have - 1), Block.UPDATE_ALL);
    }
}
