package dev.mcweather.tdmixin;

import dev.mcweather.synop.Continent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.github.xandergos.terraindiffusionmc.pipeline.SyntheticMapFactory", remap = false)
public class SyntheticMapFactoryMixin {
    @Inject(method = "sample(IIII)[[[F", at = @At("RETURN"), remap = false)
    private void arwen$continent(int x1, int y1, int x2, int y2, CallbackInfoReturnable<float[][][]> cir) { Continent.steer(cir.getReturnValue(), x1, y1); }
}
