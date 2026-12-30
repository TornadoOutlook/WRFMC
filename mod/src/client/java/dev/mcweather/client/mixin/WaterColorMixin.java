package dev.mcweather.client.mixin;

import dev.mcweather.client.FloodLook;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Flood water is brown with soil, and pale with foam where it runs wild. The game and Sodium both take the colour of
 * water here.
 */
@Mixin(BiomeColors.class)
public class WaterColorMixin {
    @Inject(method = "getAverageWaterColor", at = @At("RETURN"), cancellable = true)
    private static void arwen$mud(BlockAndTintGetter level, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        int c = cir.getReturnValue();
        // Voxy asks once per biome and block state, with no real place
        if (level.getClass().getName().startsWith("me.cortex.voxy")) { if (level.getBlockState(pos) == FloodLook.FAR) c = FloodLook.far(c); }
        else c = FloodLook.tint(pos.getX(), pos.getY(), pos.getZ(), c);
        if (c != cir.getReturnValue()) cir.setReturnValue(c);
    }
}
