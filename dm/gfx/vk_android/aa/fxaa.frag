#version 450
// PEANUTS: experimental post-process anti-aliasing (vka_present.c aa_copy, DM_VK_AA=1): FXAA 3.11 luma-based edge smoothing
// on the game's native crop into an R8G8B8A8_UNORM intermediate image, drawn with fsr.vert's covering triangle.
// Uses GLSL mediump (RelaxedPrecision) for fragment math and highp vec2 for texture coordinates to avoid sub-pixel
// drift on 1080p+ panels while staying strictly Vulkan 1.0 core compatible (no float16 or storage images).

precision mediump float;
precision highp int;

layout(set = 0, binding = 0) uniform mediump sampler2D tex;
layout(push_constant) uniform P {
    highp vec4 uv;       // xy = crop origin (cx/tw, cy/th), zw = crop size (cw/tw, ch/th)
    highp vec2 rcp_size; // (1.0 / tex_w, 1.0 / tex_h)
} pc;
layout(location = 0) out mediump vec4 o;

#define FXAA_EDGE_THRESHOLD     0.166
#define FXAA_EDGE_THRESHOLD_MIN 0.0833
#define FXAA_SUBPIX_QUALITY     0.75

float fxaaLuma(vec3 rgb) {
    return dot(rgb, vec3(0.299, 0.587, 0.114));
}

vec3 sampleClamped(highp vec2 p, highp vec2 uvMin, highp vec2 uvMax) {
    return textureLod(tex, clamp(p, uvMin, uvMax), 0.0).rgb;
}

void main() {
    highp vec2 rcp = pc.rcp_size;
    highp vec2 pos = pc.uv.xy + gl_FragCoord.xy * rcp;
    highp vec2 uvMin = pc.uv.xy + 0.5 * rcp;
    highp vec2 uvMax = pc.uv.xy + pc.uv.zw - 0.5 * rcp;

    vec3 rgbM = sampleClamped(pos, uvMin, uvMax);
    float lumaM = fxaaLuma(rgbM);
    float lumaN = fxaaLuma(sampleClamped(pos + vec2(0.0, -rcp.y), uvMin, uvMax));
    float lumaS = fxaaLuma(sampleClamped(pos + vec2(0.0,  rcp.y), uvMin, uvMax));
    float lumaW = fxaaLuma(sampleClamped(pos + vec2(-rcp.x, 0.0), uvMin, uvMax));
    float lumaE = fxaaLuma(sampleClamped(pos + vec2( rcp.x, 0.0), uvMin, uvMax));

    float rangeMin = min(lumaM, min(min(lumaN, lumaS), min(lumaW, lumaE)));
    float rangeMax = max(lumaM, max(max(lumaN, lumaS), max(lumaW, lumaE)));
    float range = rangeMax - rangeMin;

    if (range < max(FXAA_EDGE_THRESHOLD_MIN, rangeMax * FXAA_EDGE_THRESHOLD)) {
        o = vec4(rgbM, 1.0);
        return;
    }

    float lumaNW = fxaaLuma(sampleClamped(pos + vec2(-rcp.x, -rcp.y), uvMin, uvMax));
    float lumaNE = fxaaLuma(sampleClamped(pos + vec2( rcp.x, -rcp.y), uvMin, uvMax));
    float lumaSW = fxaaLuma(sampleClamped(pos + vec2(-rcp.x,  rcp.y), uvMin, uvMax));
    float lumaSE = fxaaLuma(sampleClamped(pos + vec2( rcp.x,  rcp.y), uvMin, uvMax));

    float lumaNS = lumaN + lumaS;
    float lumaWE = lumaW + lumaE;
    float subpixNSWE = lumaNS + lumaWE;
    float subpixNWSW = lumaNW + lumaSW;
    float subpixNESE = lumaNE + lumaSE;
    float subpixNWNE = lumaNW + lumaNE;
    float subpixSWSE = lumaSW + lumaSE;

    float subpixRcpRange = 1.0 / range;
    float subpixA = (2.0 * subpixNSWE + subpixNWSW + subpixNESE) * (1.0 / 12.0);
    float subpixB = abs(subpixA - lumaM);
    float subpixC = clamp(subpixB * subpixRcpRange, 0.0, 1.0);
    float subpixD = (-2.0 * subpixC + 3.0) * (subpixC * subpixC);
    float subpixE = subpixD * subpixD * FXAA_SUBPIX_QUALITY;

    float edgeHorz = abs(-2.0 * lumaW + subpixNWSW) + abs(-2.0 * lumaM + lumaNS) * 2.0 + abs(-2.0 * lumaE + subpixNESE);
    float edgeVert = abs(-2.0 * lumaN + subpixNWNE) + abs(-2.0 * lumaM + lumaWE) * 2.0 + abs(-2.0 * lumaS + subpixSWSE);
    bool isHorizontal = (edgeHorz >= edgeVert);

    float luma1 = isHorizontal ? lumaN : lumaW;
    float luma2 = isHorizontal ? lumaS : lumaE;
    float gradient1 = luma1 - lumaM;
    float gradient2 = luma2 - lumaM;

    bool is1Steepest = abs(gradient1) >= abs(gradient2);
    float gradientScaled = 0.25 * max(abs(gradient1), abs(gradient2));

    highp float stepLength = isHorizontal ? rcp.y : rcp.x;
    float lumaLocalAvg = 0.5 * ((is1Steepest ? luma1 : luma2) + lumaM);
    if (is1Steepest) stepLength = -stepLength;

    highp vec2 posB = pos;
    if (isHorizontal) posB.y += stepLength * 0.5;
    else posB.x += stepLength * 0.5;

    highp vec2 offNP = isHorizontal ? vec2(rcp.x, 0.0) : vec2(0.0, rcp.y);
    highp vec2 posN = posB - offNP;
    highp vec2 posP = posB + offNP;

    float lumaEndN = fxaaLuma(sampleClamped(posN, uvMin, uvMax)) - lumaLocalAvg;
    float lumaEndP = fxaaLuma(sampleClamped(posP, uvMin, uvMax)) - lumaLocalAvg;
    bool doneN = abs(lumaEndN) >= gradientScaled;
    bool doneP = abs(lumaEndP) >= gradientScaled;

    const float STEPS[7] = float[7](1.5, 2.0, 2.0, 2.0, 2.0, 4.0, 8.0);
    for (int i = 0; i < 7; i++) {
        if (doneN && doneP) break;
        if (!doneN) {
            posN -= offNP * STEPS[i];
            lumaEndN = fxaaLuma(sampleClamped(posN, uvMin, uvMax)) - lumaLocalAvg;
            doneN = abs(lumaEndN) >= gradientScaled;
        }
        if (!doneP) {
            posP += offNP * STEPS[i];
            lumaEndP = fxaaLuma(sampleClamped(posP, uvMin, uvMax)) - lumaLocalAvg;
            doneP = abs(lumaEndP) >= gradientScaled;
        }
    }

    highp float dstN = isHorizontal ? (pos.x - posN.x) : (pos.y - posN.y);
    highp float dstP = isHorizontal ? (posP.x - pos.x) : (posP.y - pos.y);
    bool directionN = dstN < dstP;
    highp float dst = min(dstN, dstP);
    highp float spanLength = dstN + dstP;

    bool goodSpan = ((directionN ? lumaEndN : lumaEndP) < 0.0) != ((lumaM - lumaLocalAvg) < 0.0);
    float pixelOffset = goodSpan ? (-dst / spanLength + 0.5) : 0.0;
    float finalOffset = max(pixelOffset, subpixE);

    highp vec2 finalUv = pos;
    if (isHorizontal) finalUv.y += finalOffset * stepLength;
    else finalUv.x += finalOffset * stepLength;

    o = vec4(sampleClamped(finalUv, uvMin, uvMax), 1.0);
}
