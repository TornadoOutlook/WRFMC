package dev.mcweather.mixin;

import dev.mcweather.link.WeatherState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * While the model drives the weather, vanilla's biome-temperature freezing and snow piling are off: lakes freeze and
 * thaw from the model's skin temperature (WorldWeather.ice) and snow follows the snow map.
 */
@Mixin(Biome.class)
public abstract class VanillaFreezeMixin {
    @Inject(method = "shouldFreeze(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;Z)Z", at = @At("HEAD"), cancellable = true)
    private void arwen$noFreeze(LevelReader l, BlockPos p, boolean edge, CallbackInfoReturnable<Boolean> cir) {
        if (WeatherState.latest != null && !(l instanceof net.minecraft.server.level.WorldGenRegion)) cir.setReturnValue(false);
    }

    @Inject(method = "shouldSnow", at = @At("HEAD"), cancellable = true)
    private void arwen$noSnow(LevelReader l, BlockPos p, CallbackInfoReturnable<Boolean> cir) {
        if (WeatherState.latest != null && !(l instanceof net.minecraft.server.level.WorldGenRegion)) cir.setReturnValue(false);
    }
}
