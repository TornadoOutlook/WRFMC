package dev.mcweather.client.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Particle.class)
public interface ParticleAccessor {
    @Accessor("x") double arwen$x();
    @Accessor("y") double arwen$y();
    @Accessor("z") double arwen$z();
    @Accessor("xd") double arwen$xd();
    @Accessor("zd") double arwen$zd();
    @Accessor("xd") void arwen$xd(double v);
    @Accessor("zd") void arwen$zd(double v);
}
