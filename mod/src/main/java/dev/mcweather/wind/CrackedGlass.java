package dev.mcweather.wind;

import dev.mcweather.ArwenWeather;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;

/** Cracked (not yet broken) glass: wind loads of 70-100 % of a pane's strength and single hail hits crack it. */
public final class CrackedGlass {
    private CrackedGlass() {}

    /** vanilla -> cracked and cracked -> vanilla. */
    private static final Map<Block, Block> CRACKED = new IdentityHashMap<>(), CLEAN = new IdentityHashMap<>();

    public static final class Glass extends TransparentBlock { public Glass(Properties p) { super(p); } }
    public static final class Pane extends IronBarsBlock { public Pane(Properties p) { super(p); } }

    private static Block reg(String name, Function<BlockBehaviour.Properties, Block> f, Block like) {
        Block b = Blocks.register(ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(ArwenWeather.MOD_ID, name)), f,
                BlockBehaviour.Properties.ofFullCopy(like).noLootTable());
        CRACKED.put(like, b);
        CLEAN.put(b, like);
        return b;
    }

    public static void init() {
        reg("cracked_glass", Glass::new, Blocks.GLASS);
        reg("cracked_glass_pane", Pane::new, Blocks.GLASS_PANE);
        for (DyeColor c : DyeColor.values()) {
            String n = c.getSerializedName();
            Block g = byName(n + "_stained_glass"), p = byName(n + "_stained_glass_pane");
            reg("cracked_" + n + "_stained_glass", pr -> new StainedGlassBlock(c, pr), g);
            reg("cracked_" + n + "_stained_glass_pane", pr -> new StainedGlassPaneBlock(c, pr), p);
        }
    }

    private static Block byName(String n) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(n));
    }

    public static Iterable<Block> all() { return CLEAN.keySet(); }
    public static boolean isCracked(BlockState s) { return CLEAN.containsKey(s.getBlock()); }
    public static boolean crackable(BlockState s) { return CRACKED.containsKey(s.getBlock()); }
    /** Same glass, cracked or not (for face culling between the two). */
    public static boolean same(Block a, Block b) {
        return a == b || CRACKED.get(a) == b || CLEAN.get(a) == b;
    }

    public static boolean crack(ServerLevel l, BlockPos q) { return crack(l, q, true); }
    public static boolean crack(ServerLevel l, BlockPos q, boolean sound) {
        BlockState s = l.getBlockState(q);
        Block to = CRACKED.get(s.getBlock());
        if (to == null) return false;
        BlockState n = to.defaultBlockState();
        for (Property<?> p : s.getProperties()) n = copy(s, n, p);
        n = Block.updateFromNeighbourShapes(n, l, q);
        l.setBlock(q, n, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        if (sound) l.playSound(null, q, SoundEvents.GLASS_HIT, SoundSource.BLOCKS, 1.0f, 0.6f + l.random.nextFloat() * 0.3f);
        return true;
    }

    private static <T extends Comparable<T>> BlockState copy(BlockState from, BlockState to, Property<T> p) {
        return to.hasProperty(p) ? to.setValue(p, from.getValue(p)) : to;
    }
}
