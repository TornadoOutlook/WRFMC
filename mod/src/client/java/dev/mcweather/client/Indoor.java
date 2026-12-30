package dev.mcweather.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * How shut in the listener is, for the indoor sound variants. Rays fan out from the ear (sideways, slanted up,
 * straight up); a ray that meets a wall, a closed door, glass or a roof within REACH blocks counts as closed (leaves
 * count a little).
 */
public final class Indoor {
    private Indoor() {}

    /** 0 out in the open .. 1 in a closed room (smoothed). */
    public static float amount;
    /** Amplitudes 0..1: outdoor sound as it is (openings, panes), and its low end, which passes walls more easily. */
    public static float air = 1f, low = 1f;
    /**
     * Amplitudes 0..1 of drops hitting the roof as heard below: the crisp patter, and the dull thud in the structure.
     */
    public static float patter, thud;
    /** Roof right above the ear: distance in blocks (99 = none) and timbre: 0 wood, 1 stone, 2 glass/metal, 3 soft. */
    public static int roofDist = 99, roofKind;
    /** How much window glass is around the ear, near panes weighing more (0 none .. 1 a glass room / glass roof). */
    public static float glass;

    private static final int REACH = 20;
    private static final float[][] DIRS;
    static {
        java.util.List<float[]> d = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) d.add(dir(i * 30 + 15, 0));
        for (int i = 0; i < 8; i++) d.add(dir(i * 45, 35));
        for (int i = 0; i < 4; i++) d.add(dir(i * 90 + 45, 65));
        d.add(new float[]{0, 1, 0});
        DIRS = d.toArray(new float[0][]);
    }
    private static int scan;

    // The room around the camera
    /**
     * Bounds of the roofed air around the camera (world blocks) and how much they count, 0 in the open .. 1 (eased).
     */
    private static double x0, y0, z0, x1, y1, z1;
    public static float room;
    private static boolean inRoom;
    private static final int RX = 20, RY = 12, NX = 2 * RX + 1, NY = 2 * RY + 1, CELLS = 6000;
    /** Way out through the air of the house (hallways, doors), dB: high sounds and low ones; 400 when there is none. */
    private static float wayAir = 400, wayLow = 400;
    /** Direction of that way out from the ear (unit vector, 0 when none). */
    public static float outX, outZ;
    private static final float[] DA = new float[CELLS], DL = new float[CELLS];
    private static final int[] Q = new int[CELLS];
    private static final java.util.BitSet SEEN = new java.util.BitSet(NX * NY * NX);

    /** Bounds relative to the camera: {min xyz, weight, max xyz, 0}. */
    static float[] box(Vec3 c) {
        return new float[]{(float) (x0 - c.x), (float) (y0 - c.y), (float) (z0 - c.z), room, (float) (x1 - c.x), (float) (y1 - c.y), (float) (z1 - c.z), 0};
    }

    /**
     * Distance (blocks) from the camera within which there is no weather: to the farthest corner of the room, 0 in
     * the open.
     */
    public static float reach(Vec3 c) {
        if (room <= 0) return 0;
        double dx = Math.max(c.x - x0, x1 - c.x), dy = Math.max(c.y - y0, y1 - c.y), dz = Math.max(c.z - z0, z1 - c.z);
        return room * (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Air connected to the camera under a roof (through doors, not through windows). */
    private static boolean fill(ClientLevel lv, BlockPos.MutableBlockPos mp, int cx, int cy, int cz) {
        SEEN.clear(); wayAir = wayLow = 400; DA[0] = DL[0] = 3;
        int n = 0, a0 = 99, b0 = 99, c0 = 99, a1 = -99, b1 = -99, c1 = -99;
        int start = (RX * NY + RY) * NX + RX;
        if (cy >= lv.getHeight(Heightmap.Types.MOTION_BLOCKING, cx, cz)) return false;
        Q[n++] = start; SEEN.set(start);
        for (int i = 0; i < n; i++) {
            int q = Q[i], z = q % NX - RX, y = q / NX % NY - RY, x = q / NX / NY - RX;
            a0 = Math.min(a0, x); a1 = Math.max(a1, x); b0 = Math.min(b0, y); b1 = Math.max(b1, y); c0 = Math.min(c0, z); c1 = Math.max(c1, z);
            for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
                int ax = x + d.getStepX(), ay = y + d.getStepY(), az = z + d.getStepZ();
                if (Math.abs(ax) > RX || Math.abs(ay) > RY || Math.abs(az) > RX || n >= CELLS) continue;
                int k = ((ax + RX) * NY + ay + RY) * NX + az + RX;
                if (SEEN.get(k)) continue;
                SEEN.set(k);
                int wx = cx + ax, wy = cy + ay, wz = cz + az;
                if (!lv.hasChunk(wx >> 4, wz >> 4)) continue;
                BlockState s = lv.getBlockState(mp.set(wx, wy, wz));
                boolean door = s.is(BlockTags.DOORS);
                if (s.blocksMotion() && !door) continue;
                boolean shut = door && !s.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
                float da = DA[i] + 0.4f + (shut ? 8 : 0), dl = DL[i] + 0.2f + (shut ? 3 : 0);
                if (wy >= lv.getHeight(Heightmap.Types.MOTION_BLOCKING, wx, wz)) {
                    if (da < wayAir) { wayAir = da; wayLow = dl; float h = Math.max(1, (float) Math.hypot(ax, az)); outX = ax / h; outZ = az / h; }
                    continue;
                }
                DA[n] = da; DL[n] = dl;
                Q[n++] = k;
            }
        }
        x0 = cx + a0; x1 = cx + a1 + 1; y0 = cy + b0; y1 = cy + b1 + 1; z0 = cz + c0; z1 = cz + c1 + 1;
        return true;
    }

    private static float[] dir(double az, double el) {
        double a = Math.toRadians(az), e = Math.toRadians(el);
        return new float[]{(float) (Math.cos(e) * Math.cos(a)), (float) Math.sin(e), (float) (Math.cos(e) * Math.sin(a))};
    }

    static void tick(Minecraft mc) {
        if (mc.level == null || mc.gameRenderer == null) return;
        Vec3 cam = mc.gameRenderer.getMainCamera().position();
        boolean in = inRoom && cam.x > x0 - 0.5 && cam.x < x1 + 0.5 && cam.y > y0 - 0.5 && cam.y < y1 + 0.5 && cam.z > z0 - 0.5 && cam.z < z1 + 0.5;
        room = in ? Math.min(1f, room + 0.2f) : Math.max(0f, room - 0.2f);
        if (scan-- > 0) return;
        scan = 10;
        ClientLevel lv = mc.level;
        Vec3 c = mc.gameRenderer.getMainCamera().position();
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        float closed = 0;
        glassHit = 0;
        float shut = 0, eAir = 0, eLow = 0;
        for (float[] d : DIRS) {
            float r = ray(lv, mp, c, d), l = loss(lv, mp, c, d);
            closed += r;
            shut += l > 300 ? 1f : r;
            eAir += db(l); eLow += db(0.3f * l);
        }
        eAir /= DIRS.length; eLow /= DIRS.length;
        float enc = closed / DIRS.length;
        // a room reads ~0.85-1 (open door/window ~0.75); a forest clearing or a cliff foot stays below ~0.5
        float a = smooth((shut / DIRS.length - 0.5f) / 0.38f);
        // a forest floor or an overhang is roofed but open at the sides
        inRoom = enc > (inRoom ? 0.55f : 0.62f) && fill(lv, mp, (int) Math.floor(c.x), (int) Math.floor(c.y), (int) Math.floor(c.z));
        // roof straight above
        int bx = (int) Math.floor(c.x), by = (int) Math.floor(c.y), bz = (int) Math.floor(c.z);
        int top = lv.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
        int rd = 99, kind = 0;
        for (int y = by + 1; y < top && y < by + 64; y++) {
            BlockState s = lv.getBlockState(mp.set(bx, y, bz));
            if (s.isAir() || !(s.blocksMotion() || s.is(BlockTags.LEAVES))) continue;
            rd = y - by; kind = kindOf(s);
            if (s.getSoundType() == SoundType.GLASS && top <= y + 3) glassHit += 3f / (1f + rd / 4f);
            break;
        }
        roofs(lv, mp, bx, by, bz);
        roofDist = rd; roofKind = kind;
        amount += (a - amount) * 0.5f;
        if (inRoom) { eAir = Math.max(eAir, db(wayAir)); eLow = Math.max(eLow, db(wayLow)); }
        if (!inRoom || wayAir > 200) outX = outZ = 0;
        air += (1f - a + a * (float) Math.sqrt(eAir) - air) * 0.5f;
        low += (1f - a + a * (float) Math.sqrt(eLow) - low) * 0.5f;
        patter += (a * pat - patter) * 0.5f;
        thud += (a * thu - thud) * 0.5f;
        glass += (Math.min(1f, glassHit / 4f) - glass) * 0.5f;
        if (DevShots.ON && (++logN % 4) == 0)
            dev.mcweather.ArwenWeather.LOG.info("indoor amount={} air={} low={} patter={} thud={} roof={} kind={} enc={}", amount, air, low, patter, thud, rd, kind, enc);
    }
    private static int logN;
    private static float glassHit;

    private static float ray(ClientLevel lv, BlockPos.MutableBlockPos mp, Vec3 c, float[] d) {
        float soft = 0;
        for (float t = 0.5f; t <= REACH; t += 0.5f) {
            int x = (int) Math.floor(c.x + d[0] * t), y = (int) Math.floor(c.y + d[1] * t), z = (int) Math.floor(c.z + d[2] * t);
            if (!lv.hasChunk(x >> 4, z >> 4)) return 0;
            BlockState s = lv.getBlockState(mp.set(x, y, z));
            if (s.isAir()) continue;
            if (s.is(BlockTags.LEAVES)) { soft += 0.08f; if (soft >= 0.4f) return 0.4f; continue; }
            if (s.blocksMotion()) {
                if (s.getSoundType() == SoundType.GLASS && loss(lv, mp, c, d) < 60) glassHit += 1f / (1f + t / 4f);
                return 1f;
            }
        }
        return soft;
    }

    private static float db(float l) { return (float) Math.pow(10, -l / 10); }

    private static float cost(ClientLevel lv, BlockPos p, BlockState s) {
        if (s.isAir()) return 0;
        if (s.is(BlockTags.LEAVES)) return 1.5f;
        if (!s.getFluidState().isEmpty()) return 30;
        var sh = s.getCollisionShape(lv, p);
        if (sh.isEmpty()) return 0;
        SoundType t = s.getSoundType();
        if (t == SoundType.GLASS) return 16;
        if (s.is(BlockTags.DOORS)) return s.getValue(net.minecraft.world.level.block.DoorBlock.OPEN) ? 0 : 14;
        var b = sh.bounds();
        float m = (float) Math.min(b.getXsize(), Math.min(b.getYsize(), b.getZsize()));
        int k = kindOf(s);
        return Math.max(4, m * (k == 0 ? 20 : k == 3 ? 26 : 40));
    }

    /** Loss on a straight path from the ear to the open sky, dB; 400 when it does not get there. */
    private static float loss(ClientLevel lv, BlockPos.MutableBlockPos mp, Vec3 c, float[] d) {
        float l = 0; int ox = 0, oy = Integer.MIN_VALUE, oz = 0;
        for (float t = 0; t <= REACH; t += 0.5f) {
            int x = (int) Math.floor(c.x + d[0] * t), y = (int) Math.floor(c.y + d[1] * t), z = (int) Math.floor(c.z + d[2] * t);
            if (x == ox && y == oy && z == oz) continue;
            ox = x; oy = y; oz = z;
            if (!lv.hasChunk(x >> 4, z >> 4)) return l;
            if (y >= lv.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)) return l;
            if (t > 0) l += cost(lv, mp.set(x, y, z), lv.getBlockState(mp));
            if (l > 200) return 400;
        }
        return 400;
    }

    private static float pat, thu;
    /** Drops on the roof within 6 blocks: each column's share by distance and by what lies between it and the room. */
    private static void roofs(ClientLevel lv, BlockPos.MutableBlockPos mp, int bx, int by, int bz) {
        float p = 0, h = 0, n = 0;
        for (int dx = -6; dx <= 6; dx += 3)
            for (int dz = -6; dz <= 6; dz += 3) {
                int x = bx + dx, z = bz + dz, r2 = dx * dx + dz * dz;
                n += 1f / (1f + (r2 + 4) / 12f);
                if (!lv.hasChunk(x >> 4, z >> 4)) continue;
                int top = lv.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), first = 0;
                float l = 0; BlockState last = null;
                for (int y = by + 1; y < top && l < 120; y++) {
                    BlockState s = lv.getBlockState(mp.set(x, y, z));
                    float q = cost(lv, mp, s);
                    if (q <= 0) continue;
                    if (last == null) first = y - by;
                    l += q; last = s;
                }
                if (last == null || l >= 120) continue;
                float w = 1f / (1f + (r2 + first * first) / 12f);
                SoundType t = last.getSoundType();
                // drops sink into soil, snow, wool and leaves instead of knocking
                if (kindOf(last) == 3 || t == SoundType.GRASS || t == SoundType.GRAVEL || t == SoundType.SAND || t == SoundType.SNOW || t == SoundType.MUD) l += 12;
                p += w * db(l); h += w * db(0.5f * l);
            }
        pat = (float) Math.sqrt(Math.min(1f, p / n)); thu = (float) Math.sqrt(Math.min(1f, h / n));
    }

    private static int kindOf(BlockState s) {
        SoundType t = s.getSoundType();
        if (t == SoundType.WOOD || t == SoundType.NETHER_WOOD || t == SoundType.BAMBOO_WOOD || t == SoundType.CHERRY_WOOD) return 0;
        if (t == SoundType.GLASS || t == SoundType.METAL || t == SoundType.COPPER) return 2;
        if (t == SoundType.WOOL || s.is(BlockTags.LEAVES)) return 3;
        return 1;
    }

    private static float smooth(float x) { x = x < 0 ? 0 : x > 1 ? 1 : x; return x * x * (3 - 2 * x); }
}
