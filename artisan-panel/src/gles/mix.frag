#version 300 es
precision highp float;
uniform highp sampler2D previous;
uniform highp sampler2D current;
uniform float progress;
out vec4 color;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    color = mix(texelFetch(previous, p, 0), texelFetch(current, p, 0), progress);
}
