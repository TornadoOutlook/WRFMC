package dev.mcweather.client.mixin;

import dev.mcweather.client.FarTerrain;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * With land drawn behind the chunks their edge needs no fog wall (as Voxy does it). Weather fog is separate and
 * stays.
 */
@Mixin(FogRenderer.class)
public abstract class FogEdgeMixin {
    @ModifyVariable(method = "updateBuffer", at = @At("HEAD"), argsOnly = true, ordinal = 2)
    private float arwen$edgeStart(float v) { return FarTerrain.shown() ? Math.max(v, 1e8f) : v; }

    @ModifyVariable(method = "updateBuffer", at = @At("HEAD"), argsOnly = true, ordinal = 3)
    private float arwen$edgeEnd(float v) { return FarTerrain.shown() ? Math.max(v, 1e9f) : v; }
}
