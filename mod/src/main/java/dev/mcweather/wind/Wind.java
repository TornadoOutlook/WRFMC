package dev.mcweather.wind;

import net.minecraft.server.MinecraftServer;

public final class Wind {
    private Wind() {}

    /** Every server tick, with or without a running model: damage from past storms needs no model. */
    public static void tick(MinecraftServer s) {
        WindHistory.tick(s);
        WindDamage.tick(s);
        WindPush.tick(s);
    }
}
