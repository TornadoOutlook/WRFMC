package dev.mcweather.client.mixin;

import dev.mcweather.client.BreakSounds;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelEventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.block.LevelEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Blocks breaking by the dozen in one tick do not all sound at once (BreakSounds). */
@Mixin(LevelEventHandler.class)
public abstract class LevelEventHandlerMixin {
    @Redirect(method = "levelEvent", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;playLocalSound(Lnet/minecraft/core/BlockPos;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V"))
    private void arwen$breakSound(ClientLevel l, BlockPos at, SoundEvent ev, SoundSource src, float vol, float pitch, boolean delay, int type, BlockPos pos, int data) {
        float k = type == LevelEvent.PARTICLES_DESTROY_BLOCK ? BreakSounds.pitch(at, ev) : 1f;
        if (k > 0) l.playLocalSound(at, ev, src, vol, pitch * k, delay);
    }
}
