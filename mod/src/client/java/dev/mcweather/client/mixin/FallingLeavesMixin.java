package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientWind;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.FallingLeavesParticle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Falling leaves fly at the speed of the local wind, with some flutter, and tumble faster the harder it blows. */
@Mixin(FallingLeavesParticle.class)
public abstract class FallingLeavesMixin extends SingleQuadParticle {
    @Shadow private float rotSpeed;

    protected FallingLeavesMixin(ClientLevel l, double x, double y, double z, TextureAtlasSprite s) { super(l, x, y, z, s); }

    @Inject(method = "tick", at = @At("HEAD"))
    private void arwen$fly(CallbackInfo ci) {
        if (!ClientWind.blowing || !ClientWind.inOpen(x, y, z)) return;
        double[] v = ClientWind.leaf(xd, yd, zd, System.identityHashCode(this) & 1023, lifetime);
        xd = v[0]; yd = v[1]; zd = v[2];
        double spin = Math.min(9, 0.5 + 0.5 * ClientWind.air);                    // rad/s
        rotSpeed += (float) ((rotSpeed < 0 ? -spin : spin) - rotSpeed) * 0.15f;
    }
}
