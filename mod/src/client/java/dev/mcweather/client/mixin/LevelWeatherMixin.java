package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Client level: sky/fog darkening and thunder follow the model instead of vanilla's rain cycle. */
@Mixin(Level.class)
public abstract class LevelWeatherMixin {
    @Inject(method = "getRainLevel", at = @At("HEAD"), cancellable = true)
    private void arwen$rain(float f, CallbackInfoReturnable<Float> cir) {
        if ((Object) this instanceof ClientLevel && ClientWeather.active)
            cir.setReturnValue(0.8f * ClientWeather.lerp(f, ClientWeather.oDark, ClientWeather.dark));
    }

    @Inject(method = "getThunderLevel", at = @At("HEAD"), cancellable = true)
    private void arwen$thunder(float f, CallbackInfoReturnable<Float> cir) {
        if ((Object) this instanceof ClientLevel && ClientWeather.active)
            cir.setReturnValue(0.45f * ClientWeather.lerp(f, ClientWeather.oThunder, ClientWeather.thunder));
    }
}
