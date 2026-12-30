package dev.mcweather.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Snow layers on powder snow are its loose top: whoever would sink into the powder sinks through them. The server
 * checks a player's move with a context that says "placement": that must sink too, or the player hangs at the
 * surface.
 */
@Mixin(SnowLayerBlock.class)
public class SnowSinkMixin {
    @Inject(method = "getCollisionShape", at = @At("HEAD"), cancellable = true)
    private void arwen$sink(BlockState s, BlockGetter l, BlockPos p, CollisionContext c, CallbackInfoReturnable<VoxelShape> r) {
        if (c instanceof EntityCollisionContext e && e.getEntity() != null && l.getBlockState(p.below()).is(Blocks.POWDER_SNOW)
                && (e.getEntity() instanceof net.minecraft.world.entity.player.Player || !PowderSnowBlock.canEntityWalkOnPowderSnow(e.getEntity()))) r.setReturnValue(Shapes.empty());
    }
}
