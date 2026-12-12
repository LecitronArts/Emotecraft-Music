#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;
layout(std140) uniform Sidebar {
    vec4 Crop;      // origin in framebuffer pixels, half-resolution size
    vec4 Frame;     // framebuffer size, GUI scale, corner radius
    vec4 Rail;      // left, bottom, width, height in framebuffer pixels
    vec4 Material;  // visibility, center weight, HUD flag, monochrome height in framebuffer pixels
    vec4 Taps[8];   // paired bilinear offsets and weights
};
layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
#if STUDIO_STEP == 0
    // A half-texel aligned bilinear sample averages the corresponding 2x2 block.
    vec2 pixel = Crop.xy + texCoord * Crop.zw * 2.0;
    fragColor = vec4(texture(InSampler, pixel / Frame.xy).rgb, 1.0);
#elif STUDIO_STEP == 3
    vec2 pixel = texCoord * Frame.xy;
    vec2 local = (pixel - Rail.xy) / Frame.z;
    vec2 extent = Rail.zw / Frame.z;
    // The two left corners share the same continuous curve as the GUI material.
    float r = Frame.w;
    vec2 edge = vec2(r - local.x, abs(local.y - 0.5 * extent.y) - 0.5 * extent.y + r);
    bool hud = Material.z > 0.5;
    if (hud) edge.x = abs(local.x - 0.5 * extent.x) - 0.5 * extent.x + r;
    vec2 outside = max(edge, vec2(0.0));
    float curve = hud ? 2.7 : 3.6;
    float d = pow(pow(outside.x, curve) + pow(outside.y, curve), 1.0 / curve)
            + min(max(edge.x, edge.y), 0.0) - r;
    if (!hud) d = max(max(d, local.x - extent.x), -local.x) + 0.65;
    // Match the tint at the join with the content pane. The screen-space scissor owns that edge.
    if (!hud && local.x >= extent.x - 1.0 && local.y > 1.0 && local.y < extent.y - 1.0) d = -1.0;
    float coverage = clamp(0.5 - d * Frame.z, 0.0, 1.0);
    vec3 color = texture(InSampler, (pixel - Crop.xy) / (2.0 * Crop.zw)).rgb;
    if (hud) {
        float voiceCoverage = clamp(Material.w - (pixel.y - Rail.y) + 0.5, 0.0, 1.0);
        float gray = dot(color, vec3(0.2126, 0.7152, 0.0722));
        color = mix(mix(color, vec3(0.045, 0.068, 0.115), 0.70),
                    vec3(mix(gray, 0.065, 0.82)), voiceCoverage);
    }
    fragColor = vec4(color, coverage * Material.x);
#else
    vec2 stepUV = (STUDIO_STEP == 1 ? vec2(1.0, 0.0) : vec2(0.0, 1.0)) / Crop.zw;
    vec3 color = texture(InSampler, texCoord).rgb * Material.y;
    for (int i = 0; i < 8; i++) {
        vec2 offset = stepUV * Taps[i].x;
        color += (texture(InSampler, texCoord + offset).rgb + texture(InSampler, texCoord - offset).rgb) * Taps[i].y;
    }
    fragColor = vec4(color, 1.0);
#endif
}
