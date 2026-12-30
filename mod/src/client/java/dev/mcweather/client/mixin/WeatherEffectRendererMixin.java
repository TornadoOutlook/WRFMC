package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Rain and snow columns from the model: where it falls and as what (model rain vs snow rate); how it looks and moves
 * (kind, density, fall speed, wind slant, gusts, curtains) is PrecipRender.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    @Inject(method = "getPrecipitationAt", at = @At("HEAD"), cancellable = true)
    private void arwen$type(Level level, BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (level instanceof ClientLevel && ClientWeather.active)
            cir.setReturnValue(ClientWeather.typeAt(pos.getX() + 0.5, pos.getZ() + 0.5));
    }

    @Redirect(method = "extractRenderState", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getRainLevel(F)F"))
    private float arwen$intensity(Level level, float f) {
        if (level instanceof ClientLevel && ClientWeather.active) return ClientWeather.lerp(f, ClientWeather.oPrecip, ClientWeather.precip);
        return level.getRainLevel(f);
    }

    @Redirect(method = "tickRainParticles", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F"))
    private float arwen$particles(ClientLevel level, float f) {
        // splashes scale with the rain rate (count ~ f^2): few in drizzle, a carpet in a cloudburst; none for snow
        if (ClientWeather.active) {
            float m = Math.min(3f, (float) Math.pow(Math.max(0f, ClientWeather.rainRate) / 10f, 0.7));
            return ClientWeather.rainRate < 0.05f ? 0f : (float) Math.sqrt(m);
        }
        return level.getRainLevel(f);
    }

    /** No blue squares: the drops burst in their own colour (core/rain). Smoke over lava and fires stays. */
    @Redirect(method = "tickRainParticles", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;addParticle(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)V"))
    private void arwen$splash(ClientLevel level, net.minecraft.core.particles.ParticleOptions o, double x, double y, double z, double a, double b, double c) {
        if (o == net.minecraft.core.particles.ParticleTypes.RAIN && (dev.mcweather.client.RainDrops.on() || dev.mcweather.client.CloudSettings.rainOff)) return;
        level.addParticle(o, x, y, z, a, b, c);
    }

    /**
     * Vanilla's rain noise ignores what is overhead: rain on the roof as thick as it is, rain outside through the
     * openings.
     */
    @Redirect(method = "tickRainParticles", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;playLocalSound(Lnet/minecraft/core/BlockPos;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V"))
    private void arwen$rainSound(ClientLevel level, BlockPos pos, net.minecraft.sounds.SoundEvent ev, net.minecraft.sounds.SoundSource src, float vol, float pitch, boolean delay) {
        float in = dev.mcweather.client.Indoor.amount, k = ev == net.minecraft.sounds.SoundEvents.WEATHER_RAIN_ABOVE
                ? 1f - in + in * Math.max(dev.mcweather.client.Indoor.patter, 0.5f * dev.mcweather.client.Indoor.air) : dev.mcweather.client.Indoor.air;
        if (vol * k >= 0.004f) level.playLocalSound(pos, ev, src, vol * k, pitch, delay);
    }

    /** Our own rain/snow passes (PrecipRender) while the model drives the weather. */
    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void arwen$render(net.minecraft.client.renderer.MultiBufferSource buffers, net.minecraft.world.phys.Vec3 cam,
                              net.minecraft.client.renderer.state.WeatherRenderState st, CallbackInfo ci) {
        dev.mcweather.client.DebugColours.render(buffers, cam);
        if (!ClientWeather.active) return;
        dev.mcweather.client.PrecipRender.render(buffers, cam, st);
        ci.cancel();
    }
}
