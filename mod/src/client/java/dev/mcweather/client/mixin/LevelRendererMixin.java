package dev.mcweather.client.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import dev.mcweather.client.VolClouds;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Captures the frame's view rotation and projection for the volumetric clouds. */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void arwen$matrices(GraphicsResourceAllocator a, DeltaTracker dt, boolean b, Camera cam, Matrix4f view, Matrix4f proj,
                                Matrix4f cull, GpuBufferSlice fog, Vector4f fogColor, boolean b2, CallbackInfo ci) {
        VolClouds.VIEW.set(view);
        VolClouds.PROJ.set(proj);
    }

    /** CloudRendererMixin keeps vanilla's clouds away then. */
    @com.llamalad7.mixinextras.injector.ModifyExpressionValue(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/Options;getCloudsType()Lnet/minecraft/client/CloudStatus;"))
    private net.minecraft.client.CloudStatus arwen$always(net.minecraft.client.CloudStatus s) {
        return s == net.minecraft.client.CloudStatus.OFF && dev.mcweather.client.ClientWeather.snap() != null ? net.minecraft.client.CloudStatus.FAST : s;
    }

    @org.spongepowered.asm.mixin.Unique
    private Runnable arwen$particles;

    /** (Fabulous graphics sorts them itself and keeps the game's order.) */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;addParticlesPass(Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
    private void arwen$holdParticles(LevelRenderer self, com.mojang.blaze3d.framegraph.FrameGraphBuilder fg, GpuBufferSlice fog,
                                     com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> op) {
        if (self.getCloudsTarget() == null && dev.mcweather.client.ClientWeather.snap() != null) arwen$particles = () -> op.call(self, fg, fog);
        else op.call(self, fg, fog);
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;addWeatherPass(Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
    private void arwen$drawParticles(CallbackInfo ci) {
        Runnable r = arwen$particles;
        arwen$particles = null;
        if (r != null) r.run();
    }
}
