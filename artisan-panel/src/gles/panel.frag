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

float sdRounded(vec2 p, vec2 extent, vec4 r4) {
    vec2 side = p.x > 0.0 ? r4.yz : r4.xw;
    float r = min(p.y > 0.0 ? side.y : side.x, min(extent.x, extent.y));
    vec2 q = abs(p) - extent + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float roundedBox(vec2 local) {
    vec2 extent = box.zw * 0.5;
    return sdRounded(local - extent, extent, corners);
}

float erfApprox(float x) {
    float s = sign(x);
    float a = abs(x);
    if (a >= 5.5) return s;
    float r = 1.0 + (0.278393 + (0.230389 + 0.078108 * a * a) * a) * a;
    r = r * r;
    return s - s / (r * r);
}

float shadowGauss(float x, float sigma) {
    return exp(-(x * x) / (2.0 * sigma * sigma)) / (2.5066282746 * sigma);
}

float shadowX(float x, float y, float sigma, vec4 r4, vec2 halfSize) {
    vec2 c = y > 0.0 ? vec2(r4.w, r4.z) : vec2(r4.x, r4.y);
    float dl = min(halfSize.y - c.x - abs(y), 0.0);
    float dr = min(halfSize.y - c.y - abs(y), 0.0);
    float left = halfSize.x - c.x + sqrt(max(c.x * c.x - dl * dl, 0.0));
    float right = halfSize.x - c.y + sqrt(max(c.y * c.y - dr * dr, 0.0));
    float k = 0.7071067812 / sigma;
    return (0.5 + 0.5 * erfApprox((x + left) * k)) - (0.5 + 0.5 * erfApprox((x - right) * k));
}

float shadowBox(vec2 q, vec2 halfSize, float sigma, vec4 r4) {
    float corner = max(max(r4.x, r4.y), max(r4.z, r4.w));
    if (abs(q.x) <= halfSize.x - 6.0 * sigma && abs(q.y) <= halfSize.y - corner - 6.0 * sigma) {
        return 0.99863125;
    }
    float lo = q.y - halfSize.y;
    float hi = q.y + halfSize.y;
    float start = clamp(-3.0 * sigma, lo, hi);
    float end = clamp(3.0 * sigma, lo, hi);
    float stepY = (end - start) * 0.25;
    float y = start + stepY * 0.5;
    float v = 0.0;
    for (int i = 0; i < 4; i++) {
        v += shadowX(q.x, q.y - y, sigma, r4, halfSize) * shadowGauss(y, sigma) * stepY;
        y += stepY;
    }
    return v;
}

float triEdge(vec2 p, vec2 a, vec2 b, vec2 c) {
    vec2 e = b - a;
    float l = max(length(e), 1e-6);
    vec2 n = vec2(-e.y, e.x) / l;
    float s = dot(c - a, n) >= 0.0 ? 1.0 : -1.0;
    return dot(p - a, n) * s;
}

bool triOwns(vec2 p, vec2 a, vec2 b, vec2 c) {
    bool swap = a.x > b.x || (a.x == b.x && a.y > b.y);
    vec2 lo = swap ? b : a;
    vec2 hi = swap ? a : b;
    vec2 e = hi - lo;
    float side = e.x * (c.y - lo.y) - e.y * (c.x - lo.x);
    float v = e.x * (p.y - lo.y) - e.y * (p.x - lo.x);
    return side > 0.0 ? v >= 0.0 : v < 0.0;
}

float triSoft(vec2 p, vec2 a, vec2 b, vec2 c) {
    float d = triEdge(p, a, b, c);
    vec2 e = b - a;
    float t = dot(p - a, e) / max(dot(e, e), 1e-6);
    if (t < 0.0 || t > 1.0) return d >= 0.0 ? 1.0 : 0.0;
    return clamp(d + 0.5, 0.0, 1.0);
}

float triangleCov(vec2 p, vec2 a, vec2 b, vec2 c, uint aa) {
    float cov = 1.0;
    if ((aa & 1u) != 0u) cov *= triSoft(p, a, b, c); else if (!triOwns(p, a, b, c)) return 0.0;
    if ((aa & 2u) != 0u) cov *= triSoft(p, b, c, a); else if (!triOwns(p, b, c, a)) return 0.0;
    if ((aa & 4u) != 0u) cov *= triSoft(p, c, a, b); else if (!triOwns(p, c, a, b)) return 0.0;
    return cov;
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
    if (style.y == 1.0) {
        vec2 halfSize = box.zw * 0.5;
        float m = min(halfSize.x, halfSize.y);
        vec4 r4 = min(abs(source.z > 0.0 ? vec4(corners.x) : corners), vec4(m));
        float sigma = max(style.z, 0.01);
        float cov = shadowBox(local - halfSize, halfSize, sigma, r4);
        if (source.z > 0.0 && source.w > 0.0) {
            vec2 hole = source.zw * 0.5;
            vec2 at = pixel - (box.xy + source.xy + hole);
            cov *= clamp(0.5 + sdRounded(at, hole, vec4(corners.w)), 0.0, 1.0);
        }
        color = ink * cov;
    } else if (style.y == 2.0) {
        // Press animations scale glyphs. At rest use the exact mask texel.
        float coverage;
        if (source.z > 0.0) {
            vec2 uv = (source.xy + local * source.zw / box.zw) / vec2(textureSize(masks, 0));
            coverage = textureLod(masks, uv, 0.0).r;
        } else {
            coverage = texelFetch(masks, ivec2(source.xy + floor(local)), 0).r;
        }
        color = ink * (style.w == 1.0 ? coverage : pow(coverage, style.w));
    } else if (style.y == 3.0) {
        vec2 halfSize = box.zw * 0.5;
        vec2 q = local - halfSize;
        float spread = style.x;
        vec2 ih = max(halfSize - spread, vec2(0.0));
        vec2 qs = q - source.xy;
        vec4 r4 = max(abs(corners) - spread, vec4(0.0));
        float lit;
        if (style.z < 0.3) {
            lit = clamp(0.5 - sdRounded(qs, ih, r4), 0.0, 1.0);
        } else {
            lit = shadowBox(qs, ih, style.z, min(r4, vec4(min(ih.x, ih.y))));
        }
        float outer = clamp(0.5 - sdRounded(q, halfSize, corners), 0.0, 1.0);
        color = ink * (outer * (1.0 - clamp(lit, 0.0, 1.0)));
    } else if (style.y == 5.0) {
        color = ink * clamp(0.5 - stroke(pixel), 0.0, 1.0);
    } else if (style.y == 6.0) {
        color = ink * triangleCov(pixel, corners.xy, corners.zw, source.xy, uint(style.x + 0.5));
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
