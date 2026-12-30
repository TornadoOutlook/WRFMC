package dev.mcweather.client.voxymixin;

import dev.mcweather.client.far.FarRouter;
import dev.mcweather.client.far.FarWeather;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.locks.StampedLock;

/** Which far sections have a mesh, and asking for a new one. */
@Mixin(value = SectionUpdateRouter.class, remap = false)
public abstract class SectionUpdateRouterMixin implements FarRouter {
    @Shadow @Final private Long2ByteOpenHashMap[] slices;
    @Shadow @Final private StampedLock[] locks;
    @Shadow public abstract void triggerRemesh(long position);

    @Inject(method = "<init>", at = @At("TAIL"))
    private void arwen$made(CallbackInfo ci) { FarWeather.router(this); }

    @Override public long[] arwen$watched() {
        LongArrayList l = new LongArrayList();
        for (int i = 0; i < slices.length; i++) {
            long st = locks[i].readLock();
            try { for (var e : slices[i].long2ByteEntrySet()) if ((e.getByteValue() & 1) != 0) l.add(e.getLongKey()); }
            finally { locks[i].unlockRead(st); }
        }
        return l.toLongArray();
    }

    @Override public void arwen$remesh(long key) { triggerRemesh(key); }
}
