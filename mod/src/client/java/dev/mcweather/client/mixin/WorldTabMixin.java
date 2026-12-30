package dev.mcweather.client.mixin;

import dev.mcweather.client.SpawnScreen;
import dev.mcweather.synop.Spawn;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.tabs.GridLayoutTab;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** World creation, tab "World": where the new world starts. */
@Mixin(targets = "net.minecraft.client.gui.screens.worldselection.CreateWorldScreen$WorldTab")
public abstract class WorldTabMixin extends GridLayoutTab {
    private WorldTabMixin(Component t) { super(t); }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void arwen$spawn(CreateWorldScreen screen, CallbackInfo ci) {
        var ui = screen.getUiState();
        CycleButton<Spawn.Mode> mode = CycleButton.<Spawn.Mode>builder(m -> Component.translatable("arwenweather.spawn." + m.name().toLowerCase(java.util.Locale.ROOT)), Spawn.mode)
                .withValues(Spawn.Mode.values()).withTooltip(m -> Tooltip.create(Component.translatable("arwenweather.spawn." + m.name().toLowerCase(java.util.Locale.ROOT) + ".tip")))
                .create(0, 0, 150, 20, Component.translatable("arwenweather.spawn"), (b, m) -> { Spawn.mode = m; ui.onChanged(); });
        Button pick = Button.builder(Component.translatable("arwenweather.spawn.pick"), b -> Minecraft.getInstance().setScreen(new SpawnScreen(screen, ui))).build();
        ui.addListener(u -> {
            mode.setValue(Spawn.mode); pick.active = Spawn.mode == Spawn.Mode.CUSTOM;
            pick.setMessage(pick.active ? Component.literal("X " + Spawn.x + "  Z " + Spawn.z) : Component.translatable("arwenweather.spawn.pick"));
        });
        layout.addChild(mode, 3, 0); layout.addChild(pick, 3, 1);          // rows 0 to 2 are the game's own
    }
}
