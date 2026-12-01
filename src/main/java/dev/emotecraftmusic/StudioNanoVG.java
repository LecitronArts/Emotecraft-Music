package dev.emotecraftmusic;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import org.joml.Matrix3x2f;
import org.lwjgl.nanovg.NanoVG;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.lang.foreign.ValueLayout.*;
import static org.lwjgl.nanovg.NanoVG.*;
import static org.lwjgl.system.MemoryUtil.*;

/** NanoVG shapes and rasterizes glyphs. Minecraft composites the atlas through its GUI pipeline. */
final class StudioNanoVG implements AutoCloseable {
    static final int BODY = 10, SMALL = 9, SECTION = 13, TITLE = 16;
    private static final float STUDIO_TEXT_SCALE = 0.70f;
    private static final Linker LINKER = Linker.nativeLinker();
    private static final MemoryLayout COMPOSITE = MemoryLayout.structLayout(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
    private static final int LAYOUT_CACHE_SIZE = 512, CACHEABLE_TEXT_LENGTH = 256;
    private static StudioNanoVG instance;

    private final Arena callbacks = Arena.ofConfined();
    private final List<ByteBuffer> fonts = new ArrayList<>();
    private final Map<Integer, Atlas> atlases = new HashMap<>();
    private final List<Atlas> retired = new ArrayList<>();
    private final List<Glyph> glyphs = new ArrayList<>();
    private final Map<WidthKey, Float> widths = newLayoutCache();
    private final Map<FitKey, String> fits = newLayoutCache();
    private ByteBuffer uploadBuffer;
    private final float[] metrics = new float[1];
    private final float[] descent = new float[1];
    private long context;
    private boolean inFrame;
    private int face, atlasSequence;
    private float scale = 1;
    private boolean linearSampling;

    static StudioNanoVG get() {
        if (instance == null) instance = new StudioNanoVG();
        return instance;
    }

    static void shutdown() {
        if (instance != null) {
            instance.close();
            instance = null;
        }
    }

    private StudioNanoVG() {
        try (Arena temporary = Arena.ofConfined()) {
            // NVGparams in the NanoVG headers vendored by LWJGL 3.4.3. The binding
            // retains the two internal entry points but does not expose NVGparams.
            var pointer = ADDRESS;
            var integer = JAVA_INT;
            var real = JAVA_FLOAT;
            var empty = FunctionDescriptor.ofVoid(pointer);
            var params = temporary.allocate(14L * ADDRESS.byteSize(), ADDRESS.byteAlignment());
            bind(params, 2, "create", FunctionDescriptor.of(integer, pointer));
            bind(params, 3, "createTexture", FunctionDescriptor.of(integer, pointer, integer, integer, integer, integer, pointer));
            bind(params, 4, "deleteTexture", FunctionDescriptor.of(integer, pointer, integer));
            bind(params, 5, "updateTexture", FunctionDescriptor.of(integer, pointer, integer, integer, integer, integer, integer, pointer));
            bind(params, 6, "textureSize", FunctionDescriptor.of(integer, pointer, integer, pointer, pointer));
            bind(params, 7, "viewport", FunctionDescriptor.ofVoid(pointer, real, real, real));
            bind(params, 8, "noop", empty);
            bind(params, 9, "noop", empty);
            // Fill and stroke are unused: this backend only accepts nvgText.
            bind(params, 12, "triangles", FunctionDescriptor.ofVoid(pointer, pointer, COMPOSITE, pointer, pointer, integer, real));
            bind(params, 13, "noop", empty);
            MemorySegment created = (MemorySegment) nativeFunction("nvgCreateInternal", FunctionDescriptor.of(pointer, pointer))
                    .invokeExact(params);
            context = created.address();
            if (context == 0) throw new IllegalStateException("NanoVG could not create its font atlas");
            face = loadFont("inter");
            // Keep existing glyph choices first. The additional fonts supply only missing code points.
            for (String fallback : List.of(
                    "noto-sans-sc-semibold",
                    "noto-sans-tc-semibold",
                    "noto-sans-hk-semibold",
                    "noto-sans-jp-semibold",
                    "noto-sans-kr-semibold",
                    "noto-sans-symbols-semibold",
                    "noto-sans-symbols2",
                    "noto-music")) {
                if (nvgAddFallbackFontId(context, face, loadFont(fallback)) == 0) {
                    throw new IllegalStateException("NanoVG could not register fallback font " + fallback);
                }
            }
        } catch (Throwable e) {
            close();
            throw new IllegalStateException("Could not initialize Music Studio NanoVG text", e);
        }
    }

    private static MethodHandle nativeFunction(String name, FunctionDescriptor descriptor) throws ReflectiveOperationException {
        var lookup = MethodHandles.privateLookupIn(NanoVG.class, MethodHandles.lookup());
        long address = (long) lookup.findStaticVarHandle(NanoVG.class, name, long.class).get();
        return LINKER.downcallHandle(MemorySegment.ofAddress(address), descriptor);
    }

    private void bind(MemorySegment params, int slot, String method, FunctionDescriptor descriptor) throws ReflectiveOperationException {
        var type = descriptor.toMethodType();
        MethodHandle target = MethodHandles.lookup().findVirtual(StudioNanoVG.class, method,
                MethodType.methodType(type.returnType(), type.parameterArray())).bindTo(this);
        params.setAtIndex(ADDRESS, slot, LINKER.upcallStub(target, descriptor, callbacks));
    }

    private int loadFont(String name) throws IOException {
        String path = "/assets/emotecraft_music/font/" + name + ".ttf";
        try (var input = StudioNanoVG.class.getResourceAsStream(path)) {
            if (input == null) throw new IOException("Missing font " + path);
            byte[] bytes = input.readAllBytes();
            ByteBuffer data = memAlloc(bytes.length).put(bytes).flip();
            fonts.add(data);
            int id = nvgCreateFontMem(context, name, data, false);
            if (id < 0) throw new IOException("NanoVG could not read " + path);
            return id;
        }
    }

    void begin() {
        begin(1, false);
    }

    void beginHud(float layoutScale) {
        begin(layoutScale, true);
    }

    private void begin(float layoutScale, boolean linearSampling) {
        var window = Minecraft.getInstance().getWindow();
        scale = window.getGuiScale() * layoutScale;
        this.linearSampling = linearSampling;
        nvgBeginFrame(context, window.getWidth(), window.getHeight(), 1);
        inFrame = true;
    }

    void end() {
        for (Atlas atlas : atlases.values()) atlas.upload();
        nvgEndFrame(context);
        inFrame = false;
    }

    static int studioLineHeight(int size, int leading) {
        return (int) Math.ceil(size * STUDIO_TEXT_SCALE) + leading;
    }

    private float logicalSize(int size) {
        // HUD typography is independently sized for viewing over the game world.
        return inFrame && linearSampling ? size : size * STUDIO_TEXT_SCALE;
    }

    float width(String text, int size) {
        if (!inFrame) scale = Minecraft.getInstance().getWindow().getGuiScale();
        if (text.length() > CACHEABLE_TEXT_LENGTH) return measureWidth(text, size);
        var key = new WidthKey(text, logicalSize(size), scale);
        Float cached = widths.get(key);
        if (cached != null) return cached;
        float measured = measureWidth(text, size);
        widths.put(key, measured);
        return measured;
    }

    private float measureWidth(String text, int size) {
        select(size);
        return nvgTextBounds(context, 0, 0, text, (float[]) null) / scale;
    }

    private void select(int size) {
        nvgFontFaceId(context, face);
        nvgFontSize(context, logicalSize(size) * scale);
        nvgTextAlign(context, NVG_ALIGN_LEFT | NVG_ALIGN_BASELINE);
        nvgFontBlur(context, 0);
    }

    String prefix(String text, float available, int size, boolean reverse) {
        if (available <= 0) return "";
        // Search at code-point boundaries, including for supplementary characters in pasted text.
        int low = 0, high = text.codePointCount(0, text.length());
        while (low < high) {
            int count = (low + high + 1) / 2;
            String part = reverse ? text.substring(text.offsetByCodePoints(text.length(), -count))
                    : text.substring(0, text.offsetByCodePoints(0, count));
            if (width(part, size) <= available) low = count;
            else high = count - 1;
        }
        return reverse ? text.substring(text.offsetByCodePoints(text.length(), -low))
                : text.substring(0, text.offsetByCodePoints(0, low));
    }

    String fit(String text, float available, int size) {
        if (available <= 0) return "";
        if (!inFrame) scale = Minecraft.getInstance().getWindow().getGuiScale();
        if (text.length() > CACHEABLE_TEXT_LENGTH) return truncate(text, available, size);
        var key = new FitKey(text, available, logicalSize(size), scale);
        String cached = fits.get(key);
        if (cached != null) return cached;
        String result = truncate(text, available, size);
        fits.put(key, result);
        return result;
    }

    private String truncate(String text, float available, int size) {
        if (width(text, size) <= available) return text;
        float dots = width("…", size);
        return available < dots ? "" : prefix(text, available - dots, size, false) + "…";
    }

    List<String> wrap(String text, float available, int size, int limit) {
        if (available <= 0 || text.isEmpty()) return List.of();
        if (!inFrame) scale = Minecraft.getInstance().getWindow().getGuiScale();
        select(size);
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var buffer = memAlloc(bytes.length).put(bytes).flip();
            try {
                var rows = org.lwjgl.nanovg.NVGTextRow.malloc(limit, stack);
                long start = memAddress(buffer);
                int lines = nvgTextBreakLines(context, buffer, available * scale, rows);
                var result = new ArrayList<String>(lines);
                for (int i = 0; i < lines; i++) {
                    var row = rows.get(i);
                    int from = (int) (row.start() - start);
                    int to = (int) (row.end() - start);
                    String line = new String(bytes, from, to - from, java.nio.charset.StandardCharsets.UTF_8);
                    if (i == limit - 1 && row.next() < start + bytes.length) line = fit(line + "…", available, size);
                    result.add(line);
                }
                return result;
            } finally {
                memFree(buffer);
            }
        }
    }

    void draw(GuiGraphicsExtractor g, String text, float x, float centerY, int color, int size) {
        draw(g, text, x, centerY, color, size, 0);
    }

    void draw(GuiGraphicsExtractor g, String text, float x, float centerY, int color, int size, float blur) {
        if (text.isEmpty()) return;
        boolean standalone = !inFrame;
        if (standalone) begin();
        try {
            drawRun(g, text, x, centerY, StudioSkin.modulate(color), size, blur, null, null);
        } finally {
            if (standalone) end();
        }
    }

    void drawFaded(GuiGraphicsExtractor g, String text, float x, float centerY, int color, int size,
                   float blur, float clipLeft, float clipWidth, float offset, float overflow,
                   float clipTop, float topFeather) {
        float feather = 14;
        var horizontal = overflow <= 0 ? null : new HorizontalFade(clipLeft * scale, (clipLeft + clipWidth) * scale,
                feather * scale, Math.clamp(offset / feather, 0, 1), Math.clamp((overflow - offset) / feather, 0, 1));
        var vertical = new TopFade(clipTop * scale, topFeather * scale);
        drawRun(g, text, x, centerY, StudioSkin.modulate(color), size, blur, horizontal, vertical);
    }

    private void drawRun(GuiGraphicsExtractor g, String text, float x, float centerY, int color, int size, float blur,
                         HorizontalFade horizontal, TopFade vertical) {
        select(size);
        nvgFontBlur(context, Math.min(12, Math.round(blur * scale)));
        // Align all text to the cap-height center, independent of the characters in the run.
        float idealBaseline = centerY * scale + capHeight() / 2;
        int baseline = Math.round(idealBaseline);
        float idealX = x * scale;
        int rasterX = Math.round(idealX);
        nvgText(context, rasterX, baseline, text);
        var pose = new Matrix3x2f(g.pose()).scale(1f / scale);
        float yShift = linearSampling && (blur > 0 || vertical != null) ? idealBaseline - baseline : 0;
        float xShift = horizontal == null ? 0 : idealX - rasterX;
        if (xShift != 0 || yShift != 0) pose.translate(xShift, yShift);
        var scissor = g.scissorStack.peek();
        for (Glyph glyph : glyphs) {
            Atlas atlas = atlases.get(glyph.atlas());
            if (atlas == null || glyph.x0() == glyph.x1() || glyph.y0() == glyph.y1()) continue;
            if (horizontal != null && (glyph.x1() + xShift <= horizontal.left || glyph.x0() + xShift >= horizontal.right)) continue;
            if (vertical != null && glyph.y1() + yShift <= vertical.top) continue;
            atlas.ensureTexture();
            var setup = linearSampling ? atlas.linearSetup : atlas.setup;
            if (horizontal == null && (vertical == null || glyph.y0() + yShift >= vertical.opaqueY())) {
                g.guiRenderState.addGuiElement(new BlitRenderState(RenderPipelines.GUI_TEXTURED, setup, pose,
                        glyph.x0(), glyph.y0(), glyph.x1(), glyph.y1(), glyph.u0(), glyph.u1(), glyph.v0(), glyph.v1(), color, scissor));
                continue;
            }
            var bounds = new ScreenRectangle(glyph.x0(), glyph.y0(), glyph.x1() - glyph.x0(), glyph.y1() - glyph.y0())
                    .transformMaxBounds(pose);
            if (scissor != null) bounds = bounds.intersection(scissor);
            if (bounds == null) continue;
            float x0 = horizontal == null ? glyph.x0() : Math.max(glyph.x0(), horizontal.left - xShift);
            float x1 = horizontal == null ? glyph.x1() : Math.min(glyph.x1(), horizontal.right - xShift);
            float y0 = vertical == null ? glyph.y0() : Math.max(glyph.y0(), vertical.top - yShift);
            float y1 = glyph.y1();
            if (y0 >= y1) continue;
            // Subdivide at mask boundaries so interpolation doesn't extend the gradient across the whole glyph.
            for (int part = 0; part < 3 && x0 < x1; part++) {
                float stop = horizontal == null ? x1 : switch (part) {
                    case 0 -> horizontal.left + horizontal.feather - xShift;
                    case 1 -> horizontal.right - horizontal.feather - xShift;
                    default -> x1;
                };
                float end = Math.min(x1, stop);
                if (end <= x0) continue;
                float left = horizontal == null ? 1 : horizontal.opacity(x0 + xShift);
                float right = horizontal == null ? 1 : horizontal.opacity(end + xShift);
                float split = vertical == null ? y0 : Math.clamp(vertical.opaqueY() - yShift, y0, y1);
                if (split > y0) {
                    g.guiRenderState.addGuiElement(new FadeQuad(setup, pose, glyph, x0, end, y0, split,
                            color, left, right, vertical.opacity(y0 + yShift), vertical.opacity(split + yShift), scissor, bounds));
                }
                if (y1 > split) {
                    g.guiRenderState.addGuiElement(new FadeQuad(setup, pose, glyph, x0, end, split, y1,
                            color, left, right, 1, 1, scissor, bounds));
                }
                x0 = end;
            }
        }
        glyphs.clear();
    }

    private record HorizontalFade(float left, float right, float feather, float leftAmount, float rightAmount) {
        float opacity(float x) {
            float leftFactor = 1 - leftAmount * Math.clamp(1 - (x - left) / feather, 0, 1);
            float rightFactor = 1 - rightAmount * Math.clamp(1 - (right - x) / feather, 0, 1);
            return leftFactor * rightFactor;
        }
    }

    record TopFade(float top, float feather) {
        float opaqueY() { return top + feather; }
        float opacity(float y) { return Math.clamp((y - top) / feather, 0, 1); }
    }

    private record FadeQuad(TextureSetup textureSetup, Matrix3x2f pose, Glyph glyph, float x0, float x1,
                            float y0, float y1, int color, float left, float right, float top, float bottom,
                            ScreenRectangle scissorArea, ScreenRectangle bounds) implements GuiElementRenderState {
        @Override public com.mojang.renderpearl.api.pipeline.RenderPipeline pipeline() { return RenderPipelines.GUI_TEXTURED; }

        @Override public void buildVertices(VertexConsumer consumer) {
            float du = (glyph.u1 - glyph.u0) / (glyph.x1 - glyph.x0);
            float dv = (glyph.v1 - glyph.v0) / (glyph.y1 - glyph.y0);
            float u0 = glyph.u0 + (x0 - glyph.x0) * du;
            float u1 = glyph.u0 + (x1 - glyph.x0) * du;
            float v0 = glyph.v0 + (y0 - glyph.y0) * dv;
            float v1 = glyph.v0 + (y1 - glyph.y0) * dv;
            consumer.addVertexWith2DPose(pose, x0, y0).setUv(u0, v0).setColor(fadeColor(left * top));
            consumer.addVertexWith2DPose(pose, x0, y1).setUv(u0, v1).setColor(fadeColor(left * bottom));
            consumer.addVertexWith2DPose(pose, x1, y1).setUv(u1, v1).setColor(fadeColor(right * bottom));
            consumer.addVertexWith2DPose(pose, x1, y0).setUv(u1, v0).setColor(fadeColor(right * top));
        }

        private int fadeColor(float opacity) {
            return Math.round((color >>> 24) * opacity) << 24 | (color & 0xffffff);
        }
    }

    private float capHeight() {
        // Fontstash exposes font metrics and advance bounds, but vertical text
        // bounds are line bounds. Inter's cap height is 1490 / 2048 of an em.
        nvgTextMetrics(context, metrics, descent, null);
        return (metrics[0] - descent[0]) * (1490f / 2048f) / 1.2109375f;
    }

    private int create(MemorySegment user) { return 1; }
    private void noop(MemorySegment user) { }
    private void viewport(MemorySegment user, float width, float height, float ratio) { }

    private int createTexture(MemorySegment user, int type, int width, int height, int flags, MemorySegment data) {
        if (type != 1 || width <= 0 || height <= 0) return 0;
        int id = ++atlasSequence;
        atlases.put(id, new Atlas(width, height));
        if (data.address() != 0) updateTexture(user, id, 0, 0, width, height, data);
        return id;
    }

    private int deleteTexture(MemorySegment user, int id) {
        Atlas atlas = atlases.remove(id);
        if (atlas == null) return 0;
        if (atlas.texture != null) retired.add(atlas);
        return 1;
    }

    private int textureSize(MemorySegment user, int id, MemorySegment width, MemorySegment height) {
        Atlas atlas = atlases.get(id);
        if (atlas == null) return 0;
        memPutInt(width.address(), atlas.width);
        memPutInt(height.address(), atlas.height);
        return 1;
    }

    private int updateTexture(MemorySegment user, int id, int x, int y, int w, int h, MemorySegment data) {
        Atlas atlas = atlases.get(id);
        if (atlas == null) return 0;
        atlas.update(x, y, w, h, data);
        return 1;
    }

    private void triangles(MemorySegment user, MemorySegment paint, MemorySegment composite, MemorySegment scissor,
                           MemorySegment vertices, int count, float fringe) {
        int atlas = memGetInt(paint.address() + 72); // NVGpaint.image
        for (int i = 0; i + 5 < count; i += 6) {
            long topLeft = vertices.address() + i * 16L;
            long bottomRight = topLeft + 16;
            glyphs.add(new Glyph(atlas, Math.round(memGetFloat(topLeft)), Math.round(memGetFloat(topLeft + 4)),
                    Math.round(memGetFloat(bottomRight)), Math.round(memGetFloat(bottomRight + 4)),
                    memGetFloat(topLeft + 8), memGetFloat(bottomRight + 8), memGetFloat(topLeft + 12), memGetFloat(bottomRight + 12)));
        }
    }

    @Override public void close() {
        try {
            if (context != 0) nativeFunction("nvgDeleteInternal", FunctionDescriptor.ofVoid(ADDRESS))
                    .invokeExact(MemorySegment.ofAddress(context));
        } catch (Throwable e) {
            throw new IllegalStateException("Could not release the Music Studio NanoVG context", e);
        } finally {
            context = 0;
            for (Atlas atlas : atlases.values()) atlas.close();
            for (Atlas atlas : retired) atlas.close();
            atlases.clear();
            if (uploadBuffer != null) memFree(uploadBuffer);
            retired.clear();
            for (ByteBuffer font : fonts) memFree(font);
            callbacks.close();
        }
    }

    private record Glyph(int atlas, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1) { }

    private record WidthKey(String text, float size, float scale) { }
    private record FitKey(String text, float available, float size, float scale) { }

    private static <K, V> Map<K, V> newLayoutCache() {
        return new LinkedHashMap<K, V>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > LAYOUT_CACHE_SIZE;
            }
        };
    }

    private ByteBuffer atlasUploadBuffer(int bytes) {
        if (uploadBuffer == null) uploadBuffer = memAlloc(bytes);
        else if (uploadBuffer.capacity() < bytes) uploadBuffer = memRealloc(uploadBuffer, bytes);
        return uploadBuffer.clear().limit(bytes);
    }

    private final class Atlas implements AutoCloseable {
        final int width, height;
        final byte[] alpha;
        GpuTexture texture;
        GpuTextureView view;
        TextureSetup setup, linearSetup;
        int left, top, right, bottom;

        Atlas(int width, int height) {
            this.width = width;
            this.height = height;
            alpha = new byte[width * height];
        }

        void ensureTexture() {
            if (texture != null) return;
            var device = RenderSystem.getDevice();
            texture = device.createTexture(() -> "Music Studio NanoVG glyph atlas",
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, width, height, 1, 1);
            view = device.createTextureView(texture);
            var samplers = RenderSystem.getSamplerCache();
            setup = TextureSetup.singleTexture(view, samplers.getClampToEdge(FilterMode.NEAREST));
            linearSetup = TextureSetup.singleTexture(view, samplers.getClampToEdge(FilterMode.LINEAR));
            // Initialize untouched texels to transparent white before the first draw.
            left = top = 0;
            right = width;
            bottom = height;
        }

        void update(int x, int y, int w, int h, MemorySegment data) {
            if (w <= 0 || h <= 0) return;
            // Fontstash supplies the full image pointer even for a dirty rectangle.
            var source = data.reinterpret(alpha.length);
            for (int row = y; row < y + h; row++) {
                int offset = row * width + x;
                MemorySegment.copy(source, JAVA_BYTE, offset, alpha, offset, w);
            }
            left = Math.min(left, x);
            top = Math.min(top, y);
            right = Math.max(right, x + w);
            bottom = Math.max(bottom, y + h);
        }

        void upload() {
            if (texture == null || right <= left || bottom <= top) return;
            int dirtyWidth = right - left, dirtyHeight = bottom - top;
            var upload = atlasUploadBuffer(dirtyWidth * dirtyHeight * Integer.BYTES);
            var pixels = upload.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int row = top; row < bottom; row++) {
                int offset = row * width + left;
                for (int i = offset; i < offset + dirtyWidth; i++) {
                    pixels.put((alpha[i] & 255) << 24 | 0xffffff);
                }
            }
            // OpenGL consumes these bytes immediately. Vulkan copies them into its staging memory.
            RenderSystem.getDevice().createCommandEncoder()
                    .writeToTexture(texture, upload, 0, 0, left, top, dirtyWidth, dirtyHeight);
            left = width;
            top = height;
            right = bottom = 0;
        }

        @Override public void close() {
            if (view != null) view.close();
            if (texture != null) texture.close();
        }
    }
}
