package dev.mcweather.mixin;

import dev.mcweather.river.Rivers;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Flood water is moved by the flood simulation alone: the game's own rules would spread it and leave springs behind.
 */
@Mixin(FlowingFluid.class)
public abstract class FloodStillMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void arwen$still(ServerLevel l, BlockPos p, BlockState s, FluidState f, CallbackInfo ci) {
        if (f.is(FluidTags.WATER) && l.dimension() == net.minecraft.world.level.Level.OVERWORLD && Rivers.holds(p.getX(), p.getY(), p.getZ())) ci.cancel();
    }
}
