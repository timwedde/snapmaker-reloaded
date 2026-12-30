#version 300 es
precision highp float;

// First seven vec4 fields of rune_paint::Instance.
layout(location=0) in vec4 rect;
layout(location=1) in vec4 radii;
layout(location=2) in vec4 fill;
layout(location=3) in vec4 border;
layout(location=4) in vec4 params;
layout(location=5) in vec4 uv;
layout(location=6) in vec4 clip;

flat out vec4 box;
flat out vec4 corners;
flat out vec4 ink;
flat out vec4 edge;
flat out vec4 style;
flat out vec4 source;

void main() {
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    // Expand shapes for fractional edge coverage (and 3σ blur radius for shadows).
    // Glyphs already include their mask bounds.
    float pad = params.y == 2.0 ? 0.0 : (params.y == 1.0 ? 1.0 + 3.0 * params.z : 1.0);
    vec2 lo = max(rect.xy - pad, clip.xy);
    vec2 hi = min(rect.xy + rect.zw + pad, clip.zw);
    vec2 pixel = mix(lo, max(lo, hi), corner);
    gl_Position = vec4(pixel * vec2(1.0 / 640.0, -1.0 / 400.0) + vec2(-1, 1), 0, 1);
    box = rect;
    corners = radii;
    ink = fill;
    edge = border;
    style = params;
    source = uv;
}
