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

uniform highp sampler2D masks;
uniform highp sampler2D preview;
flat in vec4 box;
flat in vec4 corners;
flat in vec4 ink;
flat in vec4 edge;
flat in vec4 style;
flat in vec4 source;
flat in vec4 clipRect;
flat in uvec4 instFade;
flat in uint spatialId;
flat in float opacity;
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

vec4 unpackClipRadii(uint w) {
    if (w == 0u) return vec4(0.0);
    if ((w & 0x60000000u) != 0x60000000u) {
        return vec4(abs(uintBitsToFloat(w)));
    }
    float step = (w & 0x10000000u) != 0u ? 2.0 : 0.5;
    return vec4(
        float(w & 0x7Fu),
        float((w >> 7u) & 0x7Fu),
        float((w >> 14u) & 0x7Fu),
        float((w >> 21u) & 0x7Fu)
    ) * step;
}

float fadeRamp(float d, float f) {
    if (f == 0.0) return clamp(d + 0.5, 0.0, 1.0);
    float x = clamp(d / abs(f), 0.0, 1.0);
    return f < 0.0 ? x : (x * x * (3.0 - 2.0 * x));
}

float evalClipMask(vec2 pixel, vec4 c, uvec4 f) {
    float a = 1.0;
    if ((f.x | f.y) != 0u) {
        vec2 lt = unpackHalf2x16(f.x);
        vec2 rb = unpackHalf2x16(f.y);
        a *= fadeRamp(pixel.x - c.x, lt.x);
        a *= fadeRamp(pixel.y - c.y, lt.y);
        a *= fadeRamp(c.z - pixel.x, rb.x);
        a *= fadeRamp(c.w - pixel.y, rb.y);
    }
    if (f.w != 0u) {
        vec2 halfSize = max(c.zw - c.xy, vec2(0.0)) * 0.5;
        vec2 center = c.xy + halfSize;
        vec4 cr = unpackClipRadii(f.w);
        a *= clamp(0.5 - sdRounded(pixel - center, halfSize, cr), 0.0, 1.0);
    }
    return a;
}

vec4 borderOver(vec4 fillCol, vec4 edgeCol, float d, float innerD, float soft, float bw, float opacity, bool shrink) {
    float cov = clamp(0.5 - d / (soft * 2.0), 0.0, 1.0);
    float ring = max(cov - clamp(0.5 - innerD / (soft * 2.0), 0.0, 1.0), 0.0);
    float hide = clamp(edgeCol.a / clamp(opacity, 1e-4, 1.0), 0.0, 1.0);
    float shift = (shrink && hide > 0.99) ? bw * 0.5 : 0.0;
    float under = clamp(0.5 - (d + shift) / (soft * 2.0), 0.0, 1.0);
    return edgeCol * ring + fillCol * (under * (1.0 - hide * ring));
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

vec2 ringArc(vec2 p, vec2 size, vec4 r4, float bw) {
    float h = bw * 0.5;
    vec2 halfSize = size * 0.5;
    float m = min(halfSize.x, halfSize.y);
    vec4 rc = max(min(abs(r4), vec4(m)) - h, vec4(0.0));
    vec4 e = rc + h;
    vec4 arc = rc * 1.5707963268;
    float sTr = max(size.x - bw - rc.x - rc.y, 0.0);
    float sRight = sTr + arc.y;
    float sBr = sRight + max(size.y - bw - rc.y - rc.z, 0.0);
    float sBottom = sBr + arc.z;
    float sBl = sBottom + max(size.x - bw - rc.z - rc.w, 0.0);
    float sLeft = sBl + arc.w;
    float sTl = sLeft + max(size.y - bw - rc.w - rc.x, 0.0);
    float total = sTl + arc.x;
    float s;
    if (p.x < e.x && p.y < e.x) {
        s = sTl + rc.x * atan(e.x - p.y, max(e.x - p.x, 1e-6));
    } else if (p.x > size.x - e.y && p.y < e.y) {
        s = sTr + rc.y * atan(p.x - (size.x - e.y), max(e.y - p.y, 1e-6));
    } else if (p.x > size.x - e.z && p.y > size.y - e.z) {
        s = sBr + rc.z * atan(p.y - (size.y - e.z), max(p.x - (size.x - e.z), 1e-6));
    } else if (p.x < e.w && p.y > size.y - e.w) {
        s = sBl + rc.w * atan(e.w - p.x, max(p.y - (size.y - e.w), 1e-6));
    } else {
        float dTop = abs(p.y - h);
        float dRight = abs(p.x - (size.x - h));
        float dBottom = abs(p.y - (size.y - h));
        float dLeft = abs(p.x - h);
        float best = min(min(dTop, dRight), min(dBottom, dLeft));
        if (best == dTop) {
            s = clamp(p.x - e.x, 0.0, sTr);
        } else if (best == dRight) {
            s = sRight + clamp(p.y - e.y, 0.0, sBr - sRight);
        } else if (best == dBottom) {
            s = sBottom + clamp((size.x - e.z) - p.x, 0.0, sBl - sBottom);
        } else {
            s = sLeft + clamp((size.y - e.w) - p.y, 0.0, sTl - sLeft);
        }
    }
    return vec2(s, total);
}

float dashCov(float s, float total, vec3 d) {
    float nominal = max(d.x + d.y, 1e-4);
    float k = max(total, 1e-4) / (max(floor(total / nominal + 0.5), 1.0) * nominal);
    float period = nominal * k;
    float dash = d.x * k;
    float a = s + d.z * k - dash * 0.5;
    float m = a - period * floor(a / period + 0.5);
    return clamp(dash * 0.5 - abs(m) + 0.5, 0.0, 1.0);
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
    vec4 col;
    if (style.y == 0.0 && spatialId == 0u && (instFade.x | instFade.y | instFade.w) == 0u) {
        vec2 minEdge = min(local, box.zw - local);
        float radius = max(max(corners.x, corners.y), max(corners.z, corners.w));
        if (min(minEdge.x, minEdge.y) >= max(style.z, 0.5) + max(style.x, 0.0) && max(minEdge.x, minEdge.y) >= radius) {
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
        col = ink * cov;
    } else if (style.y == 2.0) {
        // Press animations scale glyphs. At rest use the exact mask texel.
        float coverage;
        if (source.z > 0.0) {
            vec2 uv = (source.xy + local * source.zw / box.zw) / vec2(textureSize(masks, 0));
            coverage = textureLod(masks, uv, 0.0).r;
        } else {
            coverage = texelFetch(masks, ivec2(source.xy + floor(local)), 0).r;
        }
        col = ink * (style.w == 1.0 ? coverage : pow(coverage, style.w));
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
        col = ink * (outer * (1.0 - clamp(lit, 0.0, 1.0)));
    } else if (style.y == 4.0) {
        float soft = max(style.z, 0.5);
        float d = roundedBox(local);
        float t = clamp(local.y / max(box.w, 1.0), 0.0, 1.0);
        if (style.x > 0.0) {
            vec4 edgeCol = mix(edge, source, t);
            col = borderOver(ink, edgeCol, d, d + style.x, soft, style.x, style.w, any(greaterThan(corners, vec4(0.0))));
        } else {
            col = mix(ink, source, t) * clamp(0.5 - d / (soft * 2.0), 0.0, 1.0);
        }
    } else if (style.y == 5.0) {
        col = ink * clamp(0.5 - stroke(pixel), 0.0, 1.0);
#ifdef FULL_SHADER
    } else if (style.y == 6.0) {
        col = ink * triangleCov(pixel, corners.xy, corners.zw, source.xy, uint(style.x + 0.5));
#endif
    } else if (style.y == 7.0) {
        vec2 pos = clamp(local * source.zw / box.zw, vec2(0.5), source.zw - 0.5);
        vec2 uv = (source.xy + pos) / vec2(textureSize(preview, 0));
        vec4 rgba = textureLod(preview, uv, 0.0);
        col = vec4(rgba.rgb * rgba.a, rgba.a) * ink.a
            * clamp(0.5 - roundedBox(local), 0.0, 1.0);
    } else if (style.y == 8.0) {
        // Offscreen FBO layer composite: exact 1:1 premultiplied texel at current pixel.
        vec4 rgba = texelFetch(preview, ivec2(gl_FragCoord.xy), 0);
        col = rgba * ink.a * clamp(0.5 - roundedBox(local), 0.0, 1.0);
#ifdef FULL_SHADER
    } else if (style.y == 10.0) {
        float soft = max(style.z, 0.5);
        if (source.w > 0.5) {
            float period = max(source.x, 1.0);
            float dash = clamp(source.y, 0.0, period);
            float yMid = local.y - box.w * 0.5;
            float hw = style.x * 0.5;
            float hx = clamp(min(box.z, local.x + 0.5) - max(0.0, local.x - 0.5), 0.0, 1.0);
            float hy = clamp(min(hw, yMid + 0.5) - max(-hw, yMid - 0.5), 0.0, 1.0);
            float a = local.x + source.z - dash * 0.5;
            float m = a - period * floor(a / period + 0.5);
            float dh = dash * 0.5;
            float cov = dash >= period ? 1.0 : clamp(min(dh, m + 0.5) - max(-dh, m - 0.5), 0.0, 1.0);
            col = ink * (cov * hx * hy);
        } else {
            float d = roundedBox(local);
            float ring = max(clamp(0.5 - d / (soft * 2.0), 0.0, 1.0) - clamp(0.5 - (d + style.x) / (soft * 2.0), 0.0, 1.0), 0.0);
            if (ring <= 0.0) {
                color = vec4(0.0);
                return;
            }
            vec2 arc = ringArc(local, box.zw, corners, style.x);
            float t = clamp(local.y / max(box.w, 1.0), 0.0, 1.0);
            col = mix(ink, edge, t) * (ring * dashCov(arc.x, arc.y, source.xyz));
        }
#endif
    } else {
        float soft = max(style.z, 0.5);
        float d = roundedBox(local);
        if (style.x > 0.0) {
            col = borderOver(ink, edge, d, d + style.x, soft, style.x, style.w, any(greaterThan(corners, vec4(0.0))));
        } else {
            col = ink * clamp(0.5 - d / (soft * 2.0), 0.0, 1.0);
        }
    }

    float mask = opacity;
#ifdef FULL_SHADER
    if ((instFade.x | instFade.y | instFade.w) != 0u) {
        mask *= evalClipMask(pixel, clipRect, instFade);
    }
    if (spatialId != 0u) {
        uint cur = spatialId;
        for (int step = 0; step < 4; step++) {
            SpatialNode sn = spatial_nodes[cur];
            if ((sn.fade.x | sn.fade.y | sn.fade.w) != 0u) {
                mask *= evalClipMask(pixel, sn.clip, sn.fade);
            }
            uint parent = (sn.meta >> 8u) & 0xFFu;
            if (parent == 0u) break;
            cur = parent;
        }
    }
#endif
    color = col * mask;
}
