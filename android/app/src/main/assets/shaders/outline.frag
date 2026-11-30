#version 300 es
// Thicker outlines. The converter's depth fades from a person to the background over ~5 px,
// centred on the colour edge, so a person's outermost pixels get a depth halfway between the
// two and smear across the gap at side views. Taking the nearest depth within a few pixels
// along the parallax direction moves that fade just outside the person: their whole outline
// moves with them, and the fade lands on the background, where the gap filling covers it.
// Runs over the depth half only and writes the result to a one-channel copy.
precision highp float;
precision highp sampler2D;
uniform sampler2D depth;    // depth in r (the one-channel copy, or the whole picture)
uniform vec2 texel;         // 1 / texture size
uniform vec2 step;          // one pixel along the parallax direction, in texture uv
uniform vec4 area;          // the depth half in uv (u0, v0, u1, v1)
uniform int radius;         // pixels, 1..8
uniform int inverted;       // 1 = white is far, so near is the smallest value
out vec4 color;

void main() {
    vec2 uv = gl_FragCoord.xy * texel;
    vec2 lo = area.xy + 0.5 * texel, hi = area.zw - 0.5 * texel;
    float d = textureLod(depth, uv, 0.0).r;
    for (int i = 1; i <= 8; i++) {
        if (i > radius) break;
        vec2 o = step * float(i);
        float a = textureLod(depth, clamp(uv + o, lo, hi), 0.0).r;
        float b = textureLod(depth, clamp(uv - o, lo, hi), 0.0).r;
        d = inverted == 1 ? min(d, min(a, b)) : max(d, max(a, b));
    }
    color = vec4(d, d, d, 1.0);
}
