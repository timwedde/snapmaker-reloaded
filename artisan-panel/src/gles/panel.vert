#version 300 es
// CLIP_MODE
precision highp float;
precision highp int;

struct SpatialNode {
    vec2 offset;
    float opacity;
    uint meta;
    vec4 clip;
    uvec4 fade;
};

layout(std140) uniform SpatialTable {
    SpatialNode spatial_nodes[256];
};

// Eight vec4 fields of rune_paint::Instance.
layout(location=0) in vec4 rect;
layout(location=1) in vec4 radii;
layout(location=2) in vec4 fill;
layout(location=3) in vec4 border;
layout(location=4) in vec4 params;
layout(location=5) in vec4 uv;
layout(location=6) in vec4 clip;
layout(location=7) in uvec4 fade;

flat out vec4 box;
flat out vec4 corners;
flat out vec4 ink;
flat out vec4 edge;
flat out vec4 style;
flat out vec4 source;
flat out vec4 clipRect;
flat out uvec4 instFade;
flat out uint spatialId;
flat out float opacity;

void main() {
    uint bits = floatBitsToUint(params.y);
    uint sid = 0u;
    float kind = params.y;
    if ((bits & 0xFFF00000u) == 0x4B200000u && (bits & 0x000FFFF0u) != 0u) {
        sid = (bits >> 4u) & 0xFFu;
        kind = float(bits & 0xFu);
    }

    vec2 off = vec2(0.0);
    vec4 effClip = clip;
    if (sid != 0u) {
        SpatialNode sn = spatial_nodes[sid];
        off = sn.offset;
        effClip = vec4(max(clip.xy + off, sn.clip.xy), min(clip.zw + off, sn.clip.zw));
    }

    vec4 winRect = vec4(rect.xy + off, rect.zw);
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    // Expand shapes for fractional edge coverage (and 3σ blur radius for shadows).
    // Glyphs already include their mask bounds.
    float pad = kind == 2.0 ? 0.0 : (kind == 1.0 ? 1.0 + 3.0 * params.z : 1.0);
    vec2 lo = max(winRect.xy - pad, effClip.xy);
    vec2 hi = min(winRect.xy + winRect.zw + pad, effClip.zw);
    vec2 pixel = mix(lo, max(lo, hi), corner);
    gl_Position = vec4(pixel * vec2(1.0 / 640.0, -1.0 / 400.0) + vec2(-1, 1), 0, 1);

    box = winRect;
    corners = (kind == 5.0 || kind == 6.0) ? (radii + vec4(off, off)) : radii;
    ink = fill;
    edge = border;
    style = vec4(params.x, kind, params.z, params.w);
    source = kind == 6.0 ? vec4(uv.xy + off, uv.zw) : uv;
    clipRect = vec4(clip.xy + off, clip.zw + off);
    instFade = fade;
    spatialId = sid;
    opacity = spatial_nodes[sid].opacity;
}
