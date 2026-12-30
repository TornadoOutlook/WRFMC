package dev.mcweather.client.mixin;

import dev.mcweather.client.WorldPreview;
import dev.mcweather.synop.Continent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.file.Path;

/** World creation, tab "World", type ArWen: a map of the world the seed makes, beside or below the settings. */
@Mixin(CreateWorldScreen.class)
public abstract class CreateWorldScreenMixin extends Screen {
    @Shadow @Final private TabManager tabManager;
    @Shadow public abstract WorldCreationUiState getUiState();
    private CreateWorldScreenMixin(Component t) { super(t); }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void arwen$fresh(CallbackInfo ci) { Continent.fresh(); dev.mcweather.synop.Spawn.fresh(); }

    @Unique private static Path arwen$from;

    @Inject(method = "createTempDataPackDirFromExistingWorld", at = @At("HEAD"))
    private static void arwen$old(Path packs, Minecraft mc, CallbackInfoReturnable<Path> cir) { arwen$from = packs.toAbsolutePath().normalize().getParent(); }

    @Inject(method = "createFromExisting", at = @At("RETURN"))
    private static void arwen$copy(CallbackInfoReturnable<CreateWorldScreen> cir) {
        Path w = arwen$from; arwen$from = null;
        if (w == null || !Continent.copyFrom(w)) return;
        WorldCreationUiState ui = cir.getReturnValue().getUiState();
        var o = ui.getSettings().selectedDimensions().overworld();
        dev.mcweather.ArwenWeather.LOG.info("re-create {}: generator was {} {}", w.getFileName(), o.getClass().getSimpleName(), o instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator g ? g.generatorSettings() : "");
        for (var t : ui.getNormalPresetList()) if (t.preset() != null && t.preset().unwrapKey().map(k -> k.identifier().getNamespace().equals("arwenweather")).orElse(false)) { ui.setWorldType(t); break; }
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void arwen$preview(GuiGraphics g, int mx, int my, float dt, CallbackInfo ci) {
        Tab t = tabManager.getCurrentTab();
        if (t == null || !t.getTabTitle().equals(Component.translatable("createWorld.tab.world.title")) || !WorldPreview.arwen(getUiState())) return;
        int[] b = {0, 0};
        t.visitChildren(w -> {
            b[0] = Math.max(b[0], w.getRight()); b[1] = Math.max(b[1], w.getBottom());
            if (w instanceof EditBox e && !e.getValue().equals(getUiState().getSeed())) e.setValue(getUiState().getSeed());
        });
        int low = height - 36, side = Math.min(width - b[0] - 20, low - 44), below = Math.min(width - 20, low - b[1] - 22), s = Math.min(260, Math.max(side, below));
        if (s < 48) return;
        if (side >= below) WorldPreview.draw(g, getUiState(), b[0] + (width - b[0] - s) / 2, 28 + Math.max(0, (low - 28 - s - 12) / 2), s);
        else WorldPreview.draw(g, getUiState(), (width - s) / 2, b[1] + 8, s);
    }
}
