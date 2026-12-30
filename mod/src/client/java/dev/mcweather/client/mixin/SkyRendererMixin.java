package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWeather;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.util.ARGB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Inside a cloud or thick fog the sun, moon, stars and sunset glow fade out instead of shining through the whiteout.
 */
@Mixin(SkyRenderer.class)
public abstract class SkyRendererMixin {
    /** 1 = clear view of the sky, 0 = full whiteout. */
    private static float arwen$clear() {
        if (ClientWeather.devCloudIn >= 0) return 1f - Math.min(1f, ClientWeather.devCloudIn);
        if (!ClientWeather.active) return 1f;
        float fog = ClientWeather.fogAmt * Math.max(0f, Math.min(1f, (1500f - ClientWeather.fogVis) / 1300f));
        return 1f - Math.max(Math.max(Math.min(1f, ClientWeather.cloudIn), fog), Math.max(ClientWeather.sunDim, ClientWeather.sunOcc));
    }

    @ModifyVariable(method = "renderSunMoonAndStars", at = @At("HEAD"), argsOnly = true, ordinal = 3)
    private float arwen$sunMoon(float a) { return a * arwen$clear(); }

    @ModifyVariable(method = "renderSunMoonAndStars", at = @At("HEAD"), argsOnly = true, ordinal = 4)
    private float arwen$stars(float a) { return a * arwen$clear(); }

    @ModifyVariable(method = "renderSunriseAndSunset", at = @At("HEAD"), argsOnly = true)
    private int arwen$glow(int c) { return ARGB.color((int) (ARGB.alpha(c) * arwen$clear()), c); }

    /** The model sky (SkyAtmo) replaces the flat sky disc ... */
    @Inject(method = "renderSkyDisc", at = @At("HEAD"), cancellable = true)
    private void arwen$skyDisc(int color, CallbackInfo ci) { if (dev.mcweather.client.SkyAtmo.draw()) ci.cancel(); }

    /** ... and carries its own sunrise and sunset colours. */
    @Inject(method = "renderSunriseAndSunset", at = @At("HEAD"), cancellable = true)
    private void arwen$sunset(com.mojang.blaze3d.vertex.PoseStack ps, float angle, int color, CallbackInfo ci) {
        if (dev.mcweather.client.SkyAtmo.on(net.minecraft.client.Minecraft.getInstance().level)) ci.cancel();
    }

    /** The land beyond the chunks, after sun, moon and stars (it stands before them) and before all terrain. */
    @Inject(method = "renderSunMoonAndStars", at = @At("RETURN"))
    private void arwen$farTerrain(CallbackInfo ci) { dev.mcweather.client.FarTerrain.draw(); }
}
