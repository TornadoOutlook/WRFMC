package dev.mcweather.client.voxymixin;

import dev.mcweather.client.far.FarVoxy;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The weather goes into the blocks Voxy is about to mesh, and into its neighbours' (their borders decide which faces
 * show).
 */
@Mixin(value = RenderDataFactory.class, remap = false)
public abstract class RenderDataFactoryMixin {
    @Shadow @Final private WorldEngine world;
    @Unique private final FarVoxy arwen$own = new FarVoxy(), arwen$beside = new FarVoxy();

    @Redirect(method = "generateMesh", at = @At(value = "INVOKE", target = "Lme/cortex/voxy/common/world/WorldSection;_unsafeGetRawDataArray()[J"))
    private long[] arwen$weather(WorldSection s) {
        return arwen$own.weather(this.world, s, false);
    }

    @Redirect(method = "acquireNeighborData", at = @At(value = "INVOKE", target = "Lme/cortex/voxy/common/world/WorldSection;_unsafeGetRawDataArray()[J"))
    private long[] arwen$weatherBeside(WorldSection s) {
        return arwen$beside.weather(this.world, s, true);
    }
}
