package dev.mcweather.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.SpringFeature;
import net.minecraft.world.level.levelgen.feature.configurations.SpringConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lava springs are meant for cave walls, but a bare steep mountainside has the same shape: no lava out of a wall that
 * opens to the sky.
 */
@Mixin(SpringFeature.class)
public class SpringMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void arwen$noLavaOutside(FeaturePlaceContext<SpringConfiguration> c, CallbackInfoReturnable<Boolean> cir) {
        if (!c.config().state.is(FluidTags.LAVA)) return;
        WorldGenLevel lv = c.level(); BlockPos o = c.origin(); BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (Direction d : Direction.Plane.HORIZONTAL)
            for (int i = 1; i <= 4; i++) {                                    // lava runs some blocks: a cave mouth counts too
                p.setWithOffset(o, d.getStepX() * i, 0, d.getStepZ() * i);
                if (!lv.isEmptyBlock(p)) break;
                if (lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX(), p.getZ()) <= p.getY()) { cir.setReturnValue(false); return; }
            }
    }
}
