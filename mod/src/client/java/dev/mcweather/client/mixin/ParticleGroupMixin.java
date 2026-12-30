package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWind;
import net.minecraft.client.particle.FallingLeavesParticle;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleGroup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Wind carries particles (smoke, dust, rain splashes) that are out in the open. */
@Mixin(ParticleGroup.class)
public abstract class ParticleGroupMixin {
    @Inject(method = "tickParticle", at = @At("HEAD"))
    private void arwen$wind(Particle particle, CallbackInfo ci) {
        if (!ClientWind.blowing || particle instanceof FallingLeavesParticle) return;
        ParticleAccessor p = (ParticleAccessor) particle;
        if (!ClientWind.inOpen(p.arwen$x(), p.arwen$y(), p.arwen$z())) return;
        p.arwen$xd(p.arwen$xd() + (ClientWind.partX - p.arwen$xd()) * ClientWind.partRate);
        p.arwen$zd(p.arwen$zd() + (ClientWind.partZ - p.arwen$zd()) * ClientWind.partRate);
    }
}
