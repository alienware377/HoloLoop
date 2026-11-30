#version 300 es
// Focus on the person: the depth of the shown picture on a small grid (one output pixel per
// cell, the mean of 4 reads), which the phone reads back to find the main subject's depth.
// Same picture mapping as rgbd_lenticular.frag.
precision highp float;
precision highp sampler2D;
uniform sampler2D dtex;      // depth in r
uniform int depth_loc;       // 0 top, 1 bottom, 2 right, 3 left
uniform int depth_inversion; // 1 = white is far
uniform vec3 mapU;           // shown picture q (0..1) -> picture uv
uniform vec3 mapV;
uniform vec4 contentRect;    // the real picture, no black bars
uniform float cells;         // grid size (cells x cells)
out vec4 color;

vec2 depthUV(vec2 uv) {
    if (depth_loc == 0) return vec2(uv.x, uv.y * 0.5 + 0.5);
    if (depth_loc == 1) return vec2(uv.x, uv.y * 0.5);
    if (depth_loc == 2) return vec2(uv.x * 0.5 + 0.5, uv.y);
    return vec2(uv.x * 0.5, uv.y);
}
float depthAt(vec2 q) {
    vec2 m = vec2(dot(mapU, vec3(q, 1.0)), dot(mapV, vec3(q, 1.0)));
    return textureLod(dtex, depthUV(clamp(m, contentRect.xy, contentRect.zw)), 0.0).r;
}

void main() {
    vec2 q = gl_FragCoord.xy / cells;
    float o = 0.25 / cells;
    float d = 0.25 * (depthAt(q + vec2(-o, -o)) + depthAt(q + vec2(o, -o)) + depthAt(q + vec2(-o, o)) + depthAt(q + vec2(o, o)));
    if (depth_inversion == 1) d = 1.0 - d;
    color = vec4(d, 0.0, 0.0, 1.0);
}
