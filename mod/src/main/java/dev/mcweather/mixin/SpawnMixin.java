package dev.mcweather.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.mcweather.synop.Spawn;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.world.level.storage.ServerLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A new world's spawn as picked on the creation screen. Around the call: Terrain Diffusion replaces the method's
 * inside.
 */
@Mixin(MinecraftServer.class)
public class SpawnMixin {
    @WrapOperation(method = "createLevels", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;setInitialSpawn(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/storage/ServerLevelData;ZZLnet/minecraft/server/level/progress/LevelLoadListener;)V"))
    private void arwen$spawn(ServerLevel l, ServerLevelData d, boolean chest, boolean debug, LevelLoadListener listener, Operation<Void> op) {
        if (debug || !Spawn.apply(l, d, chest)) op.call(l, d, chest, debug, listener);
    }
}
