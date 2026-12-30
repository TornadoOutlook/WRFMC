package dev.mcweather.mixin;

import dev.mcweather.wind.CrackedGlass;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Glass and its cracked twin hide the face between them, as two glass blocks do. */
@Mixin(HalfTransparentBlock.class)
public class GlassCullMixin {
    @Inject(method = "skipRendering", at = @At("HEAD"), cancellable = true)
    private void arwen$crackedCull(BlockState self, BlockState adj, Direction d, CallbackInfoReturnable<Boolean> cir) {
        if (adj.getBlock() != self.getBlock() && CrackedGlass.same(self.getBlock(), adj.getBlock())) cir.setReturnValue(true);
    }
}
