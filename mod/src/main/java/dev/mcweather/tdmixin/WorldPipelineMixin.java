package dev.mcweather.tdmixin;

import dev.mcweather.synop.Continent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Its climate follows from them. */
@Pseudo
@Mixin(targets = "com.github.xandergos.terraindiffusionmc.pipeline.WorldPipeline", remap = false)
public class WorldPipelineMixin {
    @Inject(method = "computeElev(IIII)[F", at = @At("RETURN"), remap = false)
    private void arwen$rugged(int i1, int j1, int i2, int j2, CallbackInfoReturnable<float[]> cir) { Continent.rugged(cir.getReturnValue(), i1, j1, i2, j2); }
}
