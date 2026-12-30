package dev.mcweather.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mcweather.ArwenWeather;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/**
 * Keeps M for the weather map. Another mod's shortcut that has the same default key moves to [ (world maps) or loses
 * its key, once per shortcut. Keys the player has chosen are left alone.
 */
final class MapKey {
    private MapKey() {}

    static void claim(Minecraft mc, KeyMapping map) {
        if (!map.isDefault()) return;
        boolean changed = false;
        for (KeyMapping other : mc.options.keyMappings) {
            if (other == map || !other.isDefault() || !other.same(map) || CloudSettings.movedKeys.contains(other.getName())) continue;
            InputConstants.Key key = InputConstants.UNKNOWN;
            if (other.getName().equals("gui.xaero_open_map")) {
                InputConstants.Key bracket = InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_LEFT_BRACKET);
                if (free(mc, bracket)) key = bracket;
            }
            other.setKey(key);
            CloudSettings.movedKeys.add(other.getName());
            changed = true;
            ArwenWeather.LOG.info("{} is the weather map; {} is now {}", map.saveString(), other.getName(), other.saveString());
            SystemToast.add(mc.getToastManager(), SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                    Component.translatable("arwenweather.map_key.title", map.getTranslatedKeyMessage()),
                    Component.translatable("arwenweather.map_key.moved", Component.translatable(other.getName()), other.getTranslatedKeyMessage()));
        }
        if (!changed) return;
        KeyMapping.resetMapping();
        mc.options.save();
        CloudSettings.save();
    }

    private static boolean free(Minecraft mc, InputConstants.Key key) {
        for (KeyMapping k : mc.options.keyMappings) if (k.saveString().equals(key.getName())) return false;
        return true;
    }
}
