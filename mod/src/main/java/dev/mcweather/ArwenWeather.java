package dev.mcweather;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.mcweather.link.Frames;
import dev.mcweather.link.SidecarLink;
import dev.mcweather.link.WeatherState;
import dev.mcweather.link.WorldScale;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcweather.station.StationLog;
import dev.mcweather.station.WeatherStationBlock;
import dev.mcweather.wind.Wind;
import dev.mcweather.wind.WindDamage;
import dev.mcweather.wind.WindHistory;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;

import java.util.LinkedHashMap;
import java.util.Map;

public class ArwenWeather implements ModInitializer {
    public static final String MOD_ID = "arwenweather";
    public static final Logger LOG = LoggerFactory.getLogger(MOD_ID);
    public static final String VERSION = "1.0.1";
    public static final int PORT = Integer.getInteger("arwen.port", 25599);

    public static final Block WEATHER_STATION = Blocks.register(
            ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(MOD_ID, "weather_station")),
            WeatherStationBlock::new,
            BlockBehaviour.Properties.of().mapColor(MapColor.SNOW).strength(1.5F).sound(SoundType.WOOD).noOcclusion());
    public static final Item WEATHER_STATION_ITEM = Items.registerBlock(WEATHER_STATION);
    /** Hail stones on the ground (no item: it only comes from the sky). */
    public static final Block HAIL_LAYER = Blocks.register(
            ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(MOD_ID, "hail_layer")),
            dev.mcweather.hail.HailLayerBlock::new,
            BlockBehaviour.Properties.of().mapColor(MapColor.SNOW).replaceable().forceSolidOff().randomTicks().strength(0.1F)
                    .sound(SoundType.GRAVEL).friction(0.9F)
                    .isViewBlocking((st, g, p) -> st.getValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS) >= 8)
                    .pushReaction(net.minecraft.world.level.material.PushReaction.DESTROY));

    /** Snow and hail lying on slabs and on each other (no items). */
    public static final Block SNOW_SUNKEN = Blocks.register(
            ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(MOD_ID, "snow_sunken")),
            dev.mcweather.hail.SunkenLayerBlock::new,
            BlockBehaviour.Properties.of().mapColor(MapColor.SNOW).replaceable().forceSolidOff().randomTicks().strength(0.1F)
                    .sound(SoundType.SNOW).noLootTable().noOcclusion().isViewBlocking((st, g, p) -> false)
                    .pushReaction(net.minecraft.world.level.material.PushReaction.DESTROY));
    public static final Block HAIL_SUNKEN = Blocks.register(
            ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(MOD_ID, "hail_sunken")),
            dev.mcweather.hail.SunkenLayerBlock::new,
            BlockBehaviour.Properties.of().mapColor(MapColor.SNOW).replaceable().forceSolidOff().randomTicks().strength(0.1F).friction(0.9F)
                    .sound(SoundType.GRAVEL).noLootTable().noOcclusion().isViewBlocking((st, g, p) -> false)
                    .pushReaction(net.minecraft.world.level.material.PushReaction.DESTROY));

    private static volatile SidecarLink link;
    private static MinecraftServer server;
    private static int tick;

    @Override
    public void onInitialize() {
        dev.mcweather.link.FloodMap.init();
        dev.mcweather.wind.CrackedGlass.init();
        WindDamage.init();
        dev.mcweather.hail.HailDamage.init();
        dev.mcweather.body.BodyHeat.init();
        dev.mcweather.strike.Strikes.init();
        // world type "ArWen": only offered with Terrain Diffusion, whose generator it uses
        var fl = net.fabricmc.loader.api.FabricLoader.getInstance();
        if (fl.isModLoaded("terrain-diffusion-mc")) fl.getModContainer("arwenweather").ifPresent(m -> net.fabricmc.fabric.api.resource.ResourceManagerHelper.registerBuiltinResourcePack(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("arwenweather", "arwen_world"), m, Component.literal("World type ArWen"),
                net.fabricmc.fabric.api.resource.ResourcePackActivationType.ALWAYS_ENABLED));
        ServerLifecycleEvents.SERVER_STARTING.register(dev.mcweather.synop.Continent::starting);
        ServerLifecycleEvents.SERVER_STARTED.register(s -> {
            server = s;
            StationLog.load(s);
            WorldScale.detect(s.overworld());
            WindHistory.load(s);
            dev.mcweather.body.Hearth.forget(); dev.mcweather.body.BodyHeat.forget(); dev.mcweather.link.Hail.override(0, 0, 0);
            dev.mcweather.link.WorldWeather.resettle();                 // the last world's chunks and drift shapes, at the same places
            DomainPin.load(s);
            dev.mcweather.link.SnowMap.load(s);
            dev.mcweather.link.FloodMap.load(s);
            dev.mcweather.river.Rivers.load(s);
            dev.mcweather.link.HailMap.load(s);
            dev.mcweather.strike.FarStrikes.load(s);
            dev.mcweather.micro.Micro.reset();
            link = new SidecarLink(s, System.getProperty("arwen.host", "127.0.0.1"), PORT);
            link.start();
        });
        ItemGroupEvents.modifyEntriesEvent(CreativeModeTabs.FUNCTIONAL_BLOCKS).register(e -> e.accept(WEATHER_STATION_ITEM));
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
            StationLog.save(s);
            WindHistory.save(s);
            dev.mcweather.link.SnowMap.save(s);
            dev.mcweather.link.HailMap.save(s);
            dev.mcweather.strike.FarStrikes.save(s);
            dev.mcweather.link.FloodMap.stop();
            dev.mcweather.link.FloodMap.save(s);
            dev.mcweather.river.Rivers.stop();
            dev.mcweather.river.Rivers.save(s);
            SidecarLink l = link;
            link = null;
            if (l != null) l.stop();
            // Leave the save at vanilla speed if the mod or sidecar is removed later.
            releaseClock(s);
            WeatherState.latest = null;
            WeatherState.terrain = null; WeatherState.synoptic = WeatherState.world = null;
            dev.mcweather.micro.Micro.reset();
            WeatherState.status = "not connected";
            server = null;
        });
        ServerTickEvents.END_SERVER_TICK.register(ArwenWeather::onTick);
        ServerTickEvents.END_SERVER_TICK.register(dev.mcweather.micro.Micro::tick);
        CommandRegistrationCallback.EVENT.register((d, ctx, env) -> d.register(Commands.literal("arwen")
                .then(dev.mcweather.body.BodyHeat.command())
                .then(Commands.literal("snow").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.argument("cm", IntegerArgumentType.integer(0, 400))
                        .executes(c -> snow(c, 64, 0, 0, 0))
                        .then(Commands.argument("radius", IntegerArgumentType.integer(8, 2048))
                        .executes(c -> snow(c, IntegerArgumentType.getInteger(c, "radius"), 0, 0, 0))
                        .then(Commands.argument("fresh", IntegerArgumentType.integer(0, 100))
                        .executes(c -> snow(c, IntegerArgumentType.getInteger(c, "radius"), IntegerArgumentType.getInteger(c, "fresh"), 0, 0))
                        .then(Commands.argument("drift", IntegerArgumentType.integer(0, 40))
                        .executes(c -> snow(c, IntegerArgumentType.getInteger(c, "radius"), IntegerArgumentType.getInteger(c, "fresh"), IntegerArgumentType.getInteger(c, "drift"), 0))
                        .then(Commands.argument("dir", IntegerArgumentType.integer(0, 359))
                        .executes(c -> snow(c, IntegerArgumentType.getInteger(c, "radius"), IntegerArgumentType.getInteger(c, "fresh"), IntegerArgumentType.getInteger(c, "drift"), IntegerArgumentType.getInteger(c, "dir")))))))))
                .then(Commands.literal("flood").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .executes(c -> { String m = dev.mcweather.link.FloodMap.status() + "\n" + dev.mcweather.river.Rivers.status(); c.getSource().sendSuccess(() -> Component.literal(m), false); return 1; })
                        .then(Commands.literal("rain").then(Commands.argument("mm", IntegerArgumentType.integer(1, 2000))
                                .executes(c -> floodRain(c, 600))
                                .then(Commands.argument("radius", IntegerArgumentType.integer(16, 20000))
                                .executes(c -> floodRain(c, IntegerArgumentType.getInteger(c, "radius"))))))
                        .then(Commands.literal("surge").then(Commands.argument("m3s", IntegerArgumentType.integer(1, 5000))
                                .executes(c -> surge(c, 120))
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(1, 3600)).executes(c -> surge(c, IntegerArgumentType.getInteger(c, "seconds"))))))
                        .then(Commands.literal("clear").executes(c -> { dev.mcweather.link.FloodMap.clear(); dev.mcweather.river.Rivers.clear(); c.getSource().sendSuccess(() -> Component.literal("flood water cleared (blocks drain over the next seconds)"), true); return 1; }))
                        .then(Commands.literal("strength").then(Commands.argument("x", com.mojang.brigadier.arguments.FloatArgumentType.floatArg(0, 10))
                                .executes(c -> { dev.mcweather.link.FloodMap.strength = com.mojang.brigadier.arguments.FloatArgumentType.getFloat(c, "x"); c.getSource().sendSuccess(() -> Component.literal("flood rain strength x" + dev.mcweather.link.FloodMap.strength), true); return 1; }))))
                .then(Commands.literal("hail").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .executes(c -> { String m = dev.mcweather.link.HailMap.status(); c.getSource().sendSuccess(() -> Component.literal(m), false); return 1; })
                        .then(Commands.literal("clear").executes(c -> { dev.mcweather.link.Hail.override(0, 0, 0); dev.mcweather.link.HailMap.clear(); c.getSource().sendSuccess(() -> Component.literal("hail stopped and the cover cleared (blocks melt over the next seconds)"), true); return 1; }))
                        .then(Commands.argument("mm", IntegerArgumentType.integer(1, 150))
                        .then(Commands.argument("rate", IntegerArgumentType.integer(1, 300))
                        .executes(c -> hail(c, 60))
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 3600))
                        .executes(c -> hail(c, IntegerArgumentType.getInteger(c, "seconds")))))))
                .then(Commands.literal("blow").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.argument("speed", IntegerArgumentType.integer(1, 40))
                        .then(Commands.argument("dir", IntegerArgumentType.integer(0, 359))
                        .then(Commands.argument("hours", IntegerArgumentType.integer(1, 48))
                        .executes(c -> blow(c, 128))
                        .then(Commands.argument("radius", IntegerArgumentType.integer(8, 2048))
                        .executes(c -> blow(c, IntegerArgumentType.getInteger(c, "radius"))))))))
                .then(Commands.literal("bubble").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .executes(c -> bubble(c, 3f, 10f, 1500f))
                        .then(Commands.argument("kelvin", com.mojang.brigadier.arguments.FloatArgumentType.floatArg(-10, 10))
                        .executes(c -> bubble(c, fa(c, "kelvin"), 10f, 1500f))
                        .then(Commands.argument("radius_km", com.mojang.brigadier.arguments.FloatArgumentType.floatArg(0.5f, 60))
                        .executes(c -> bubble(c, fa(c, "kelvin"), fa(c, "radius_km"), 1500f))
                        .then(Commands.argument("height_m", com.mojang.brigadier.arguments.FloatArgumentType.floatArg(100, 6000))
                        .executes(c -> bubble(c, fa(c, "kelvin"), fa(c, "radius_km"), fa(c, "height_m")))))))
                // other weather: a new large-scale situation and airmass; snow, floods, hail and wind damage stay
                .then(Commands.literal("restart").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> {
                    SidecarLink l = link;
                    if (l == null || !l.connected()) { c.getSource().sendFailure(Component.literal("the weather model is not connected")); return 0; }
                    l.send(Frames.CONFIG, Map.of("restart", true));
                    c.getSource().sendSuccess(() -> Component.literal("Starting new weather. It takes over in about half a minute; snow, floods and the time of day stay."), true);
                    return 1;
                }))
                // keep the model domains over one place (block coordinates; default here) instead of following the
                // player
                .then(Commands.literal("domain")
                        .executes(c -> { String m = DomainPin.on() ? DomainPin.text() + (outside(c.getSource()) ? ", and you are outside it: no weather here" : "") + ". To let it follow you again: /arwen domain follow" : DomainPin.text(); c.getSource().sendSuccess(() -> Component.literal(m), false); return 1; })
                        .then(Commands.literal("fixed").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                .executes(c -> pin(c, c.getSource().getPosition().x, c.getSource().getPosition().z))
                                .then(Commands.argument("x", IntegerArgumentType.integer(-30_000_000, 30_000_000))
                                .then(Commands.argument("z", IntegerArgumentType.integer(-30_000_000, 30_000_000))
                                .executes(c -> pin(c, IntegerArgumentType.getInteger(c, "x") + 0.5, IntegerArgumentType.getInteger(c, "z") + 0.5)))))
                        .then(Commands.literal("follow").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                .executes(ArwenWeather::unpin))
                        .then(Commands.literal("unfix").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                .executes(ArwenWeather::unpin)))
                .then(Commands.literal("micro").executes(c -> {
                    var pos = c.getSource().getPosition();
                    String m = c.getSource().getLevel().dimension() == net.minecraft.world.level.Level.OVERWORLD
                            ? dev.mcweather.micro.Micro.info(c.getSource().getLevel(), pos.x, pos.z) : "no weather here";
                    c.getSource().sendSuccess(() -> Component.literal(m), false);
                    return 1;
                }))
                .then(Commands.literal("status").executes(c -> {
                    var srv = c.getSource().getServer();
                    long t = srv.overworld().getDayTime();
                    long tod = Math.floorMod(t + 6000, 24000);   // 0 ticks = 06:00
                    String w = String.format(" | world %02d:%02d (day %d)", tod / 1000, tod % 1000 * 60 / 1000, (t + 6000) / 24000);
                    var snap = WeatherState.latest;
                    var pos = c.getSource().getPosition();
                    String f = "";
                    if (snap != null) {
                        var g = snap.at(pos.x, pos.z);
                        f = g == null ? " | outside domains" : Units.text(String.format(" | grid %d: t2 %.1f C, %s, rain %.2f, cover %.2f",
                                g.id(), g.sample("t2", pos.x, pos.z) - 273.15, windSummary(g, pos.x, pos.z),
                                g.sample("rain", pos.x, pos.z), g.sample("cover", pos.x, pos.z)));
                    }
                    String fin = f;
                    c.getSource().sendSuccess(() -> Component.literal(statusLine() + w + fin + (DomainPin.on() ? " | " + DomainPin.text() : "")), false);
                    return 1;
                }))
                .then(Commands.literal("bench").requires(ArwenWeather::mayControl).then(Commands.argument("n", IntegerArgumentType.integer(8, 1024))
                        .executes(c -> {
                            int n = IntegerArgumentType.getInteger(c, "n");
                            var src = c.getSource();
                            Thread t = new Thread(() -> src.sendSuccess(() -> Component.literal(
                                    dev.mcweather.link.TerrainBench.run(src.getServer().overworld(), n)), false), "arwen-bench");
                            t.setDaemon(true); t.start();
                            return 1;
                        })))
                .then(Commands.literal("tdbench").requires(ArwenWeather::mayControl).then(Commands.argument("km", IntegerArgumentType.integer(1, 400))
                        .executes(c -> {
                            int km = IntegerArgumentType.getInteger(c, "km");
                            var src = c.getSource();
                            if (!WorldScale.td) { src.sendFailure(Component.literal("not a Terrain Diffusion world")); return 0; }
                            Thread t = new Thread(() -> {
                                String msg;
                                try { msg = dev.mcweather.link.TdSampler.bench(src.getServer().overworld(), km); }
                                catch (Exception e) { msg = "tdbench failed: " + e; LOG.error("tdbench", e); }
                                LOG.info(msg);
                                String fm = msg;
                                src.sendSuccess(() -> Component.literal(fm), false);
                            }, "arwen-tdbench");
                            t.setDaemon(true); t.start();
                            return 1;
                        })))
                .then(Commands.literal("time").requires(ArwenWeather::mayControl).then(Commands.argument("time", StringArgumentType.greedyString())
                        .suggests((c, b) -> b.suggest("sunrise").suggest("noon").suggest("sunset").suggest("midnight").suggest("14:30").buildFuture())
                        .executes(c -> {
                            int min = parseTime(StringArgumentType.getString(c, "time"));
                            if (min < 0) { c.getSource().sendFailure(Component.literal("time is HH:MM, sunrise, noon, sunset or midnight")); return 0; }
                            return clock(c, null, min);
                        })))
                // the model's calendar: it sets how high and how long the sun stands. The weather is carried over
                .then(Commands.literal("date")
                        .executes(c -> { String t = WeatherState.modelTime; c.getSource().sendSuccess(() -> Component.literal(t.isEmpty() ? "the weather model is not running yet" : "model date " + t.replace('T', ' ')), false); return 1; })
                        .then(Commands.argument("date", StringArgumentType.greedyString()).requires(ArwenWeather::mayControl)
                        .suggests((c, b) -> b.suggest("now").suggest("spring").suggest("summer").suggest("autumn").suggest("winter").suggest("2026-07-15").suggest("2026-07-15 14:30").buildFuture())
                        .executes(c -> {
                            String[] v = StringArgumentType.getString(c, "date").trim().split("[ T]+", 2);
                            if (v[0].equals("now")) return clock(c, "now", -1);
                            String day = parseDate(v[0]); int min = v.length > 1 ? parseTime(v[1].trim()) : -1;
                            if (day == null || v.length > 1 && min < 0) {
                                c.getSource().sendFailure(Component.literal("date is YYYY-MM-DD or MM-DD (1900-2100), with HH:MM after it if you like; spring, summer, autumn, winter, or now for the real date and time"));
                                return 0;
                            }
                            return clock(c, day, min);
                        })))
                .then(Commands.literal("strike").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .executes(c -> strike(c.getSource(), 30))
                        .then(Commands.argument("kA", IntegerArgumentType.integer(-300, 300))
                        .executes(c -> strike(c.getSource(), IntegerArgumentType.getInteger(c, "kA")))))
                .then(Commands.literal("wind").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.argument("ms", IntegerArgumentType.integer(0, 80))
                        .executes(c -> wind(c.getSource(), IntegerArgumentType.getInteger(c, "ms"), 64))
                        .then(Commands.argument("radius", IntegerArgumentType.integer(16, 1024))
                                .executes(c -> wind(c.getSource(), IntegerArgumentType.getInteger(c, "ms"), IntegerArgumentType.getInteger(c, "radius"))))))
                .then(Commands.literal("mode").requires(ArwenWeather::mayControl).then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((c, b) -> b.suggest("realtime").suggest("day1h").buildFuture())
                        .executes(c -> {
                            String m = StringArgumentType.getString(c, "mode");
                            if (!m.equals("realtime") && !m.equals("day1h")) {
                                c.getSource().sendFailure(Component.literal("mode is realtime or day1h"));
                                return 0;
                            }
                            WeatherState.mode = m;
                            SidecarLink l = link;
                            if (l != null) l.send(Frames.CONFIG, Map.of("mode", m));
                            c.getSource().sendSuccess(() -> Component.literal("ArWen mode " + m
                                    + (m.equals("day1h") ? " (1 h = 1 day, 600/200 m)" : " (1:1, 300/100 m)")), true);
                            return 1;
                        })))));
        LOG.info("ArWen Weather loaded");
    }

    /** Minutes after midnight, or -1. */
    static int parseTime(String v) {
        switch (v) {
            case "sunrise": return 6 * 60;
            case "noon": return 12 * 60;
            case "sunset": return 18 * 60;
            case "midnight": return 0;
            default:
        }
        try {
            String[] p = v.split(":", -1); int h = Integer.parseInt(p[0]), m = p.length > 1 ? Integer.parseInt(p[1]) : 0;
            return p.length > 2 || h < 0 || h > 23 || m < 0 || m > 59 ? -1 : h * 60 + m;
        } catch (NumberFormatException e) { return -1; }
    }

    /** YYYY-MM-DD from that, MM-DD or a season's first day (the year stays the model's), or null. */
    static String parseDate(String v) {
        String md = switch (v) { case "spring" -> "03-20"; case "summer" -> "06-21"; case "autumn" -> "09-22"; case "winter" -> "12-21"; default -> v; };
        try {
            java.time.LocalDate d = java.time.LocalDate.parse(md.length() == 5 ? modelDate().getYear() + "-" + md : md);
            return d.getYear() < 1900 || d.getYear() > 2100 ? null : d.toString();
        } catch (java.time.DateTimeException e) { return null; }
    }

    /** The model's date; the real one while it has not said yet. */
    public static java.time.LocalDate modelDate() {
        try { return java.time.LocalDate.parse(WeatherState.modelTime.substring(0, 10)); } catch (RuntimeException e) { return java.time.LocalDate.now(); }
    }

    /** The host of a single-player world, also without cheats, and operators; not the guests of a world open to LAN. */
    private static boolean mayControl(net.minecraft.commands.CommandSourceStack s) {
        var p = s.getPlayer();
        return p != null && s.getServer().isSingleplayerOwner(p.nameAndId()) || Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(s);
    }

    private static int clock(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, String date, int min) {
        if (!setClock(date, min)) { c.getSource().sendFailure(Component.literal("the weather model is not connected")); return 0; }
        String m = "now".equals(date) ? "the real date and time" : (date == null ? "" : date) + (min < 0 ? "" : String.format("%s%02d:%02d", date == null ? "" : " ", min / 60, min % 60));
        c.getSource().sendSuccess(() -> Component.literal("ArWen clock: " + m + " (the model restarts at that moment; highs, lows and fronts move on by the same time)"), true);
        return 1;
    }

    /** A model is connected and this is its world. */
    public static boolean setClockable() { SidecarLink l = link; return l != null && server != null && l.connected(); }

    /** False without a model. */
    public static boolean setClock(String date, int min) {
        SidecarLink l = link; MinecraftServer s = server;
        if (l == null || s == null || !l.connected()) return false;
        Map<String, Object> m = new LinkedHashMap<>();
        if (date != null) m.put("date", date);
        if (min >= 0) {
            long tod = Math.floorMod(Math.round(min * 1000.0 / 60.0) - 6000L, 24000L);
            m.put("time_ticks", tod);
            s.execute(() -> {
                ServerLevel ow = s.overworld(); long now = ow.getDayTime(), t = now - Math.floorMod(now, 24000L) + tod;
                ow.setDayTime(t); clockAcc = t; holdUntil = System.currentTimeMillis() + 180_000L;
            });
        } else if ("now".equals(date)) s.execute(() -> holdUntil = 0);
        l.send(Frames.CONFIG, m);
        LOG.info("ArWen clock request {}", m);
        return true;
    }

    private static final java.util.concurrent.atomic.AtomicInteger PROBE_ID = new java.util.concurrent.atomic.AtomicInteger();

    /** Ask the running model for the vertical profile at block (x, z). The answer lands in WeatherState.probe. */
    public static boolean probe(double x, double z) {
        SidecarLink l = link;
        if (l == null || !l.connected()) return false;
        int id = PROBE_ID.incrementAndGet();
        WeatherState.probeWanted = id;
        WeatherState.probe = WeatherState.Probe.note(id, x, z, "asking the model...");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("x", x * WorldScale.h); m.put("z", z * WorldScale.h);
        l.send(Frames.PROBE, m);
        return true;
    }

    /** The map's Reset button on the precipitation sum: the sidecar keeps that sum, for this layer only. */
    public static boolean resetPrecip() {
        SidecarLink l = link;
        if (l == null || !l.connected()) return false;
        l.send(Frames.CONFIG, Map.of("precip_reset", true));
        return true;
    }

    public static String statusLine() {
        String a = Double.isNaN(WeatherState.achieved) ? "-" : String.format("%.1fx", WeatherState.achieved);
        return "ArWen: " + WeatherState.status + " | mode " + WeatherState.mode + " | speed " + a
                + " | model time " + WeatherState.modelTime;
    }

    /** Environment boosts (Environment tab of the settings); sent with HELLO and when applied. */
    private static volatile Map<String, Object> env = Map.of();

    private static int strike(net.minecraft.commands.CommandSourceStack src, int kA) {
        var p = src.getPosition(); double x = p.x, z = p.z;
        if (src.getEntity() instanceof net.minecraft.world.entity.LivingEntity e) {
            var h = e.pick(200, 1f, false);
            if (h.getType() != net.minecraft.world.phys.HitResult.Type.MISS) { x = h.getLocation().x - 0.01 * h.getLocation().subtract(e.getEyePosition()).normalize().x; z = h.getLocation().z - 0.01 * h.getLocation().subtract(e.getEyePosition()).normalize().z; }
        }
        var g = WeatherState.latest == null ? null : WeatherState.latest.at(x, z); float r = g == null ? 0 : g.sample("rain", x, z);
        String did = dev.mcweather.strike.Strikes.strike(src.getLevel(), (int) Math.floor(x), (int) Math.floor(z), Float.isFinite(r) ? r : 0, kA, true);
        src.sendSuccess(() -> Component.literal("Lightning strike, " + kA + " kA: " + did), true);
        return 1;
    }

    private static int wind(net.minecraft.commands.CommandSourceStack src, int ms, int radius) {
        var p = src.getPosition();
        float[] w = dev.mcweather.wind.WindField.at(WeatherState.latest, p.x, p.z);
        WindHistory.mark(p.x, p.z, radius, ms, w == null ? 1 : w[0], w == null ? 0 : w[1]);
        dev.mcweather.wind.WindDamage.forget(src.getLevel(), p.x, p.z, radius);
        src.sendSuccess(() -> Component.literal("Wind history: " + ms + " m/s within " + radius + " blocks"), true);
        return 1;
    }

    private static int blow(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, int radius) {
        var src = c.getSource();
        int v = IntegerArgumentType.getInteger(c, "speed"), dir = IntegerArgumentType.getInteger(c, "dir"), h = IntegerArgumentType.getInteger(c, "hours");
        var p = src.getPosition();
        double a = Math.toRadians(dir);
        int n = dev.mcweather.link.SnowMap.blowAt(p.x, p.z, radius, v, Math.cos(a), Math.sin(a), h);
        dev.mcweather.link.WorldWeather.resettle();
        src.sendSuccess(() -> Component.literal("Snow map: " + v + " m/s to " + dir + " deg for " + h + " h over " + n + " cells"), true);
        return 1;
    }

    private static int snow(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, int radius, int fresh, int drift, int dir) {
        var src = c.getSource();
        int cm = IntegerArgumentType.getInteger(c, "cm");
        var p = src.getPosition();
        double a = Math.toRadians(dir);
        dev.mcweather.link.SnowMap.mark(p.x, p.z, radius, cm, cm * fresh / 100f, (float) (drift * Math.cos(a)), (float) (drift * Math.sin(a)), -8f);
        dev.mcweather.link.WorldWeather.resettle();
        src.sendSuccess(() -> Component.literal("Snow map: " + cm + " cm (" + fresh + " % fresh, drift " + drift + " m/s to " + dir
                + " deg) within " + radius + " blocks"), true);
        return 1;
    }

    public static Map<String, Object> env() { return env; }
    /** The settings as the model gets them: a world of type ArWen has its own latitude. */
    private static Map<String, Object> worldEnv() {
        if (dev.mcweather.synop.Continent.land == null) return env;
        Map<String, Object> m = new LinkedHashMap<>(env); m.put("lat", dev.mcweather.synop.Continent.latitude(45)); return m;
    }
    public static void presetEnv(Map<String, Object> e) { env = Map.copyOf(e); }

    /** New boosts: the model starts its weather afresh with them. */
    public static void applyEnv(Map<String, Object> e) {
        env = Map.copyOf(e);
        SidecarLink l = link;
        if (l != null && l.connected()) l.send(Frames.CONFIG, Map.of("env", worldEnv()));
        LOG.info("ArWen environment {}", env);
    }

    /** Called from the link thread right after connecting. */
    public static void onConnected(SidecarLink l) {
        MinecraftServer s = server;
        if (s == null) return;
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("mode", WeatherState.mode);
        hello.put("seed", s.overworld().getSeed());
        hello.put("sea_level", s.overworld().getChunkSource().getGenerator().getSeaLevel());
        hello.put("version", VERSION);
        hello.put("caps", java.util.List.of("cvol", "world", "lowland", "past"));
        hello.put("continent", dev.mcweather.synop.Continent.weatherTag());   // the terrain is the synoptic world's land
        hello.put("h", WorldScale.h);
        hello.put("k", WorldScale.k);
        hello.put("terrain", WorldScale.td ? "terrain_diffusion" : "minecraft");
        hello.put("time_ticks", Math.floorMod(s.overworld().getDayTime(), 24000L));   // model starts at the world's time of day
        hello.put("env", worldEnv());
        java.nio.file.Path wp = s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).toAbsolutePath().normalize().getFileName();
        hello.put("world", wp == null ? "" : wp.toString());           // the sidecar keeps each world's weather apart
        l.send(Frames.HELLO, hello);
        sendPlayer(s, l);
    }

    private static int pin(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, double x, double z) {
        if (c.getSource().getLevel().dimension() != Level.OVERWORLD) {
            c.getSource().sendFailure(Component.literal("only the overworld has a weather domain")); return 0;
        }
        DomainPin.set(c.getSource().getServer(), x, z);
        SidecarLink l = link;
        if (l != null && l.connected()) sendPlayer(c.getSource().getServer(), l);
        String m = DomainPin.text() + ". It stays there until /arwen domain follow; outside it there is no weather";
        c.getSource().sendSuccess(() -> Component.literal(m), true);
        LOG.info(m);
        return 1;
    }

    private static int unpin(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c) {
        DomainPin.clear(c.getSource().getServer());
        SidecarLink l = link;
        boolean on = l != null && l.connected();
        if (on) sendPlayer(c.getSource().getServer(), l);
        String m = "the weather domain follows you again" + (on && outside(c.getSource()) ? ". You are outside it: it is built anew around you now" : "");
        c.getSource().sendSuccess(() -> Component.literal(m), true);
        return 1;
    }

    private static boolean outside(net.minecraft.commands.CommandSourceStack s) {
        var w = dev.mcweather.link.WeatherState.latest;
        return w != null && s.getLevel().dimension() == Level.OVERWORLD && w.at(s.getPosition().x, s.getPosition().z) == null;
    }

    private static void sendPlayer(MinecraftServer s, SidecarLink l) {
        double[] pin = DomainPin.at();
        if (pin != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("x", pin[0] * WorldScale.h); m.put("y", 0.0); m.put("z", pin[1] * WorldScale.h); m.put("dim", "overworld");
            for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                if (p.level().dimension() != Level.OVERWORLD) continue;
                m.put("rx", p.getX() * WorldScale.h); m.put("rz", p.getZ() * WorldScale.h);
                break;
            }
            l.send(Frames.PLAYER, m);
            return;
        }
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            if (p.level().dimension() != Level.OVERWORLD) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("x", p.getX() * WorldScale.h); m.put("y", p.getY()); m.put("z", p.getZ() * WorldScale.h); m.put("dim", "overworld");
            l.send(Frames.PLAYER, m);
            return;
        }
        if (Boolean.getBoolean("arwen.fakePlayer")) {
            var pos = s.overworld().getRespawnData().pos();
            double walk = Double.parseDouble(System.getProperty("arwen.fakeWalk", "0")) * tick / 20.0;  // m east
            l.send(Frames.PLAYER, Map.of("x", (pos.getX() + 0.5) * WorldScale.h + walk, "y", (double) pos.getY(), "z", (pos.getZ() + 0.5) * WorldScale.h, "dim", "overworld"));
        }
    }

    private static int hail(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, int seconds) {
        int mm = IntegerArgumentType.getInteger(c, "mm"), rate = IntegerArgumentType.getInteger(c, "rate");
        dev.mcweather.link.Hail.override(mm, rate, seconds);
        c.getSource().sendSuccess(() -> Component.literal(seconds <= 0 ? "test hail stopped"
                : "hail up to " + mm + " mm at " + rate + " mm/h for " + seconds + " s everywhere"), true);
        return 1;
    }

    private static int surge(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, int seconds) {
        int q = IntegerArgumentType.getInteger(c, "m3s"); var p = c.getSource().getPosition(); int[] at = dev.mcweather.river.Rivers.pour(p.x, p.z, q, seconds);
        c.getSource().sendSuccess(() -> Component.literal(at == null ? "no valley known here yet" : q + " m3/s for " + seconds + " s, coming down from x " + at[0] + ", z " + at[1]), true);
        return at == null ? 0 : 1;
    }

    private static int floodRain(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, int radius) {
        int mm = IntegerArgumentType.getInteger(c, "mm");
        var p = c.getSource().getPosition();
        int n = dev.mcweather.link.FloodMap.inject(p.x, p.z, radius, mm);
        dev.mcweather.river.Rivers.inject(p.x, p.z, radius, mm);
        c.getSource().sendSuccess(() -> Component.literal("added " + mm + " mm of water to " + n + " flood cells (" + dev.mcweather.link.FloodMap.cellSize() + " blocks each)"), true);
        return n > 0 ? 1 : 0;
    }

    /**
     * Single player on the pause screen: the server does not tick, but the model runs on. The world clock follows it
     * and the stations keep recording, so the record has no gap and the clock does not jump on return.
     */
    public static void pausedTick(MinecraftServer s) {
        SidecarLink l = link;
        if (!s.isPaused() || l == null || !l.connected()) return;
        var t = l.pendingTime;
        if (t != null) { l.pendingTime = null; applyTime(s, t); }
        ServerLevel ow = s.overworld();
        if (clockOn && ow.getGameRules().get(GameRules.ADVANCE_TIME)) {
            if (Math.abs(ow.getDayTime() - (long) Math.floor(clockAcc)) > 2) clockAcc = ow.getDayTime();
            else clockAcc += clockRate;
            long next = (long) Math.floor(clockAcc);
            if (next != ow.getDayTime()) ow.setDayTime(next);
        }
        dev.mcweather.micro.Micro.tick(s);
        StationLog.tick(s);
    }

    private static void onTick(MinecraftServer s) {
        SidecarLink l = link;
        dev.mcweather.link.WorldWeather.tick(s, l != null && l.connected());
        StationLog.tick(s);
        dev.mcweather.strike.FarStrikes.tick(s);
        Wind.tick(s);
        dev.mcweather.body.BodyHeat.tick(s);
        dev.mcweather.hail.HailDamage.tick(s);
        dev.mcweather.link.FloodMap.tick(s);
        if (l == null || !l.connected()) { releaseClock(s); return; }
        if (++tick % 20 == 0) sendPlayer(s, l);
        var t = l.pendingTime;
        if (t != null) {
            l.pendingTime = null;
            applyTime(s, t);
        }
        if (clockOn) {
            // Vanilla has just added 1; put the day time back on the model's pace (1.21.11 has no clock rate).
            ServerLevel ow = s.overworld();
            if (!ow.getGameRules().get(GameRules.ADVANCE_TIME)) return;
            long expect = (long) Math.floor(clockAcc) + 1;
            if (Math.abs(ow.getDayTime() - expect) > 2) {
                clockAcc = ow.getDayTime();
                if (System.currentTimeMillis() > holdUntil) requestTime(ow.getDayTime(), ow.getDayTime() - expect);
            }
            else clockAcc += clockRate;
            long next = (long) Math.floor(clockAcc);
            if (next != ow.getDayTime()) ow.setDayTime(next);
        }
    }

    private static float fa(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c, String n) {
        return com.mojang.brigadier.arguments.FloatArgumentType.getFloat(c, n);
    }

    /**
     * /arwen bubble [K] [radius km] [height m]: a warm bubble in the model where the command runs (centre that high
     * above the ground, as deep as it is high, so it sits on the ground). Defaults 3 K, 10 km, 1500 m.
     */
    private static int bubble(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> c,
                              float dk, float rkm, float h) {
        SidecarLink l = link;
        if (l == null) { c.getSource().sendFailure(Component.literal("the weather model is not connected")); return 0; }
        var p = c.getSource().getPosition();
        l.send(Frames.CONFIG, Map.of("bubble", Map.of("x", p.x * WorldScale.h, "z", p.z * WorldScale.h,
                "dk", (double) dk, "r", rkm * 1000.0, "h", (double) h)));
        String m = "warm bubble %+.1f K, radius %.1f km, centre %.0f m up, here (the model adds it within a step)".formatted(dk, rkm, h);
        c.getSource().sendSuccess(() -> Component.literal(m), true);
        LOG.info(m);
        return 1;
    }

    private static volatile long holdUntil;

    /** Tell the model the world's new time of day; the world keeps it until the model has caught up. */
    private static void requestTime(long dayTime, long ahead) {
        holdUntil = System.currentTimeMillis() + 180_000L;
        if (ahead > 0) StationLog.slept(dayTime - ahead, dayTime);
        SidecarLink l = link;
        if (l != null) l.send(Frames.CONFIG, Map.of("time_ticks", Math.floorMod(dayTime, 24000L), "ahead", ahead));   // ahead: ticks gone by, so a night slept is the next morning
        LOG.info("ArWen time request: tick {}, {} ticks on", Math.floorMod(dayTime, 24000L), ahead);
    }

    private static boolean clockOn;
    private static double clockAcc, clockRate = 1.0;

    private static void releaseClock(MinecraftServer s) { clockOn = false; }

    private static void applyTime(MinecraftServer s, com.google.gson.JsonObject t) {
        ServerLevel ow = s.overworld();
        if (!ow.getGameRules().get(GameRules.ADVANCE_TIME)) return;
        if (!clockOn) { clockOn = true; clockAcc = ow.getDayTime(); }
        long ticks = t.get("ticks").getAsLong(), day = t.get("day").getAsLong();
        // keep the world's own day count; only the time of day follows the model (nearest matching tick)
        long now0 = ow.getDayTime(), dt0 = Math.floorMod(ticks - now0, 24000L);
        long target = dt0 > 12000L ? now0 + dt0 - 24000L : now0 + dt0;
        double speed = t.get("speed").getAsDouble();
        double ach = t.has("achieved") && !t.get("achieved").isJsonNull() ? t.get("achieved").getAsDouble() : speed;
        clockRate = Math.min(ach, speed) / 72.0;
        long diff = Math.abs(Math.floorMod(ow.getDayTime(), 24000L) - Math.floorMod(target, 24000L));
        diff = Math.min(diff, 24000L - diff);
        if (System.currentTimeMillis() < holdUntil) {
            if (diff <= 20) holdUntil = 0;
            return;
        }
        if (Math.abs(ow.getDayTime() - target) > 20) { ow.setDayTime(target); clockAcc = target; }
    }

    /**
     * Mean wind over ~1 km around (x, z) plus the strongest cell as gust; a single 200 m cell swings with every eddy.
     */
    static String windSummary(dev.mcweather.link.WeatherState.Grid g, double x, double z) {
        double rad = 1000.0 / dev.mcweather.link.WorldScale.h, su = 0, sw = 0, gust = 0; int n = 0;
        int k = Math.max(1, (int) Math.ceil(rad / g.dx()));
        for (int a = -k; a <= k; a++) for (int b = -k; b <= k; b++) {
            double xx = x + a * g.dx(), zz = z + b * g.dx();
            if (a * a + b * b > k * k || !g.contains(xx, zz)) continue;
            float u = g.sample("wx", xx, zz), w = g.sample("wz", xx, zz);
            if (Float.isNaN(u) || Float.isNaN(w)) continue;
            su += u; sw += w; gust = Math.max(gust, Math.hypot(u, w)); n++;
        }
        if (n == 0) return "wind n/a";
        su /= n; sw /= n;
        String[] pts = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        double from = Math.toDegrees(Math.atan2(-su, sw));
        String dir = pts[(int) Math.floorMod(Math.round(from / 45.0), 8)];
        return String.format("wind %.1f m/s from %s (gusts %.1f, 1 km mean)", Math.hypot(su, sw), dir, gust);
    }
}
