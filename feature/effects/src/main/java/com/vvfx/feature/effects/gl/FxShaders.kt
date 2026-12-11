package com.vvfx.feature.effects.gl

/**
 * GLSL ES 1.00 sources for every FX pass. Effect passes keep the input's alpha so they work both
 * on the opaque main frame and on transparent overlay layers. ES 1.00 is accepted by both GLES 2 and GLES 3 contexts,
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

    /** Primary grade + LUT, shared by the main-clip pass and the overlay pass. */
    private const val GRADE_FUNCTIONS = """
uniform vec2 uSize;
// Inverse transforms, two rows per motion blur sample: sample i maps an output pixel (centred
// coordinates) to the source pixel via (dot(uRows[2i], p), dot(uRows[2i+1], p)).
uniform vec3 uRows[32];
uniform float uSamples;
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

vec3 gradeColor(vec3 c) {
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
  return c;
}
"""

    /**
     * Clip transform + primary grade + LUT + fade. The transform is applied by inverse mapping:
     * each row pair in `uRows` maps an output pixel (centred coordinates) to the source pixel it
     * shows. With motion blur there is one pair per sample across the shutter and the samples
     * are averaged (colour weighted by coverage, then graded once); otherwise `uSamples` is 1.
     *
     * The input is canvas-sized with the source letterboxed in it; `uContentHalf` is half the
     * source's own frame, in input pixels. Alpha is the coverage of that frame (antialiased over
     * about one output pixel, `uScale` being the clip scale) times the input's own alpha (a
     * composition's frame has transparent parts; video is opaque), so the clip's effects only act
     * on the clip and the empty canvas stays black, as with a layer in a compositor. Outside the
     * frame the edge colour is kept so blurs do not pull in black.
     *
     * With `uFlatten` the result is composited onto black straight away (no effects follow);
     * otherwise [FLATTEN] does it after the clip's effects.
     */
    const val GRADE = HEADER + GRADE_FUNCTIONS + """
uniform vec2 uContentHalf;
uniform float uScale;
uniform float uFlatten;
void main() {
  vec3 ph = vec3((vUv - 0.5) * uSize, 1.0);
  vec3 acc = vec3(0.0);
  vec3 first = vec3(0.0);
  float cov = 0.0;
  for (int i = 0; i < 16; i++) {
    if (float(i) >= uSamples) break;
    vec2 s = vec2(dot(uRows[2 * i], ph), dot(uRows[2 * i + 1], ph));
    vec2 inside = uContentHalf - abs(s);
    float c = clamp(min(inside.x, inside.y) * uScale + 0.5, 0.0, 1.0);
    vec2 cs = clamp(s, 0.5 - uContentHalf, uContentHalf - 0.5);
    vec4 src = texture2D(uTex, cs / uSize + 0.5);
    if (i == 0) first = src.rgb;
    float w = c * src.a;
    acc += src.rgb * w;
    cov += w;
  }
  vec3 g = gradeColor(cov > 0.0001 ? acc / cov : first);
  float a = cov / uSamples * uOpacity;
  if (uFlatten > 0.5) {
    gl_FragColor = vec4(g * a, 1.0);
  } else {
    gl_FragColor = vec4(g, a);
  }
}
"""

    /** Composites a straight-alpha layer onto black: the main clip after its effects. */
    const val FLATTEN = HEADER + """
void main() {
  vec4 c = texture2D(uTex, vUv);
  gl_FragColor = vec4(c.rgb * c.a, 1.0);
}
"""

    /**
     * Overlay video, step 1: samples the decoder's external texture, fits it into the canvas
     * (`uFitHalf` is half its fitted size in pixels), applies its transform (averaged over the
     * shutter samples with motion blur, as in [GRADE]) and grade, and writes it onto a
     * transparent layer. Alpha is coverage only (antialiased over about one output pixel);
     * outside the frame the edge colour is kept so later blurs do not pull in black.
     * Opacity and the blend mode are applied by [BLEND].
     */
    const val PLACE_OES = """#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uSt;
uniform vec2 uFitHalf;
uniform float uScale;
""" + GRADE_FUNCTIONS + """
void main() {
  vec3 ph = vec3((vUv - 0.5) * uSize, 1.0);
  vec3 acc = vec3(0.0);
  vec3 first = vec3(0.0);
  float cov = 0.0;
  for (int i = 0; i < 16; i++) {
    if (float(i) >= uSamples) break;
    vec2 s = vec2(dot(uRows[2 * i], ph), dot(uRows[2 * i + 1], ph));
    vec2 uv = s / (2.0 * uFitHalf) + 0.5;
    vec2 inside = (0.5 - abs(uv - 0.5)) * 2.0 * uFitHalf * uScale;
    float c = clamp(min(inside.x, inside.y) + 0.5, 0.0, 1.0);
    vec2 st = (uSt * vec4(clamp(uv, 0.0, 1.0), 0.0, 1.0)).xy;
    vec3 col = texture2D(uTex, st).rgb;
    if (i == 0) first = col;
    acc += col * c;
    cov += c;
  }
  gl_FragColor = vec4(gradeColor(cov > 0.0001 ? acc / cov : first), cov / uSamples);
}
"""

    /**
     * Overlay video, step 2: blends the layer (`uLayer`, straight alpha) over the frame below,
     * which is opaque at the top level and may be transparent inside a composition (straight
     * alpha too). `uMode` is [com.vvfx.core.model.BlendMode.ordinal]; the blend mode only acts
     * where there is something below, as in a compositor.
     */
    const val BLEND = HEADER + """
uniform sampler2D uLayer;
uniform float uOpacity;
uniform float uMode;

vec3 softLight(vec3 b, vec3 s) {
  vec3 d = mix(((16.0 * b - 12.0) * b + 4.0) * b, sqrt(b), step(0.25, b));
  return mix(b - (1.0 - 2.0 * s) * b * (1.0 - b), b + (2.0 * s - 1.0) * (d - b), step(0.5, s));
}

vec3 blendColor(vec3 b, vec3 s) {
  if (uMode < 0.5) return s;
  if (uMode < 1.5) return 1.0 - (1.0 - b) * (1.0 - s);
  if (uMode < 2.5) return b * s;
  if (uMode < 3.5) return mix(2.0 * b * s, 1.0 - 2.0 * (1.0 - b) * (1.0 - s), step(0.5, b));
  if (uMode < 4.5) return min(b + s, 1.0);
  if (uMode < 5.5) return max(b, s);
  if (uMode < 6.5) return min(b, s);
  if (uMode < 7.5) return abs(b - s);
  return softLight(b, s);
}

void main() {
  vec4 base = texture2D(uTex, vUv);
  vec4 layer = texture2D(uLayer, vUv);
  float a = clamp(layer.a * uOpacity, 0.0, 1.0);
  float ab = clamp(base.a, 0.0, 1.0);
  vec3 b = clamp(base.rgb, 0.0, 1.0);
  vec3 s = clamp(layer.rgb, 0.0, 1.0);
  vec3 mixed = mix(s, blendColor(b, s), ab);
  float ao = a + ab * (1.0 - a);
  vec3 premul = a * mixed + (1.0 - a) * ab * b;
  gl_FragColor = vec4(ao > 0.0001 ? premul / ao : b, ao);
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
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  vec3 n = texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb;
  vec3 s = texture2D(uTex, vUv - vec2(0.0, uTexel.y)).rgb;
  vec3 e = texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb;
  vec3 w = texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb;
  vec3 blur = (n + s + e + w) * 0.25;
  gl_FragColor = vec4(clamp(c + (c - blur) * uAmount * 2.0, 0.0, 1.0), src.a);
}
"""

    const val VIGNETTE = HEADER + """
uniform vec2 uSize;
uniform float uAmount;
uniform float uRadius;
uniform float uSoftness;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  vec2 aspect = vec2(uSize.x / uSize.y, 1.0);
  float dist = length((vUv - 0.5) * aspect) / length(0.5 * aspect);
  float v = 1.0 - smoothstep(uRadius - uSoftness, uRadius, dist);
  gl_FragColor = vec4(c * mix(1.0, v, uAmount), src.a);
}
"""

    const val GRAIN = HEADER + HASH + """
uniform vec2 uSize;
uniform float uAmount;
uniform float uGrainSize;
uniform float uTime;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  vec2 cell = floor(vUv * uSize / uGrainSize);
  float t = floor(uTime * 24.0);
  float n = hash(cell + vec2(t * 17.13, t * 31.71)) - 0.5;
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  float response = 1.0 - abs(l - 0.5) * 1.2;
  gl_FragColor = vec4(clamp(c + n * uAmount * response, 0.0, 1.0), src.a);
}
"""

    const val CHROMATIC = HEADER + """
uniform float uAmount;
void main() {
  vec2 d = (vUv - 0.5) * uAmount * 0.02;
  float r = texture2D(uTex, vUv + d).r;
  vec4 mid = texture2D(uTex, vUv);
  float b = texture2D(uTex, vUv - d).b;
  gl_FragColor = vec4(r, mid.g, b, mid.a);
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
  vec4 mid = texture2D(uTex, uv);
  float cb = texture2D(uTex, uv - vec2(split, 0.0)).b;
  gl_FragColor = vec4(cr, mid.g, cb, mid.a);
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
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  gl_FragColor = vec4(mix(c, 1.0 - c, uMix), src.a);
}
"""

    const val MONO = HEADER + """
uniform float uAmount;
uniform float uTint;
uniform vec3 uTintColor;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  vec3 mono = mix(vec3(l), clamp(l * uTintColor * 1.35, 0.0, 1.0), uTint);
  gl_FragColor = vec4(mix(c, mono, uAmount), src.a);
}
"""

    /** Glow stage 1: keeps only what is brighter than the threshold. */
    const val BRIGHT_PASS = HEADER + """
uniform float uThreshold;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  vec3 b = max(c - uThreshold, 0.0) / max(1.0 - uThreshold, 0.001);
  gl_FragColor = vec4(b, src.a);
}
"""

    /** Glow stage 4: screen-adds the blurred highlights onto the original. */
    const val GLOW_COMBINE = HEADER + """
uniform sampler2D uGlow;
uniform float uIntensity;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = src.rgb;
  vec3 g = texture2D(uGlow, vUv).rgb * uIntensity;
  gl_FragColor = vec4(1.0 - (1.0 - c) * (1.0 - clamp(g, 0.0, 1.0)), src.a);
}
"""

    /**
     * Composites a premultiplied text bitmap (uploaded top-row-first, hence the flip) over the
     * frame, which is straight alpha (opaque at the top level).
     */
    const val OVERLAY = HEADER + """
uniform sampler2D uOverlay;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec4 o = texture2D(uOverlay, vec2(vUv.x, 1.0 - vUv.y));
  float ab = clamp(src.a, 0.0, 1.0);
  float ao = o.a + ab * (1.0 - o.a);
  vec3 premul = o.rgb + src.rgb * ab * (1.0 - o.a);
  gl_FragColor = vec4(ao > 0.0001 ? premul / ao : src.rgb, ao);
}
"""

    // region Frame blending -------------------------------------------------------------------------
    //
    // A retimed clip's output time falls between two source frames, A (at or before) and B (after).
    // Both are first drawn letterboxed into canvas-sized textures by FIT_OES, exactly where the main
    // clip's Presentation puts its frames, so the grade pass reads them like a normal input.
    // Frame mix cross-fades A and B. Pixel motion estimates how each block moved from A to B
    // (block matching on 1/16 then 1/8 size luma, coarse to fine) and moves both frames along that
    // motion to the in-between time before mixing.

    /** Draws a decoder frame letterboxed into the canvas, edges extended (only the content is ever read). */
    const val FIT_OES = """#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uSt;
uniform vec2 uSize;
uniform vec2 uFitHalf;
void main() {
  vec2 uv = (vUv - 0.5) * uSize / (2.0 * uFitHalf) + 0.5;
  vec2 st = (uSt * vec4(clamp(uv, 0.0, 1.0), 0.0, 1.0)).xy;
  gl_FragColor = vec4(texture2D(uTex, st).rgb, 1.0);
}
"""

    /** Frame mix: cross-fade from A (`uTex`) to B by `uWeight`. */
    const val FRAME_MIX = HEADER + """
uniform sampler2D uTexB;
uniform float uWeight;
void main() {
  gl_FragColor = mix(texture2D(uTex, vUv), texture2D(uTexB, vUv), uWeight);
}
"""

    /**
     * Luma of A and B averaged over 8x8 canvas pixels, into R and G. The 16 bilinear taps sit on
     * texel corners, so each averages a 2x2 group and together they cover the whole block.
     */
    const val LUMA_DOWN = HEADER + """
uniform sampler2D uTexB;
uniform vec2 uTexel;
void main() {
  vec3 w = vec3(0.299, 0.587, 0.114);
  float a = 0.0;
  float b = 0.0;
  for (int y = 0; y < 4; y++) {
    for (int x = 0; x < 4; x++) {
      vec2 uv = vUv + (vec2(float(x), float(y)) * 2.0 - 3.0) * uTexel;
      a += dot(texture2D(uTex, uv).rgb, w);
      b += dot(texture2D(uTexB, uv).rgb, w);
    }
  }
  gl_FragColor = vec4(a / 16.0, b / 16.0, 0.0, 1.0);
}
"""

    /** Motion is stored as 0.5 + flow / (2 * range), flow in 1/8-size pixels. */
    private const val FLOW_RANGE = "16.0"

    /**
     * Block matching on the luma pair (A in R, B in G) at one pyramid level: tries every
     * displacement within the radius around the starting guess (the coarser level's result, or
     * none) and keeps the one whose 3x3 patches agree best. The search is symmetric (A moved back
     * by half, B forward by half) so the result describes motion through the pixel at the
     * in-between time, which is where the warp uses it. Small motions win ties.
     */
    private fun flowSource(radius: Int): String = HEADER + """
uniform vec2 uTexel;
uniform sampler2D uInit;
uniform float uUseInit;
uniform float uLevelScale;
const float RANGE = $FLOW_RANGE;
float cost(vec2 d) {
  float s = 0.0;
  for (int y = -1; y <= 1; y++) {
    for (int x = -1; x <= 1; x++) {
      vec2 o = vec2(float(x), float(y));
      float a = texture2D(uTex, vUv + (o - 0.5 * d) * uTexel).r;
      float b = texture2D(uTex, vUv + (o + 0.5 * d) * uTexel).g;
      s += abs(a - b);
    }
  }
  return s;
}
void main() {
  vec2 base = vec2(0.0);
  if (uUseInit > 0.5) {
    base = floor((texture2D(uInit, vUv).rg - 0.5) * (2.0 * RANGE) / uLevelScale + 0.5);
  }
  vec2 best = base;
  float bestCost = 1.0e9;
  for (int y = -$radius; y <= $radius; y++) {
    for (int x = -$radius; x <= $radius; x++) {
      vec2 d = base + vec2(float(x), float(y));
      float c = cost(d) + 0.01 * length(d);
      if (c < bestCost) {
        bestCost = c;
        best = d;
      }
    }
  }
  gl_FragColor = vec4(clamp(best * uLevelScale / (2.0 * RANGE) + 0.5, 0.0, 1.0), 0.0, 1.0);
}
"""

    /** Coarse search on 1/16-size luma: +-4 pixels there is +-64 canvas pixels at 1080p. */
    val FLOW_COARSE = flowSource(4)

    /** Refinement on 1/8-size luma around the coarse result. */
    val FLOW_FINE = flowSource(2)

    /** Light 3x3 smoothing of the motion field so the warp has no block edges. */
    const val FLOW_SMOOTH = HEADER + """
uniform vec2 uTexel;
void main() {
  vec2 acc = vec2(0.0);
  for (int y = -1; y <= 1; y++) {
    for (int x = -1; x <= 1; x++) {
      float w = (2.0 - abs(float(x))) * (2.0 - abs(float(y)));
      acc += texture2D(uTex, vUv + vec2(float(x), float(y)) * uTexel).rg * w;
    }
  }
  gl_FragColor = vec4(acc / 16.0, 0.0, 1.0);
}
"""

    /**
     * Pixel motion: A is moved forward and B back along the motion to the in-between time, then
     * mixed. Where the two moved frames still disagree (something appears, disappears or the motion
     * guess is wrong) it falls back to the plain cross-fade, which ghosts instead of tearing.
     */
    const val FRAME_WARP = HEADER + """
uniform sampler2D uTexB;
uniform sampler2D uFlow;
uniform float uWeight;
uniform vec2 uFlowScale;
const float RANGE = $FLOW_RANGE;
void main() {
  vec2 f = (texture2D(uFlow, vUv).rg - 0.5) * (2.0 * RANGE) * uFlowScale;
  vec3 a = texture2D(uTex, vUv - uWeight * f).rgb;
  vec3 b = texture2D(uTexB, vUv + (1.0 - uWeight) * f).rgb;
  vec3 plain = mix(texture2D(uTex, vUv).rgb, texture2D(uTexB, vUv).rgb, uWeight);
  float miss = smoothstep(0.06, 0.2, length(a - b));
  gl_FragColor = vec4(mix(mix(a, b, uWeight), plain, miss), 1.0);
}
"""

    // endregion

    /** Every fragment shader, for offline validation. */
    val all: Map<String, String>
        get() = mapOf(
            "copy" to COPY, "grade" to GRADE, "blur" to BLUR, "sharpen" to SHARPEN, "vignette" to VIGNETTE,
            "grain" to GRAIN, "chromatic" to CHROMATIC, "pixelate" to PIXELATE, "glitch" to GLITCH,
            "mirror" to MIRROR, "invert" to INVERT, "mono" to MONO, "bright" to BRIGHT_PASS,
            "glow_combine" to GLOW_COMBINE, "overlay" to OVERLAY, "place_oes" to PLACE_OES, "blend" to BLEND, "flatten" to FLATTEN,
            "fit_oes" to FIT_OES, "frame_mix" to FRAME_MIX, "luma_down" to LUMA_DOWN, "flow_coarse" to FLOW_COARSE,
            "flow_fine" to FLOW_FINE, "flow_smooth" to FLOW_SMOOTH, "frame_warp" to FRAME_WARP,
        )
}
