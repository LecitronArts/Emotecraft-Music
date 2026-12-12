package dev.emotecraftmusic;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

import java.util.Optional;

/** A padded half-resolution crop. The final pass updates only the sidebar's antialiased silhouette. */
public final class StudioBackdrop {
    static final int RADIUS = 21;
    private static final int PAD = 36, PAIRS = 8, BYTES = (4 + PAIRS) * 16;
    private static final RenderPipeline PREFILTER = pipeline("prefilter", 0);
    private static final RenderPipeline HORIZONTAL = pipeline("horizontal", 1);
    private static final RenderPipeline VERTICAL = pipeline("vertical", 2);
    private static final RenderPipeline COMPOSITE = pipeline("composite", 3);
    private static TextureTarget a, b;
    private static MappableRingBuffer uniforms;
    private static int strength;
    private static float centerWeight;
    private static final float[] offsets = new float[PAIRS], weights = new float[PAIRS];

    private StudioBackdrop() {}

    record Region(float x, float y, float width, float height, float alpha, float radius, boolean musicHud,
                  float cropWidth, float cropHeight, float monochromeHeight) {
        Region(float x, float y, int width, int height, float alpha) {
            this(x, y, width, height, alpha, RADIUS, false, width, height, 0);
        }
    }

    private static RenderPipeline pipeline(String name, int step) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath("emotecraft_music", "sidebar/" + name))
                .withVertexShader("core/screenquad")
                .withFragmentShader(Identifier.fromNamespaceAndPath("emotecraft_music", "post/studio_sidebar"))
                .withShaderDefine("STUDIO_STEP", step)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Sidebar", UniformType.UNIFORM_BUFFER).build())
                .withColorTargetState(step == 3 ? new ColorTargetState(BlendFunction.TRANSLUCENT) : ColorTargetState.DEFAULT)
                .build();
    }

    static void render(RenderTarget main, Region region, int scale, int blur) {
        var prefilter = RenderSystem.getCompiledPipelineNullable(PREFILTER);
        var horizontal = RenderSystem.getCompiledPipelineNullable(HORIZONTAL);
        var vertical = RenderSystem.getCompiledPipelineNullable(VERTICAL);
        var composite = RenderSystem.getCompiledPipelineNullable(COMPOSITE);
        if (prefilter == null || horizontal == null || vertical == null || composite == null) return;

        float left = region.x * scale, top = region.y * scale;
        float width = region.width * scale, height = region.height * scale;
        float bottom = main.height - top - height;
        int x0 = Math.max(0, (int) Math.floor(left));
        int y0 = Math.max(0, (int) Math.floor(bottom));
        int x1 = Math.min(main.width, (int) Math.ceil(left + width));
        int y1 = Math.min(main.height, (int) Math.ceil(bottom + height));
        if (x1 <= x0 || y1 <= y0) return;
        int cropX = x0 - PAD, cropY = y0 - PAD;
        int sampleWidth = (x1 - cropX + PAD + 1) / 2;
        int sampleHeight = (y1 - cropY + PAD + 1) / 2;
        // Keep the same crop allocation throughout the HUD entrance/exit animation.
        if (region.musicHud) {
            sampleWidth = ((int) Math.ceil(region.cropWidth * scale) + 2 * PAD + 3) / 2;
            sampleHeight = ((int) Math.ceil(region.cropHeight * scale) + 2 * PAD + 3) / 2;
        }
        ensureTargets(sampleWidth, sampleHeight);
        updateKernel(blur);

        GpuBuffer buffer = uniforms.currentBuffer();
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        try (var mapped = buffer.map(false, true)) {
            var data = mapped.data();
            data.putFloat(cropX).putFloat(cropY).putFloat(sampleWidth).putFloat(sampleHeight);
            data.putFloat(main.width).putFloat(main.height).putFloat(scale).putFloat(region.radius);
            data.putFloat(left).putFloat(bottom).putFloat(width).putFloat(height);
            data.putFloat(region.alpha).putFloat(centerWeight).putFloat(region.musicHud ? 1 : 0)
                    .putFloat(region.monochromeHeight * scale);
            for (int i = 0; i < PAIRS; i++) {
                data.putFloat(offsets[i]).putFloat(weights[i]).putFloat(0).putFloat(0);
            }
        }
        pass(encoder, prefilter, buffer, main, a, 0, 0, a.width, a.height);
        pass(encoder, horizontal, buffer, a, b, 0, 0, b.width, b.height);
        pass(encoder, vertical, buffer, b, a, 0, 0, a.width, a.height);
        pass(encoder, composite, buffer, a, main, x0, y0, x1 - x0, y1 - y0);
        uniforms.rotate();
    }

    private static void pass(CommandEncoder encoder, CompiledRenderPipeline pipeline, GpuBuffer uniforms,
                             RenderTarget input, RenderTarget output, int x, int y, int width, int height) {
        try (var pass = encoder.createRenderPass(() -> "Music sidebar glass", output.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(pipeline);
            pass.setUniform("InSampler", input.getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("Sidebar", uniforms);
            pass.enableScissor(x, y, width, height);
            pass.draw(3, 1, 0, 0);
        }
    }

    private static void ensureTargets(int width, int height) {
        if (uniforms == null) uniforms = new MappableRingBuffer(() -> "Music sidebar geometry",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, BYTES);
        if (a == null) {
            a = new TextureTarget("Music sidebar crop", width, height, GpuFormat.RGBA8_UNORM, null);
            b = new TextureTarget("Music sidebar horizontal", width, height, GpuFormat.RGBA8_UNORM, null);
        } else if (a.width != width || a.height != height) {
            a.resize(width, height);
            b.resize(width, height);
        }
    }

    private static void updateKernel(int blur) {
        if (strength == blur && centerWeight != 0) return;
        strength = blur;
        double sigma = 1.25 + blur * .43;
        double sum = 1;
        for (int i = 0; i < PAIRS; i++) {
            int first = 1 + 2 * i, second = first + 1;
            double w0 = Math.exp(-.5 * Math.pow(first / sigma, 2));
            double w1 = Math.exp(-.5 * Math.pow(second / sigma, 2));
            weights[i] = (float) (w0 + w1);
            offsets[i] = first + (float) (w1 / (w0 + w1));
            sum += 2 * (w0 + w1);
        }
        centerWeight = (float) (1 / sum);
        for (int i = 0; i < PAIRS; i++) weights[i] /= (float) sum;
    }

    static void close() {
        if (a != null) a.destroyBuffers();
        if (b != null) b.destroyBuffers();
        if (uniforms != null) uniforms.close();
        a = b = null;
        uniforms = null;
    }
}
