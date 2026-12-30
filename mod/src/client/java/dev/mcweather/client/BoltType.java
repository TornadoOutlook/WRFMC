package dev.mcweather.client;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

/** Render type of the lightning bolt (LightningBoltRendererMixin). */
public final class BoltType {
    private BoltType() {}

    /**
     * Vanilla's lightning pipeline writes depth, so overlapping passes z-fight and the quads hide rain and clouds
     * behind them (grey slabs); this one is additive without depth writes or culling.
     */
    static final RenderPipeline PIPE = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("arwenweather", "pipeline/bolt"))
            .withVertexShader(Identifier.fromNamespaceAndPath("arwenweather", "core/bolt"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("arwenweather", "core/bolt"))
            .withBlend(BlendFunction.LIGHTNING)
            .withDepthWrite(false)
            .withCull(false)
            .withVertexFormat(DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS)
            .build();
    public static final RenderType TYPE = RenderType.create("arwen_bolt",
            RenderSetup.builder(PIPE).setOutputTarget(OutputTarget.WEATHER_TARGET).sortOnUpload().createRenderSetup());

}
