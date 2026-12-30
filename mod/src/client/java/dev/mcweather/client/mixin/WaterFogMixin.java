package dev.mcweather.client.mixin;

import dev.mcweather.client.VoxyFog;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.WaterFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WaterFogEnvironment.class)
public abstract class WaterFogMixin {
    @Inject(method = "setupFog", at = @At("TAIL"))
    private void arwen$clear(FogData data, Camera camera, ClientLevel level, float renderDist, DeltaTracker dt, CallbackInfo ci) { VoxyFog.clear(data); }
}
