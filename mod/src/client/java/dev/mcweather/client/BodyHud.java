package dev.mcweather.client;

import dev.mcweather.body.Body;
import dev.mcweather.body.BodyHeat;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Thirst droplets above the hunger bar, a thermometer right of the hotbar, a heat glow at the screen edge (the cold
 * side uses vanilla's frost overlay, driven from the server). Also: drinking from water with an empty hand.
 */
final class BodyHud {
    private BodyHud() {}

    private static int sipWait;

    static void tick(Minecraft mc) {
        var p = mc.player;
        if (sipWait > 0) sipWait--;
        if (p == null || mc.screen != null || p.isCreative() || p.isSpectator()) return;
        if (!mc.options.keyUse.isDown() || !p.getMainHandItem().isEmpty() || sipWait > 0) return;
        HitResult r = p.pick(p.blockInteractionRange(), 0, true);
        if (r instanceof BlockHitResult b && r.getType() == HitResult.Type.BLOCK && p.level().getFluidState(b.getBlockPos()).is(FluidTags.WATER)) {
            ClientPlayNetworking.send(new BodyHeat.Sip(b.getBlockPos()));
            p.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            sipWait = 16;
        }
    }

    // droplet, 7 x 9: 1 = outline, 2 = fill
    private static final String[] DROP = {
            "...1...",
            "..121..",
            "..121..",
            ".12221.",
            ".12221.",
            "1222221",
            "1222221",
            ".12221.",
            "..111.."};

    private static void drop(GuiGraphics g, int x, int y, int fill /*0 empty, 1 half, 2 full*/) {
        for (int r = 0; r < DROP.length; r++) for (int c = 0; c < 7; c++) {
            char ch = DROP[r].charAt(c);
            if (ch == '.') continue;
            int col;
            if (ch == '1') col = 0xFF101828;
            else if (fill == 2 || fill == 1 && c >= 3) col = r < 3 || c == 2 && r < 6 ? 0xFF9FD8FF : 0xFF2F7FE8;
            else col = 0xFF2A3140;
            g.fill(x + c, y + r, x + c + 1, y + r + 1, col);
        }
    }

    private static int lerp(int a, int b, double t) {
        t = Math.max(0, Math.min(1, t));
        int o = 0xFF000000;
        for (int s = 0; s <= 16; s += 8) o |= (int) Math.round(((a >> s) & 255) * (1 - t) + ((b >> s) & 255) * t) << s;
        return o;
    }

    /** Core temperature colour: blue cold, green fine, red hot. */
    static int coreColour(double c) {
        if (c < 37) return lerp(0xFF3060FF, 0xFF60D060, (c - Body.COLD_HURT) / (37 - Body.COLD_HURT));
        return lerp(0xFF60D060, 0xFFFF4020, (c - 37) / (Body.HOT_HURT - 37));
    }

    static void render(GuiGraphics g, DeltaTracker dt) {
        Minecraft mc = Minecraft.getInstance();
        var p = mc.player;
        if (p == null || mc.options.hideGui || p.isCreative() || p.isSpectator()) return;
        Body.State s = p.getAttached(BodyHeat.STATE);
        if (s == null) s = Body.State.FRESH;
        int w = g.guiWidth(), h = g.guiHeight();

        // heat glow at the edges, from 38 C
        double heat = (s.core() - Body.HOT_SHOW + 0.5) / (Body.HOT_HURT + 1 - Body.HOT_SHOW);
        if (heat > 0) {
            int a = (int) (Math.min(1, heat) * 150) << 24, c = a | 0xFF5010;
            int e = Math.max(24, h / 5);
            g.fillGradient(0, 0, w, e, c, 0x00FF5010);
            g.fillGradient(0, h - e, w, h, 0x00FF5010, c);
            for (int i = 0; i < e; i += 2) {
                int ai = (int) ((1 - i / (double) e) * (a >>> 24)) << 24;
                g.fill(i, 0, i + 2, h, ai | 0xFF5010);
                g.fill(w - i - 2, 0, w - i, h, ai | 0xFF5010);
            }
        }

        // thirst: 10 droplets right-aligned above the hunger bar, above the air bubbles when they show
        int y = h - 49;
        if (p.getAirSupply() < p.getMaxAirSupply() || p.isEyeInFluid(FluidTags.WATER)) y -= 10;
        if (p.getVehicle() instanceof net.minecraft.world.entity.LivingEntity) y += 10;
        int t = (int) Math.ceil(s.thirst());
        boolean shake = s.thirst() <= 3 && (mc.gui.getGuiTicks() / 3) % 2 == 0;
        for (int i = 0; i < 10; i++) {
            int x = w / 2 + 91 - 8 - i * 8;
            int f = t >= 2 * i + 2 ? 2 : t == 2 * i + 1 ? 1 : 0;
            drop(g, x, y - 1 + (shake && i % 2 == 0 ? 1 : 0), f);
        }

        // thermometer right of the hotbar: bulb + tube, the fill shows the core 30..43 C; arrow = trend
        int tx = w / 2 + 91 + 8 + (p.getOffhandItem().isEmpty() || mc.options.mainHand().get() != net.minecraft.world.entity.HumanoidArm.LEFT ? 0 : 29);
        int ty = h - 22, col = coreColour(s.core());
        g.fill(tx + 1, ty, tx + 6, ty + 16, 0xFF101828);
        g.fill(tx + 2, ty + 1, tx + 5, ty + 15, 0xFF2A3140);
        double lev = Math.max(0, Math.min(1, (s.core() - 30) / 13.0));
        int top = ty + 15 - (int) Math.round(lev * 14);
        g.fill(tx + 2, top, tx + 5, ty + 15, col);
        g.fill(tx + 4, ty + 10, tx + 5, ty + 11, 0xFFFFFFFF);         // 37 C tick
        g.fill(tx, ty + 15, tx + 7, ty + 21, 0xFF101828);
        g.fill(tx + 1, ty + 16, tx + 6, ty + 20, col);
        float tr = s.trend();
        if (Math.abs(tr) > 0.05f) {
            int ax = tx + 10, ay = ty + 7, ac = tr > 0 ? 0xFFFF8040 : 0xFF70A0FF, n = Math.abs(tr) > 0.3f ? 2 : 1;
            for (int k = 0; k < n; k++) {
                int oy = ay + k * 5 * (tr > 0 ? -1 : 1);
                for (int r = 0; r < 3; r++) {
                    int yy = tr > 0 ? oy + r : oy - r;
                    g.fill(ax - r, yy, ax + r + 1, yy + 1, ac);
                }
            }
        }
    }
}
