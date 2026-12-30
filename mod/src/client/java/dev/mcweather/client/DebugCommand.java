package dev.mcweather.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Client debug commands: /arwendebug colour LAYER|off (also "color"). Own root, so the server's /arwen stays as it
 * is.
 */
final class DebugCommand {
    private DebugCommand() {}

    static void register() {
        ClientCommandRegistrationCallback.EVENT.register((d, ctx) -> {
            for (String word : new String[]{"colour", "color"})
                d.register(literal("arwendebug").then(literal(word)
                        .executes(DebugCommand::list)
                        .then(literal("off").executes(c -> { DebugColours.set(null); c.getSource().sendFeedback(Component.literal("Debug colours off")); return 1; }))
                        .then(argument("layer", StringArgumentType.word())
                                .suggests((c, b) -> {
                                    for (var l : WeatherMapScreen.Layer.values()) b.suggest(l.name().toLowerCase(java.util.Locale.ROOT));
                                    return b.buildFuture();
                                })
                                .executes(DebugCommand::set))));
        });
    }

    private static int set(CommandContext<FabricClientCommandSource> c) {
        String s = StringArgumentType.getString(c, "layer");
        var l = DebugColours.find(s);
        if (l == null) { c.getSource().sendError(Component.literal("Unknown variable: " + s)); return 0; }
        DebugColours.set(l);
        c.getSource().sendFeedback(Component.literal("Ground coloured by " + l.title + " (/arwendebug colour off)"));
        return 1;
    }

    private static int list(CommandContext<FabricClientCommandSource> c) {
        StringBuilder b = new StringBuilder("Variables:");
        for (var l : WeatherMapScreen.Layer.values()) b.append(' ').append(l.name().toLowerCase(java.util.Locale.ROOT));
        c.getSource().sendFeedback(Component.literal(b.toString()));
        return 1;
    }
}
