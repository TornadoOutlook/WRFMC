package dev.mcweather.station;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.function.Consumer;

/** A Stevenson screen on legs. It logs the model's surface weather at its column; right-click opens the graphs. */
public class WeatherStationBlock extends Block {
    public static final MapCodec<WeatherStationBlock> CODEC = simpleCodec(WeatherStationBlock::new);
    /** Set by the client initialiser; opens the graph screen for a station position (client thread). */
    public static volatile Consumer<BlockPos> openScreen = p -> {};

    private static final VoxelShape SHAPE = Shapes.or(
            box(2, 7, 2, 14, 15, 14),
            box(1, 15, 1, 15, 16, 15),
            box(3, 0, 3, 5, 7, 5), box(11, 0, 3, 13, 7, 5), box(3, 0, 11, 5, 7, 13), box(11, 0, 11, 13, 7, 13));

    public WeatherStationBlock(Properties p) { super(p); }

    @Override
    protected MapCodec<? extends Block> codec() { return CODEC; }

    @Override
    protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) { return SHAPE; }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, LivingEntity by, ItemStack stack) {
        super.setPlacedBy(level, pos, state, by, stack);
        if (!level.isClientSide()) StationLog.add(level, pos);
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState s, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (level.isClientSide()) openScreen.accept(pos.immutable());
        else StationLog.add(level, pos);
        return InteractionResult.SUCCESS;
    }
}
