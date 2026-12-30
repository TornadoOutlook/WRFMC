package dev.mcweather.mixin;

import dev.mcweather.body.Noise;
import net.minecraft.world.entity.animal.fox.Fox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Foxes neither fall asleep nor sleep on while the weather is too loud. */
@Mixin(targets = "net.minecraft.world.entity.animal.fox.Fox$SleepGoal")
public abstract class FoxNoiseMixin {
    @Unique private Fox arwen$fox;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void arwen$who(Fox f, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) { arwen$fox = f; }

    @Inject(method = "canSleep", at = @At("RETURN"), cancellable = true)
    private void arwen$noise(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && arwen$fox != null && Noise.keepsAwake(arwen$fox, arwen$fox.blockPosition())) cir.setReturnValue(false);
    }
}
