#version 300 es
// Depth curve: remaps the depth through a lookup (the nine dots of the settings, worked out on the
// CPU into 1024 entries) before the 3D shader reads it. The depth is flipped first when white is
// far, so the curve always means "black = far, white = near", and flipped back after.
// Runs over the depth half only and writes a one-channel copy, in 16-bit floats when the phone can
// draw into them (a steep curve would show 8-bit steps), else 8 bits.
// Kept in step: HoloLoop PC src/player/shaders.js CURVE.
precision highp float;
precision highp sampler2D;
uniform sampler2D depth;    // depth in r (the one-channel copy, or the whole picture)
uniform sampler2D lut;      // 1024 x 1, the curve at i / 1023
uniform vec2 texel;         // 1 / texture size
uniform int inverted;       // 1 = white is far
out vec4 color;

void main() {
    vec2 uv = gl_FragCoord.xy * texel;
    float d = textureLod(depth, uv, 0.0).r;
    float x = clamp(inverted == 1 ? 1.0 - d : d, 0.0, 1.0);
    float p = x * 1023.0;
    int i = int(floor(p));
    float c = mix(texelFetch(lut, ivec2(i, 0), 0).r, texelFetch(lut, ivec2(min(i + 1, 1023), 0), 0).r, p - float(i));
    float o = inverted == 1 ? 1.0 - c : c;
    color = vec4(o, o, o, 1.0);
}
