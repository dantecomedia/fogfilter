package com.fogfilter.app

/**
 * GLSL ES 1.00 shaders for the fog-removal pipeline.
 *
 * Pipeline (per frame):
 *  P0  camera (OES)  -> camTex      rotate / center-crop the camera frame into an RGBA texture
 *  P1  camTex        -> small       1/8-res: rgb = block average, a = block min channel (raw dark channel)
 *  P2  small         -> erode       r = 3x3 min of the dark channel, g = luminance
 *  P3  erode         -> blur        5x5 box blur => smooth haze map (r) + large-radius luminance base (g)
 *  P4  camTex + blur -> screen      dehaze (dark channel prior), local contrast, sharpen,
 *                                   exposure, tone curve, colour mode, edge highlight
 */
object Shaders {

    private const val PRECISION = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
"""

    const val VERTEX_PASS = """
attribute vec4 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = aPos;
}
"""

    /** Maps screen UVs to camera buffer UVs: center-crop, then rotate, then the SurfaceTexture matrix. */
    const val VERTEX_CAMERA = """
attribute vec4 aPos;
attribute vec2 aUv;
uniform mat4 uTexMatrix;
uniform mat2 uRot;
uniform vec2 uCrop;
varying vec2 vUv;
void main() {
    vec2 d = (aUv - 0.5) * uCrop;
    vec2 b = uRot * d + 0.5;
    vUv = (uTexMatrix * vec4(b, 0.0, 1.0)).xy;
    gl_Position = aPos;
}
"""

    const val FRAGMENT_CAMERA = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
varying vec2 vUv;
void main() {
    gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);
}
"""

    /** 4x4 samples per output texel: average colour + minimum channel value. */
    const val FRAGMENT_DOWN = PRECISION + """
uniform sampler2D uTex;
uniform vec2 uStep;
varying vec2 vUv;
void main() {
    vec3 sum = vec3(0.0);
    float mn = 1.0;
    for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
            vec2 off = (vec2(float(i), float(j)) - 1.5) * uStep;
            vec3 c = texture2D(uTex, vUv + off).rgb;
            sum += c;
            mn = min(mn, min(c.r, min(c.g, c.b)));
        }
    }
    gl_FragColor = vec4(sum / 16.0, mn);
}
"""

    const val FRAGMENT_ERODE = PRECISION + """
uniform sampler2D uTex;
uniform vec2 uTexel;
varying vec2 vUv;
void main() {
    float mn = 1.0;
    for (int i = -1; i <= 1; i++) {
        for (int j = -1; j <= 1; j++) {
            mn = min(mn, texture2D(uTex, vUv + vec2(float(i), float(j)) * uTexel).a);
        }
    }
    vec3 c = texture2D(uTex, vUv).rgb;
    float l = dot(c, vec3(0.299, 0.587, 0.114));
    gl_FragColor = vec4(mn, l, 0.0, 1.0);
}
"""

    const val FRAGMENT_BLUR = PRECISION + """
uniform sampler2D uTex;
uniform vec2 uTexel;
varying vec2 vUv;
void main() {
    vec2 sum = vec2(0.0);
    for (int i = -2; i <= 2; i++) {
        for (int j = -2; j <= 2; j++) {
            sum += texture2D(uTex, vUv + vec2(float(i), float(j)) * uTexel).rg;
        }
    }
    gl_FragColor = vec4(sum / 25.0, 0.0, 1.0);
}
"""

    const val FRAGMENT_FINAL = PRECISION + """
uniform sampler2D uCam;
uniform sampler2D uLow;
uniform vec2 uTexel;
uniform vec3 uA;          // atmospheric light (fog colour)
uniform float uOmega;     // dehaze strength
uniform float uT0;        // minimum transmission
uniform float uDetail;    // local contrast gain
uniform float uSharpen;   // fine sharpening
uniform float uGain;      // exposure
uniform float uGamma;     // shadow lift (<1 brightens shadows)
uniform float uSat;       // saturation
uniform float uEdge;      // edge highlight 0..1
uniform float uMode;      // 0 natural, 1 amber, 2 high-contrast mono
uniform float uSplit;     // compare split position (0 = off)
varying vec2 vUv;

float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec3 c = texture2D(uCam, vUv).rgb;

    if (uSplit > 0.0) {
        if (abs(vUv.x - uSplit) < uTexel.x * 2.0) { gl_FragColor = vec4(1.0); return; }
        if (vUv.x < uSplit) { gl_FragColor = vec4(c, 1.0); return; }
    }

    // Fine sharpening (Laplacian).
    vec3 n = texture2D(uCam, vUv + vec2(0.0, uTexel.y)).rgb;
    vec3 s = texture2D(uCam, vUv - vec2(0.0, uTexel.y)).rgb;
    vec3 e = texture2D(uCam, vUv + vec2(uTexel.x, 0.0)).rgb;
    vec3 w = texture2D(uCam, vUv - vec2(uTexel.x, 0.0)).rgb;
    vec3 sharp = c + uSharpen * (4.0 * c - n - s - e - w);

    // Dark-channel-prior dehaze: I = J*t + A*(1-t)  =>  J = (I - A)/t + A
    vec2 low = texture2D(uLow, vUv).rg;
    float am = max(dot(uA, vec3(1.0 / 3.0)), 0.05);
    float t = max(1.0 - uOmega * low.r / am, uT0);
    vec3 J = (sharp - uA) / t + uA;

    // Local contrast: amplify the difference from the large-radius (dehazed) luminance base.
    float baseL = (low.g - am) / t + am;
    J += (lum(J) - baseL) * uDetail;

    // Exposure, saturation, shadow lift, soft highlight shoulder.
    J = max(J, 0.0) * uGain;
    float L = lum(J);
    J = max(mix(vec3(L), J, uSat), 0.0);
    J = pow(J, vec3(uGamma));
    vec3 over = max(J - 0.8, 0.0);
    J = min(J, 0.8) + 0.2 * (1.0 - exp(-over / 0.2));

    vec3 edgeColor = vec3(1.0, 0.85, 0.1);
    if (uMode > 1.5) {
        float m = smoothstep(0.02, 0.98, lum(J));
        J = vec3(m);
    } else if (uMode > 0.5) {
        // Amber "fog glasses": suppress blue, which fog scatters the most.
        vec3 tint = vec3(1.0, 0.78, 0.30);
        J = mix(J, tint * lum(J) * 1.3, 0.75);
        edgeColor = vec3(1.0);
    }

    // Edge highlight: outlines of lane markings, vehicles, kerbs. Gradient is divided by t so
    // edges deep in the fog are boosted as much as the dehazed image.
    if (uEdge > 0.0) {
        vec2 o = uTexel * 2.0;
        float gx = lum(texture2D(uCam, vUv + vec2(o.x, 0.0)).rgb) - lum(texture2D(uCam, vUv - vec2(o.x, 0.0)).rgb);
        float gy = lum(texture2D(uCam, vUv + vec2(0.0, o.y)).rgb) - lum(texture2D(uCam, vUv - vec2(0.0, o.y)).rgb);
        float mag = sqrt(gx * gx + gy * gy) / t;
        float lo = mix(0.30, 0.06, uEdge);
        float k = smoothstep(lo, lo * 2.5, mag) * min(uEdge * 1.5, 1.0);
        J = mix(J, edgeColor, k);
    }

    gl_FragColor = vec4(clamp(J, 0.0, 1.0), 1.0);
}
"""
}
