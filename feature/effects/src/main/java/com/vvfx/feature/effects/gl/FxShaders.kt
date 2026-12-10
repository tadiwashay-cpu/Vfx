package com.vvfx.feature.effects.gl

/**
 * GLSL ES 1.00 sources for every FX pass. ES 1.00 is accepted by both GLES 2 and GLES 3 contexts,
 * which matters because Media3 picks the context version per device.
 *
 * Conventions: `vUv` is (0,0) at the bottom-left of the frame; `uTex` is the pass input.
 */
internal object FxShaders {

    const val VERTEX = """
attribute vec4 aPosition;
varying vec2 vUv;
void main() {
  gl_Position = aPosition;
  vUv = aPosition.xy * 0.5 + 0.5;
}
"""

    private const val HEADER = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform sampler2D uTex;
"""

    private const val HASH = """
float hash(vec2 p) {
  return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
}
"""

    /** Copies the input unchanged. */
    const val COPY = HEADER + """
void main() {
  gl_FragColor = texture2D(uTex, vUv);
}
"""

    /**
     * Clip transform + primary grade + LUT + fade. The transform is applied by inverse mapping:
     * `uInv` maps an output pixel (centred coordinates) to the source pixel it shows.
     */
    const val GRADE = HEADER + """
uniform vec2 uSize;
uniform mat3 uInv;
uniform float uOpacity;
uniform float uExposure;
uniform vec3 uWb;
uniform vec3 uLift;
uniform vec3 uInvGamma;
uniform vec3 uGain;
uniform float uContrast;
uniform float uSaturation;
uniform mat3 uHue;
uniform sampler2D uLut;
uniform float uLutSize;
uniform float uLutMix;

vec3 applyLut(vec3 c) {
  float n = uLutSize;
  float b = clamp(c.b, 0.0, 1.0) * (n - 1.0);
  float b0 = floor(b);
  float b1 = min(b0 + 1.0, n - 1.0);
  float fb = b - b0;
  float x = clamp(c.r, 0.0, 1.0) * (n - 1.0) + 0.5;
  float y = (clamp(c.g, 0.0, 1.0) * (n - 1.0) + 0.5) / n;
  vec2 uv0 = vec2((b0 * n + x) / (n * n), y);
  vec2 uv1 = vec2((b1 * n + x) / (n * n), y);
  return mix(texture2D(uLut, uv0).rgb, texture2D(uLut, uv1).rgb, fb);
}

void main() {
  vec2 p = (vUv - 0.5) * uSize;
  vec2 s = (uInv * vec3(p, 1.0)).xy;
  vec2 uv = s / uSize + 0.5;
  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
    return;
  }
  vec3 c = texture2D(uTex, uv).rgb;
  c *= uExposure;
  c *= uWb;
  c = c + uLift * (1.0 - c);
  c = pow(max(uGain * c, vec3(0.0)), uInvGamma);
  c = (c - 0.5) * uContrast + 0.5;
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  c = mix(vec3(l), c, uSaturation);
  c = clamp(uHue * c, 0.0, 1.0);
  if (uLutMix > 0.0) {
    c = mix(c, applyLut(c), uLutMix);
  }
  gl_FragColor = vec4(c * uOpacity, 1.0);
}
"""

    /** 13-tap separable Gaussian; `uStep` is the UV distance between taps along one axis. */
    const val BLUR = HEADER + """
uniform vec2 uStep;
void main() {
  vec4 sum = vec4(0.0);
  float wsum = 0.0;
  for (int i = -6; i <= 6; i++) {
    float fi = float(i);
    float w = exp(-0.5 * fi * fi / 9.0);
    sum += texture2D(uTex, vUv + uStep * fi) * w;
    wsum += w;
  }
  gl_FragColor = sum / wsum;
}
"""

    const val SHARPEN = HEADER + """
uniform vec2 uTexel;
uniform float uAmount;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec3 n = texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb;
  vec3 s = texture2D(uTex, vUv - vec2(0.0, uTexel.y)).rgb;
  vec3 e = texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb;
  vec3 w = texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb;
  vec3 blur = (n + s + e + w) * 0.25;
  gl_FragColor = vec4(clamp(c + (c - blur) * uAmount * 2.0, 0.0, 1.0), 1.0);
}
"""

    const val VIGNETTE = HEADER + """
uniform vec2 uSize;
uniform float uAmount;
uniform float uRadius;
uniform float uSoftness;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec2 aspect = vec2(uSize.x / uSize.y, 1.0);
  float dist = length((vUv - 0.5) * aspect) / length(0.5 * aspect);
  float v = 1.0 - smoothstep(uRadius - uSoftness, uRadius, dist);
  gl_FragColor = vec4(c * mix(1.0, v, uAmount), 1.0);
}
"""

    const val GRAIN = HEADER + HASH + """
uniform vec2 uSize;
uniform float uAmount;
uniform float uGrainSize;
uniform float uTime;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec2 cell = floor(vUv * uSize / uGrainSize);
  float t = floor(uTime * 24.0);
  float n = hash(cell + vec2(t * 17.13, t * 31.71)) - 0.5;
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  float response = 1.0 - abs(l - 0.5) * 1.2;
  gl_FragColor = vec4(clamp(c + n * uAmount * response, 0.0, 1.0), 1.0);
}
"""

    const val CHROMATIC = HEADER + """
uniform float uAmount;
void main() {
  vec2 d = (vUv - 0.5) * uAmount * 0.02;
  float r = texture2D(uTex, vUv + d).r;
  float g = texture2D(uTex, vUv).g;
  float b = texture2D(uTex, vUv - d).b;
  gl_FragColor = vec4(r, g, b, 1.0);
}
"""

    const val PIXELATE = HEADER + """
uniform vec2 uSize;
uniform float uCell;
void main() {
  vec2 cell = vec2(uCell);
  vec2 uv = (floor(vUv * uSize / cell) + 0.5) * cell / uSize;
  gl_FragColor = texture2D(uTex, clamp(uv, 0.0, 1.0));
}
"""

    const val GLITCH = HEADER + HASH + """
uniform float uAmount;
uniform float uSpeed;
uniform float uTime;
void main() {
  float t = floor(uTime * 12.0 * uSpeed);
  float band = floor(vUv.y * 24.0);
  float r = hash(vec2(band, t));
  float shift = 0.0;
  if (r > 1.0 - uAmount * 0.6) {
    shift = (hash(vec2(t, band + 3.0)) - 0.5) * 0.15 * uAmount;
  }
  vec2 uv = vec2(fract(vUv.x + shift), vUv.y);
  float split = uAmount * 0.012 * (hash(vec2(t, 7.0)) - 0.5) * 2.0;
  float cr = texture2D(uTex, uv + vec2(split, 0.0)).r;
  float cg = texture2D(uTex, uv).g;
  float cb = texture2D(uTex, uv - vec2(split, 0.0)).b;
  gl_FragColor = vec4(cr, cg, cb, 1.0);
}
"""

    /** Mode 0: left half mirrored to the right, 1: right to left, 2: top to bottom, 3: quad. */
    const val MIRROR = HEADER + """
uniform float uMode;
void main() {
  vec2 uv = vUv;
  if (uMode < 0.5) {
    if (uv.x > 0.5) uv.x = 1.0 - uv.x;
  } else if (uMode < 1.5) {
    if (uv.x < 0.5) uv.x = 1.0 - uv.x;
  } else if (uMode < 2.5) {
    if (uv.y < 0.5) uv.y = 1.0 - uv.y;
  } else {
    if (uv.x > 0.5) uv.x = 1.0 - uv.x;
    if (uv.y < 0.5) uv.y = 1.0 - uv.y;
  }
  gl_FragColor = texture2D(uTex, uv);
}
"""

    const val INVERT = HEADER + """
uniform float uMix;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  gl_FragColor = vec4(mix(c, 1.0 - c, uMix), 1.0);
}
"""

    const val MONO = HEADER + """
uniform float uAmount;
uniform float uTint;
uniform vec3 uTintColor;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  vec3 mono = mix(vec3(l), clamp(l * uTintColor * 1.35, 0.0, 1.0), uTint);
  gl_FragColor = vec4(mix(c, mono, uAmount), 1.0);
}
"""

    /** Glow stage 1: keeps only what is brighter than the threshold. */
    const val BRIGHT_PASS = HEADER + """
uniform float uThreshold;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec3 b = max(c - uThreshold, 0.0) / max(1.0 - uThreshold, 0.001);
  gl_FragColor = vec4(b, 1.0);
}
"""

    /** Glow stage 4: screen-adds the blurred highlights onto the original. */
    const val GLOW_COMBINE = HEADER + """
uniform sampler2D uGlow;
uniform float uIntensity;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec3 g = texture2D(uGlow, vUv).rgb * uIntensity;
  gl_FragColor = vec4(1.0 - (1.0 - c) * (1.0 - clamp(g, 0.0, 1.0)), 1.0);
}
"""

    /** Composites a premultiplied text bitmap (uploaded top-row-first, hence the flip). */
    const val OVERLAY = HEADER + """
uniform sampler2D uOverlay;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec4 o = texture2D(uOverlay, vec2(vUv.x, 1.0 - vUv.y));
  gl_FragColor = vec4(c * (1.0 - o.a) + o.rgb, 1.0);
}
"""

    /** Every fragment shader, for offline validation. */
    val all: Map<String, String>
        get() = mapOf(
            "copy" to COPY, "grade" to GRADE, "blur" to BLUR, "sharpen" to SHARPEN, "vignette" to VIGNETTE,
            "grain" to GRAIN, "chromatic" to CHROMATIC, "pixelate" to PIXELATE, "glitch" to GLITCH,
            "mirror" to MIRROR, "invert" to INVERT, "mono" to MONO, "bright" to BRIGHT_PASS,
            "glow_combine" to GLOW_COMBINE, "overlay" to OVERLAY,
        )
}
