#version 300 es
precision highp float;
uniform highp sampler2D base;
uniform highp sampler2D sheet;
uniform int offset;
uniform vec4 dim;
out vec4 color;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec4 background = dim + texelFetch(base, p, 0) * (1.0 - dim.a);
    p.y += offset;
    vec4 top = p.y < textureSize(sheet, 0).y ? texelFetch(sheet, p, 0) : vec4(0.0);
    color = top + background * (1.0 - top.a);
}
