package dev.mcweather.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.PowderSnowBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** A fall into it hurts like one on the ground: the game's powder swallows the whole fall. */
@Mixin(PowderSnowBlock.class)
public class PowderSinkMixin {
    @Redirect(method = "getCollisionShape", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/PowderSnowBlock;canEntityWalkOnPowderSnow(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean arwen$sink(Entity e) { return !(e instanceof Player) && PowderSnowBlock.canEntityWalkOnPowderSnow(e); }

    @org.spongepowered.asm.mixin.injection.Inject(method = "fallOn", at = @At("HEAD"))
    private void arwen$hurt(net.minecraft.world.level.Level l, net.minecraft.world.level.block.state.BlockState s, net.minecraft.core.BlockPos p, Entity e, double fell,
                            org.spongepowered.asm.mixin.injection.callback.CallbackInfo c) {
        e.causeFallDamage(fell, 1.0F, e.damageSources().fall());
    }
}
