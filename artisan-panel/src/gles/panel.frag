#version 300 es
precision highp float;
precision highp int;

uniform highp sampler2D masks;
uniform highp sampler2D preview;
flat in vec4 box;
flat in vec4 corners;
flat in vec4 ink;
flat in vec4 style;
flat in vec4 source;
out vec4 color;

float roundedBox(vec2 local) {
    vec2 extent = box.zw * 0.5;
    vec2 p = local - extent;
    vec2 side = p.x > 0.0 ? corners.yz : corners.xw;
    float r = min(p.y > 0.0 ? side.y : side.x, min(extent.x, extent.y));
    vec2 q = abs(p) - extent + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float stroke(vec2 pixel) {
    // Rune stores the endpoints of round-capped segments in the radii field.
    vec2 p = pixel - corners.xy;
    vec2 d = corners.zw - corners.xy;
    float t = clamp(dot(p, d) / max(dot(d, d), 0.000001), 0.0, 1.0);
    return length(p - d * t) - style.x;
}

void main() {
    // Window coordinates stay exact when damage clipping changes the quad.
    vec2 pixel = vec2(gl_FragCoord.x, 800.0 - gl_FragCoord.y);
    vec2 local = pixel - box.xy;
    if (style.y == 0.0) {
        vec2 edge = min(local, box.zw - local);
        float radius = max(max(corners.x,corners.y),max(corners.z,corners.w));
        if (min(edge.x,edge.y) >= 0.5 && max(edge.x,edge.y) >= radius) {
            color = ink;
            return;
        }
    }
    if (style.y == 2.0) {
        // Press animations scale glyphs. At rest use the exact mask texel.
        float coverage;
        if (source.z > 0.0) {
            vec2 uv = (source.xy + local * source.zw / box.zw) / vec2(textureSize(masks, 0));
            coverage = textureLod(masks, uv, 0.0).r;
        } else {
            coverage = texelFetch(masks, ivec2(source.xy + floor(local)), 0).r;
        }
        color = ink * (style.w == 1.0 ? coverage : pow(coverage, style.w));
    } else if (style.y == 5.0) {
        color = ink * clamp(0.5 - stroke(pixel), 0.0, 1.0);
    } else if (style.y == 7.0) {
        vec2 pos = clamp(local * source.zw / box.zw, vec2(0.5), source.zw - 0.5);
        vec2 uv = (source.xy + pos) / vec2(textureSize(preview, 0));
        vec4 rgba = textureLod(preview, uv, 0.0);
        color = vec4(rgba.rgb * rgba.a, rgba.a) * ink.a
              * clamp(0.5 - roundedBox(local), 0.0, 1.0);
    } else {
        color = ink * clamp(0.5 - roundedBox(local), 0.0, 1.0);
    }
}
