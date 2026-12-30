package dev.mcweather.client;

import dev.mcweather.link.Hail;
import dev.mcweather.link.WeatherState;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Hail stones hitting the ground around the camera: they come down at their fall speed, bounce once or twice, lie for
 * a few seconds and melt away. How many land follows the hail's stone flux (capped); their size follows the stone
 * sizes.
 */
public final class HailStones {
    private HailStones() {}

    private static final Identifier SPRITE = Identifier.fromNamespaceAndPath("arwenweather", "block/hail_stone");
    private static final int REACH = 14, MAX_PER_TICK = 14;
    private static final RandomSource R = RandomSource.create();
    private static double carry;
    public static volatile int live;

    public static void tick(Minecraft mc) {
        ClientLevel l = mc.level;
        if (l == null || mc.isPaused() || !CloudSettings.precipEffect) { carry = 0; return; }
        Camera cam = mc.gameRenderer.getMainCamera();
        Vec3 c = cam.position();
        WeatherState.Snapshot snap = ClientWeather.snap();
        Hail.At h = Hail.at(snap, c.x, c.z);
        if (!h.any() || ClientWeather.precipShow < 0.05f) { carry = 0; return; }
        // stones per tick landing within REACH (one block is a metre across for this)
        carry += Math.min(MAX_PER_TICK, Hail.numberFlux(h) * Math.PI * REACH * REACH / 20.0) * ClientWeather.precipShow;
        TextureAtlasSprite sp;
        try { sp = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).getSprite(SPRITE); }
        catch (Exception e) { return; }
        float u = ClientWeather.windLocal, wx = ClientWeather.windX, wz = ClientWeather.windZ;
        float wm = (float) Math.hypot(wx, wz);
        double ux = wm > 0.1f ? wx / wm * u : 0, uz = wm > 0.1f ? wz / wm * u : 0;
        while (carry >= 1) {
            carry -= 1;
            double a = R.nextDouble() * Math.PI * 2, r = REACH * Math.sqrt(R.nextDouble());
            double x = c.x + r * Math.cos(a), z = c.z + r * Math.sin(a);
            int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
            if (!l.hasChunk(bx >> 4, bz >> 4)) continue;
            int top = l.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
            if (top > c.y + 24) continue;
            double d = Hail.draw(h.mm(), R.nextDouble());
            double vt = Math.min(Hail.vt(d), 30) / 20.0;             // blocks per tick
            double y = top + 1.5 + R.nextDouble() * 3;
            double k = 1 / 20.0;
            mc.particleEngine.add(new Stone(l, x - ux * k * 2, y, z - uz * k * 2, ux * k, -vt, uz * k, sp, d));
        }
    }

    static final class Stone extends SingleQuadParticle {
        private int bounces;
        private final int rest;

        Stone(ClientLevel l, double x, double y, double z, double vx, double vy, double vz, TextureAtlasSprite sp, double dMm) {
            super(l, x, y, z, sp);
            this.xd = vx; this.yd = vy; this.zd = vz;
            this.gravity = 1.0f;
            this.friction = 0.98f;
            this.hasPhysics = true;
            this.quadSize = (float) Math.max(0.025, Math.min(0.11, dMm / 1000.0 * 0.9));
            this.setSize(this.quadSize * 2, this.quadSize * 2);
            float g = 0.9f + 0.1f * R.nextFloat();
            this.rCol = g * 0.93f; this.gCol = g * 0.96f; this.bCol = g;
            this.rest = 60 + R.nextInt(60);                          // lies 3-6 s once down
            this.lifetime = 200;
            this.roll = this.oRoll = R.nextFloat() * 6.28f;
            live++;
        }

        @Override protected Layer getLayer() { return Layer.TERRAIN; }

        @Override
        public void tick() {
            xo = x; yo = y; zo = z;
            if (age++ >= lifetime) { remove(); return; }
            if (onGround && bounces >= 2 || age > 60 && onGround) {
                // lying: count down, then melt (shrink and fade)
                xd *= 0.5; zd *= 0.5; yd = 0;
                if (age > lifetime - 1 || --restLeft <= 0) { remove(); return; }
                if (restLeft < 20) { alpha = restLeft / 20f; quadSize *= 0.97f; }
                return;
            }
            yd -= 0.04 * gravity;
            double vy = yd;
            moveStone(xd, yd, zd);
            if (onGround && vy < -0.08 && bounces < 2) {
                bounces++;
                yd = -vy * (bounces == 1 ? 0.35 : 0.2);
                xd = xd * 0.6 + (R.nextDouble() - 0.5) * 0.08;
                zd = zd * 0.6 + (R.nextDouble() - 0.5) * 0.08;
                oRoll = roll; roll += (float) (R.nextDouble() - 0.5) * 2f;
                onGround = false;
                if (bounces == 2 && yd < 0.03) { onGround = true; restLeft = rest; }
            } else if (onGround) {
                bounces = 2; restLeft = rest; yd = 0;
            }
            xd *= friction; zd *= friction;
        }

        private int restLeft = 100;

        private void moveStone(double dx, double dy, double dz) {
            Vec3 v = Entity.collideBoundingBox(null, new Vec3(dx, dy, dz), getBoundingBox(), level, List.of());
            if (v.x != 0 || v.y != 0 || v.z != 0) {
                AABB b = getBoundingBox().move(v);
                setBoundingBox(b);
                x = (b.minX + b.maxX) / 2; y = b.minY; z = (b.minZ + b.maxZ) / 2;
            }
            onGround = dy < 0 && v.y != dy;
            if (v.x != dx) xd = -xd * 0.3;
            if (v.z != dz) zd = -zd * 0.3;
        }

        @Override
        public void remove() {
            if (!removed) live--;
            super.remove();
        }
    }
}
