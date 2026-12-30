package dev.mcweather.mixin;

import dev.mcweather.body.Noise;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.SleepInBed;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Villagers stay awake while the weather is too loud at their bed. */
@Mixin(SleepInBed.class)
public abstract class SleepNoiseMixin {
    @Inject(method = "checkExtraStartConditions", at = @At("RETURN"), cancellable = true)
    private void arwen$noise(ServerLevel l, LivingEntity e, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && e.getBrain().getMemory(MemoryModuleType.HOME).map(b -> Noise.keepsAwake(e, b.pos())).orElse(false)) cir.setReturnValue(false);
    }
}
