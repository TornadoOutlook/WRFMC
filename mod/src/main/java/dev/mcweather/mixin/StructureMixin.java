package dev.mcweather.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.mcweather.synop.Harsh;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * No villages, pyramids and the like where nobody could live (Harsh). Also asked by /locate and maps, so those do not
 * lead there.
 */
@Mixin(Structure.class)
public class StructureMixin {
    @Inject(method = "findValidGenerationPoint", at = @At("HEAD"), cancellable = true)
    private void arwen$desert(Structure.GenerationContext c, CallbackInfoReturnable<Optional<Structure.GenerationStub>> cir) {
        if (Harsh.barsWide((Structure) (Object) this, c)) cir.setReturnValue(Optional.empty());
    }

    @ModifyReturnValue(method = "findValidGenerationPoint", at = @At("RETURN"))
    private Optional<Structure.GenerationStub> arwen$habitable(Optional<Structure.GenerationStub> r, Structure.GenerationContext c) {
        return r.isPresent() && Harsh.bars((Structure) (Object) this, c) ? Optional.empty() : r;
    }
}
