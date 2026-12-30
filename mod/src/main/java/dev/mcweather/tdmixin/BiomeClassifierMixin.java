package dev.mcweather.tdmixin;

import dev.mcweather.synop.Continent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Terrain Diffusion judges by the slope where woods thin out and rock begins; its pixel size (m) only serves to work
 * out that slope.
 */
@Pseudo
@Mixin(targets = "com.github.xandergos.terraindiffusionmc.pipeline.BiomeClassifier", remap = false)
public class BiomeClassifierMixin {
    @ModifyVariable(method = "classify([F[FII[FIIF)[S", at = @At("HEAD"), argsOnly = true, ordinal = 0, remap = false)
    private static float arwen$slopes(float pixel) { return pixel * Continent.slopes(); }
}
