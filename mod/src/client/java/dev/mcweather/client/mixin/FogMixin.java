package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWeather;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import net.minecraft.util.ARGB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Ground fog from the model: pulls the open-air fog in to the model's visibility and greys its colour. */
@Mixin(AtmosphericFogEnvironment.class)
public abstract class FogMixin {
    @Inject(method = "setupFog", at = @At("TAIL"))
    private void arwen$fog(FogData data, Camera camera, ClientLevel level, float renderDist, DeltaTracker dt, CallbackInfo ci) {
        dev.mcweather.client.VoxyFog.clear(data);
        if (!ClientWeather.active) return;
        if (ClientWeather.fogAmt >= 0.01f) {
            float a = ClientWeather.fogAmt;
            float end = ClientWeather.fogEnd(renderDist);
            float e = arwen$near(data.environmentalEnd, end, a);
            data.environmentalStart = Math.min(data.environmentalStart, e * (1f - a) * 0.1f);
            data.environmentalEnd = e;
            data.skyEnd = arwen$near(data.skyEnd, e, a);
            data.cloudEnd = arwen$near(data.cloudEnd, e, a);
        }
        float cin = ClientWeather.cloudIn;
        if (cin >= 0.01f) {   // inside a cloud: visibility ~0, a white wall two blocks away
            float e = arwen$near(data.environmentalEnd, 2f, cin);
            data.environmentalStart = Math.min(data.environmentalStart * (1f - cin), e * (1f - cin) * 0.1f);
            data.environmentalEnd = e;
            data.skyEnd = arwen$near(data.skyEnd, e, cin);
            data.cloudEnd = arwen$near(data.cloudEnd, e, cin);
        }
        float in = ClientWeather.fogAmt >= 0.01f || cin >= 0.01f ? dev.mcweather.client.Indoor.reach(camera.position()) : 0;
        if (in > 0) { data.environmentalStart = Math.max(0, data.environmentalStart) + in; data.environmentalEnd += in; }
    }

    /**
     * Fog end between far (a 0) and near (a 1), blended as thickness: distances of 1e9 blocks would swallow a share
     * of it.
     */
    @org.spongepowered.asm.mixin.Unique
    private static float arwen$near(float far, float near, float a) {
        return near >= far ? far : 1f / ((1f - a) / far + a / Math.max(near, 0.01f));
    }

    @Inject(method = "getBaseColor", at = @At("RETURN"), cancellable = true)
    private void arwen$fogColor(ClientLevel level, Camera camera, int renderDist, float pt, CallbackInfoReturnable<Integer> cir) {
        int c = cir.getReturnValue();
        boolean sky = dev.mcweather.client.SkyAtmo.on(level);
        if (sky) c = dev.mcweather.client.SkyAtmo.fogColor(camera, pt, level, c);   // the model sky's horizon here
        if (sky) dev.mcweather.client.SkyAtmo.clearAir(!ClientWeather.active ? 1f : 1f - Math.min(1f,
                Math.max(Math.max(ClientWeather.fogAmt, ClientWeather.cloudIn), 1.6f * ClientWeather.veil)));
        if (!ClientWeather.active || (ClientWeather.fogAmt < 0.01f && ClientWeather.cloudIn < 0.01f && ClientWeather.veil < 0.01f)) {
            dev.mcweather.client.RainDrops.FogTint.argb = ARGB.opaque(c);
            if (sky) cir.setReturnValue(c);
            return;
        }
        float r = ARGB.red(c), g = ARGB.green(c), b = ARGB.blue(c);
        float lum = 0.3f * r + 0.59f * g + 0.11f * b;
        // thicker fog is greyer and a little brighter by day (multiple scattering); dark nights stay dark
        float thick = ClientWeather.fogAmt * Math.max(0f, Math.min(1f, (2000f - ClientWeather.fogVis) / 1800f));
        float grey = Math.min(255f, lum * (1f + 0.15f * thick));
        // falling rain/snow under an overcast: the air goes grey too (the cloud shader veils the sky with this
        // colour)
        float m = Math.max(0.85f * thick, 0.9f * Math.min(1f, ClientWeather.veil * 1.6f));
        r += (grey - r) * m; g += (grey - g) * m; b += (grey - b) * m;
        // blowing snow / sand tints the haze, lit by the sky (keeps night dark)
        float bm = 0.8f * ClientWeather.blowAmt * Math.max(0f, Math.min(1f, (3000f - ClientWeather.fogVis) / 2500f));
        if (bm > 0.01f) {
            float lit = Math.min(255f, lum * 1.15f);
            r += (lit * ClientWeather.blowR - r) * bm; g += (lit * ClientWeather.blowG - g) * bm; b += (lit * ClientWeather.blowB - b) * bm;
            // over a snowfield the night is not black: the snow in the air is as pale as the snow on the ground
            if (ClientWeather.blowB > 0.8f) { float q = bm / 0.8f; r = Math.max(r, 36 * q); g = Math.max(g, 36 * q); b = Math.max(b, 56 * q); }
        }
        // inside a cloud: flat grey-white, brighter than the clear-air haze by day, dark at night
        float ci = ClientWeather.cloudIn;
        if (ci >= 0.01f) {
            float wt = Math.min(255f, lum * 1.2f);
            r += (wt - r) * ci; g += (wt - g) * ci; b += (wt * 1.02f - b) * ci;
            b = Math.min(255f, b);
        }
        // fog, rain and cloud under a thick overcast are lit by what comes through it: grey, not the white of
        // open-sky fog
        float dim = 1f - (1f - ClientWeather.ovcLight) * Math.max(Math.max(thick, ci), ClientWeather.wetShade());
        r *= dim; g *= dim; b *= dim;
        dev.mcweather.client.RainDrops.FogTint.argb = ARGB.color(255, (int) r, (int) g, (int) b);
        cir.setReturnValue(ARGB.color(ARGB.alpha(c), (int) r, (int) g, (int) b));
    }
}
