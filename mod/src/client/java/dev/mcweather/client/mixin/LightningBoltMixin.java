package dev.mcweather.client.mixin;

import dev.mcweather.client.ClientLightning;
import dev.mcweather.client.ClientWeather;
import dev.mcweather.link.WorldScale;
import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla's bolt sounds are replaced: the impact is muted, the thunder (synthesised, by distance) arrives after the
 * sound has travelled to the camera instead of with the flash.
 */
@Mixin(LightningBolt.class)
public abstract class LightningBoltMixin {
    @Redirect(method = "tick", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;playLocalSound(DDDLnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V"))
    private void arwen$delayThunder(Level level, double x, double y, double z, SoundEvent ev, SoundSource src, float vol, float pitch, boolean dl) {
        Minecraft mc = Minecraft.getInstance();
        if (ClientWeather.active && ev == SoundEvents.LIGHTNING_BOLT_IMPACT) return;
        if (ClientWeather.active && ev == SoundEvents.LIGHTNING_BOLT_THUNDER && mc.gameRenderer != null) {
            Vec3 c = mc.gameRenderer.getMainCamera().position();
            double dx = x - c.x, dz = z - c.z;
            float amp = dev.mcweather.client.StrikeLog.ampNear(x, z);
            ClientLightning.lightUp(x, y + 30, z, 1.1f * amp * ClientLightning.closeBoost(Math.hypot(dx, dz) * WorldScale.h), true, false, y);
            ClientLightning.zap(x, y, z, amp);
            ClientLightning.thunder(dx, dz, Math.sqrt(dx * dx + dz * dz + (y - c.y) * (y - c.y)) * WorldScale.h, true);
            return;
        }
        level.playLocalSound(x, y, z, ev, src, vol, pitch, dl);
    }
}
