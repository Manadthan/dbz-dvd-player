#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

// =============================================================================
// dbz_enhance.frag — Prototype de shader OpenGL ES 3.0 temps réel (1 passe)
// Cibles : Adreno 530 (Galaxy Tab S3, 2048x1536 4:3) & Adreno 740 (Retroid P6)
// Source : DVD NTSC 480i désentrelacé par libVLC (720x480)
// =============================================================================

uniform samplerExternalOES uTexture;
uniform vec2 uSourceSize;         // ex: (720.0, 480.0)
uniform float uOverscan;          // 0.0 .. 0.04 (0 % .. 4 % — forcé à 0.0 dans les menus DVD)
uniform float uCasStrength;       // 0.0 .. 1.0 (recommandé : 0.30 .. 0.45 pour préserver le grain 16 mm)
uniform vec3 uColorGain;          // Correction teinte verte Dragon Box, ex: (1.02, 0.96, 1.03)
uniform float uGamma;             // ex: 1.00 (Puriste) ou 1.05 (AMOLED)
uniform float uBlackLift;         // Ajustement léger du point noir AMOLED, ex: -0.015 .. 0.0
uniform float uSaturation;        // ex: 1.00 .. 1.08
uniform float uDebandStrength;    // 0.0 .. 1.0 (dithering/deband léger pour ciels & auras)
uniform float uScanlineStrength;  // 0.0 (off) .. 0.35 (preset CRT 90s)
uniform int uUseBicubic;          // 1 = Catmull-Rom Bicubic, 0 = Bilinéaire

in vec2 vTexCoord;
out vec4 fragColor;

// Recadrage overscan centré
vec2 applyOverscan(vec2 uv, float overscan) {
    float scale = 1.0 - 2.0 * overscan;
    return uv * scale + vec2(overscan);
}

// Échantillonnage Catmull-Rom Bicubic (4x4 réduit à 4 taps bilinéaires via poids cubiques)
vec3 sampleBicubic(vec2 uv) {
    vec2 texSize = max(uSourceSize, vec2(1.0));
    vec2 invSize = 1.0 / texSize;

    vec2 coord = uv * texSize - 0.5;
    vec2 f = fract(coord);
    vec2 base = (floor(coord) + 0.5) * invSize;

    vec2 f2 = f * f;
    vec2 f3 = f2 * f;

    vec2 w0 = f2 - 0.5 * (f3 + f);
    vec2 w1 = 1.5 * f3 - 2.5 * f2 + 1.0;
    vec2 w3 = 0.5 * (f3 - f2);
    vec2 w2 = 1.0 - w0 - w1 - w3;

    vec2 s0 = w0 + w1;
    vec2 s1 = w2 + w3;
    vec2 t0 = (w1 / max(s0, vec2(1e-5))) - 1.0;
    vec2 t1 = (w3 / max(s1, vec2(1e-5))) + 1.0;

    vec2 uv0 = base + t0 * invSize;
    vec2 uv1 = base + t1 * invSize;

    vec3 c00 = texture(uTexture, vec2(uv0.x, uv0.y)).rgb;
    vec3 c10 = texture(uTexture, vec2(uv1.x, uv0.y)).rgb;
    vec3 c01 = texture(uTexture, vec2(uv0.x, uv1.y)).rgb;
    vec3 c11 = texture(uTexture, vec2(uv1.x, uv1.y)).rgb;

    vec3 row0 = mix(c10, c00, s0.x);
    vec3 row1 = mix(c11, c01, s0.x);
    return mix(row1, row0, s0.y);
}

// AMD FidelityFX CAS simplifié (Contrast Adaptive Sharpening, 5-tap croix)
// Rehausse les contours d'animation sans amplifier le grain 16 mm dans les zones plates
vec3 applyCAS(vec2 uv, vec3 center, float strength) {
    vec2 px = 1.0 / max(uSourceSize, vec2(1.0));
    vec3 n = texture(uTexture, uv + vec2(0.0, -px.y)).rgb;
    vec3 s = texture(uTexture, uv + vec2(0.0,  px.y)).rgb;
    vec3 w = texture(uTexture, uv + vec2(-px.x, 0.0)).rgb;
    vec3 e = texture(uTexture, uv + vec2( px.x, 0.0)).rgb;

    vec3 mn = min(center, min(min(n, s), min(w, e)));
    vec3 mx = max(center, max(max(n, s), max(w, e)));

    vec3 invMx = 1.0 / max(mx, vec3(1e-4));
    vec3 amp = clamp(min(mn, 1.0 - mx) * invMx, 0.0, 1.0);
    amp = sqrt(amp);

    float peak = -1.0 / mix(8.0, 5.0, clamp(strength, 0.0, 1.0));
    vec3 weight = amp * peak;
    vec3 rcpWeight = 1.0 / (1.0 + 4.0 * weight);

    return clamp((center + (n + s + w + e) * weight) * rcpWeight, 0.0, 1.0);
}

// Bruit triangulaire rapide pour dithering / debanding subtil
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 applyColorAndTone(vec3 col) {
    // 1. Niveau de noir léger (AMOLED) & correction balance RGB (teinte verte Dragon Box)
    col = clamp((col + uBlackLift) / max(1.0 + uBlackLift, 0.5), 0.0, 1.0);
    col = clamp(col * uColorGain, 0.0, 1.0);

    // 2. Gamma
    col = pow(max(col, vec3(1e-5)), vec3(uGamma));

    // 3. Saturation (Rec.709 luma)
    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    col = clamp(mix(vec3(luma), col, uSaturation), 0.0, 1.0);

    return col;
}

void main() {
    vec2 uv = applyOverscan(vTexCoord, uOverscan);

    // 1. Upscaling Bicubic (ou bilinéaire si désactivé)
    vec3 col = (uUseBicubic != 0) ? sampleBicubic(uv) : texture(uTexture, uv).rgb;

    // 2. Netteté adaptative CAS
    if (uCasStrength > 0.001) {
        col = applyCAS(uv, col, uCasStrength);
    }

    // 3. Correction couleur & gamma AMOLED
    col = applyColorAndTone(col);

    // 4. Dithering / anti-banding léger (1/255 à 2/255)
    if (uDebandStrength > 0.001) {
        float n = (hash12(gl_FragCoord.xy) + hash12(gl_FragCoord.xy + 17.3) - 1.0);
        col = clamp(col + vec3(n * (1.5 / 255.0) * uDebandStrength), 0.0, 1.0);
    }

    // 5. Scanlines CRT 480p optionnelles
    if (uScanlineStrength > 0.001) {
        float line = sin(uv.y * uSourceSize.y * 3.14159265 * 2.0);
        float mask = 1.0 - uScanlineStrength * (0.5 - 0.5 * line);
        col *= mask;
    }

    fragColor = vec4(col, 1.0);
}
