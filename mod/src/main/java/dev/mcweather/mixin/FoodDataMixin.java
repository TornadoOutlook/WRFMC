package dev.mcweather.mixin;

import dev.mcweather.body.BodyHeat;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.food.FoodData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(FoodData.class)
public abstract class FoodDataMixin {
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;isHurt()Z"), require = 2)
    private boolean arwen$isHurt(ServerPlayer p) {
        return p.isHurt() && !BodyHeat.noRegen(p);
    }
}
