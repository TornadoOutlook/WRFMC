package dev.mcweather.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

public class ArwenWeatherClient implements ClientModInitializer {
    private static final java.util.concurrent.atomic.AtomicBoolean PAUSED = new java.util.concurrent.atomic.AtomicBoolean();   // a paused tick is queued
    static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("arwenweather", "main"));
    static KeyMapping MAP_KEY, SETTINGS_KEY, SPEED_KEY;

    @Override
    public void onInitializeClient() {
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STARTED.register(mc -> { VoxyFog.init(); MapKey.claim(mc, MAP_KEY); });
        dev.mcweather.station.WeatherStationBlock.openScreen = pos -> {
            var mc = net.minecraft.client.Minecraft.getInstance();
            mc.execute(() -> mc.setScreen(new StationScreen(pos)));
        };
        MAP_KEY = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("key.arwenweather.map", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M, CATEGORY));
        SETTINGS_KEY = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("key.arwenweather.settings", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, CATEGORY));
        SPEED_KEY = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("key.arwenweather.speed_overlay", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F7, CATEGORY));
        CloudSettings.load();
        for (var b : dev.mcweather.wind.CrackedGlass.all())
            net.fabricmc.fabric.api.client.rendering.v1.BlockRenderLayerMap.putBlock(b,
                    b instanceof net.minecraft.world.level.block.BeaconBeamBlock
                            ? net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT
                            : net.minecraft.client.renderer.chunk.ChunkSectionLayer.CUTOUT);
        StrikeLog.init();
        dev.mcweather.ArwenWeather.presetEnv(CloudSettings.envMap());
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("arwenweather", "speed"), SpeedOverlay::render);
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("arwenweather", "body"), BodyHud::render);
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("arwenweather", "flash"), ClientLightning::renderFlash);
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("arwenweather", "debug_colours"), DebugColours::renderHud);
        DebugCommand.register();
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            FloodLook.tick(mc);
            FloodSounds.tick(mc);
            var srv = mc.getSingleplayerServer();
            if (srv != null && mc.isPaused() && PAUSED.compareAndSet(false, true))
                srv.execute(() -> { try { dev.mcweather.ArwenWeather.pausedTick(srv); } finally { PAUSED.set(false); } });
            ClientWeather.tick(mc);
            RainDrops.tick(mc);
            ClientLightning.tick(mc);
            Indoor.tick(mc);
            WindSounds.tick(mc);
            ClientWind.tick(mc);
            MaxWind.tick(mc);
            MapHistory.tick();
            MapExporter.tick(mc);
            SoundingExporter.tick(mc);
            DevShots.tick(mc);
            BodyHud.tick(mc);
            HailStones.tick(mc);
            DebugColours.tick(mc);
            dev.mcweather.client.far.FarWeather.tick(mc);
            while (MAP_KEY.consumeClick()) {
                if (mc.screen == null) mc.setScreen(new WeatherMapScreen());
            }
            while (SPEED_KEY.consumeClick()) {
                CloudSettings.speedOverlay = !CloudSettings.speedOverlay;
                CloudSettings.save();
            }
            while (SETTINGS_KEY.consumeClick()) {
                if (mc.screen == null) mc.setScreen(new CloudSettingsScreen(null));
            }
        });
    }
}
