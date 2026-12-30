package dev.mcweather.client.mixin;

import dev.mcweather.client.ContinentScreen;
import dev.mcweather.client.WorldPreview;
import net.minecraft.client.gui.screens.worldselection.PresetEditor;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The game's "Customize" button opens the sliders of the land for worlds of type ArWen. */
@Mixin(WorldCreationUiState.class)
public abstract class WorldCreationUiStateMixin {
    @Inject(method = "getPresetEditor", at = @At("HEAD"), cancellable = true)
    private void arwen$editor(CallbackInfoReturnable<PresetEditor> cir) {
        WorldCreationUiState ui = (WorldCreationUiState) (Object) this;
        if (WorldPreview.arwen(ui)) cir.setReturnValue((screen, ctx) -> new ContinentScreen(screen, ui));
    }
}
