package dev.mcweather.mixin;

import dev.mcweather.body.BodyHeat;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drinks and soups quench thirst when they finish (before the stack is used up). */
@Mixin(LivingEntity.class)
public abstract class DrinkMixin {
    @Inject(method = "completeUsingItem", at = @At("HEAD"))
    private void arwen$drink(CallbackInfo ci) {
        if ((Object) this instanceof ServerPlayer p) BodyHeat.consumed(p, p.getUseItem().copy());
    }
}
