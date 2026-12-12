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
     *
     * With `uMaskOn` the clip's masks ([MASK], drawn over its own frame with y up) scale the
     * coverage of each sample, so the clip's effects see the cut-out clip.
     */
    const val GRADE = HEADER + GRADE_FUNCTIONS + """
uniform vec2 uContentHalf;
uniform float uScale;
uniform float uFlatten;
uniform sampler2D uMask;
uniform float uMaskOn;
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
    if (uMaskOn > 0.5) c *= texture2D(uMask, s / (2.0 * uContentHalf) + 0.5).r;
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
     * Opacity and the blend mode are applied by [BLEND]. Masks scale the coverage as in [GRADE].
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
uniform sampler2D uMask;
uniform float uMaskOn;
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
    if (uMaskOn > 0.5) c *= texture2D(uMask, uv).r;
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

    /**
     * One mask of a layer, drawn over the layer's own frame (vUv is the layer's 0..1 frame, y up)
     * and combined with the masks above it, read from `uTex` (unless `uFirst`, when they start
     * from `uStart`). The result is in every channel.
     *
     * The path is `uCount` straight segments (`uSeg`: ax, ay, bx, by in reference pixels of the
     * layer, y up); `uRef` is the layer's size in those pixels. Inside is decided even-odd, the
     * edge is softened over `uFeather` pixels centred on it and moved out by `uExpand`. Outside
     * `uBounds` (left, bottom, right, top, already grown by feather and expansion) the mask is
     * empty, which skips the segment loop for most of a small mask's frame.
     * `uMode` is [com.vvfx.core.model.MaskMode.ordinal].
     */
    const val MASK = HEADER + """
uniform vec4 uSeg[96];
uniform float uCount;
uniform vec2 uRef;
uniform vec4 uBounds;
uniform float uMode;
uniform float uInvert;
uniform float uOpacity;
uniform float uFeather;
uniform float uExpand;
uniform float uFirst;
uniform float uStart;
void main() {
  vec2 p = vUv * uRef;
  float m = 0.0;
  if (p.x >= uBounds.x && p.y >= uBounds.y && p.x <= uBounds.z && p.y <= uBounds.w) {
    bool inside = false;
    float best = 1.0e9;
    for (int i = 0; i < 96; i++) {
      if (float(i) >= uCount) break;
      vec4 sg = uSeg[i];
      vec2 a = sg.xy;
      vec2 b = sg.zw;
      if ((a.y > p.y) != (b.y > p.y)) {
        float x = (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x;
        if (p.x < x) inside = !inside;
      }
      vec2 ab = b - a;
      float len2 = dot(ab, ab);
      float t = len2 > 0.0 ? clamp(dot(p - a, ab) / len2, 0.0, 1.0) : 0.0;
      best = min(best, length(p - (a + ab * t)));
    }
    float sd = (inside ? best : -best) + uExpand;
    float f = max(uFeather, 1.0);
    m = smoothstep(-0.5 * f, 0.5 * f, sd);
  }
  if (uInvert > 0.5) m = 1.0 - m;
  m *= uOpacity;
  float acc = uFirst > 0.5 ? uStart : texture2D(uTex, vUv).r;
  float r;
  if (uMode < 1.5) r = min(1.0, acc + m);
  else if (uMode < 2.5) r = max(0.0, acc - m);
  else if (uMode < 3.5) r = acc * m;
  else if (uMode < 4.5) r = max(acc, m);
  else if (uMode < 5.5) r = min(acc, m);
  else r = abs(acc - m);
  gl_FragColor = vec4(r, r, r, 1.0);
}
"""

    /** An adjustment layer's masks: the frame before it (`uTex`) where the mask is empty, after it (`uAfter`) where full. */
    const val MASK_MIX = HEADER + """
uniform sampler2D uAfter;
uniform sampler2D uMask;
void main() {
  vec4 before = texture2D(uTex, vUv);
  vec4 after = texture2D(uAfter, vUv);
  gl_FragColor = mix(before, after, texture2D(uMask, vUv).r);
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

    // region v_ effects ------------------------------------------------------------------------------

    /**
     * v_Shake, v_Twitch, v_BlurMoCurves and v_Flicker: each output pixel averages up to 8 shutter
     * samples (with 3 more blended between each pair, so streaks are smooth), each mapped back to the source by its own inverse transform (per colour channel
     * when the channels shake apart). Positions are in reference pixels: `uRef` is the frame size
     * with its short side at 1080. Rows: sample i, channel c at uRows[(i*3+c)*2] and [+1], then a
     * copy of the last sample.
     */
    const val WARP = HEADER + """
uniform vec2 uRef;
uniform vec3 uRows[54];
uniform float uSamples;
uniform float uSplit;
uniform float uWrap;
uniform vec3 uGain;
uniform vec3 uTint;
uniform float uTintMix;

vec4 tap(vec2 uv) {
  vec2 w = uv;
  if (uWrap > 1.5) {
    w = 1.0 - abs(mod(uv, 2.0) - 1.0);
  } else if (uWrap > 0.5) {
    w = fract(uv);
  }
  vec4 c = texture2D(uTex, clamp(w, 0.0, 1.0));
  if (uWrap < 0.5) {
    vec2 inside = step(vec2(0.0), uv) * step(uv, vec2(1.0));
    c.a *= inside.x * inside.y;
  }
  return c;
}

vec4 sampleRows(vec3 r0, vec3 r1, vec3 r2, vec3 r3, vec3 r4, vec3 r5, vec3 p) {
  vec4 c = tap(vec2(dot(r0, p), dot(r1, p)) / uRef + 0.5);
  if (uSplit > 0.5) {
    vec4 g = tap(vec2(dot(r2, p), dot(r3, p)) / uRef + 0.5);
    vec4 b = tap(vec2(dot(r4, p), dot(r5, p)) / uRef + 0.5);
    c = vec4(c.r, g.g, b.b, max(c.a, max(g.a, b.a)));
  }
  return c;
}

void main() {
  vec3 p = vec3((vUv - 0.5) * uRef, 1.0);
  vec3 acc = vec3(0.0);
  float cov = 0.0;
  float n = 0.0;
  vec3 first = vec3(0.0);
  for (int i = 0; i < 8; i++) {
    if (float(i) >= uSamples) break;
    // Sample i blended toward sample i + 1 (the rows are padded with a copy of the last).
    float steps = float(i + 1) >= uSamples ? 1.0 : 4.0;
    for (int k = 0; k < 4; k++) {
      if (float(k) >= steps) break;
      float f = float(k) * 0.25;
      vec4 c = sampleRows(
        mix(uRows[i * 6], uRows[i * 6 + 6], f), mix(uRows[i * 6 + 1], uRows[i * 6 + 7], f),
        mix(uRows[i * 6 + 2], uRows[i * 6 + 8], f), mix(uRows[i * 6 + 3], uRows[i * 6 + 9], f),
        mix(uRows[i * 6 + 4], uRows[i * 6 + 10], f), mix(uRows[i * 6 + 5], uRows[i * 6 + 11], f), p);
      if (n < 0.5) first = c.rgb;
      acc += c.rgb * c.a;
      cov += c.a;
      n += 1.0;
    }
  }
  vec3 col = cov > 0.0001 ? acc / cov : first;
  col *= uGain;
  float l = dot(col, vec3(0.299, 0.587, 0.114));
  col = mix(col, l * uTint * 1.3, uTintMix);
  gl_FragColor = vec4(col, cov / n);
}
"""

    /**
     * v_LensBlur: a camera-lens blur. 64 taps on a golden-angle spiral fill a disc, or a polygon
     * iris with `uSides` blades; taps are averaged in a gamma-raised space and bright ones are
     * boosted, so highlights bloom into bokeh shapes the way they do through a real lens.
     */
    const val LENS_BLUR = HEADER + """
uniform vec2 uTexel;
uniform float uRadius;
uniform float uSides;
uniform float uRot;
uniform float uGamma;
uniform float uBoost;
uniform float uThreshold;
uniform float uMix;
void main() {
  vec4 orig = texture2D(uTex, vUv);
  vec3 acc = vec3(0.0);
  float wsum = 0.0;
  float alpha = 0.0;
  float seg = 6.2831853 / max(uSides, 3.0);
  for (int i = 0; i < 64; i++) {
    float fi = float(i) + 0.5;
    float r = sqrt(fi / 64.0);
    float a = fi * 2.3999632;
    if (uSides >= 3.0) {
      float k = mod(a - uRot, seg) - seg * 0.5;
      r *= cos(seg * 0.5) / cos(k);
    }
    vec2 d = vec2(cos(a), sin(a)) * r * uRadius * uTexel;
    vec4 s = texture2D(uTex, vUv + d);
    vec3 lin = pow(max(s.rgb, 0.0), vec3(uGamma));
    float l = dot(s.rgb, vec3(0.299, 0.587, 0.114));
    float w = 1.0 + uBoost * smoothstep(uThreshold, 1.0, l);
    acc += lin * w;
    wsum += w;
    alpha += s.a;
  }
  vec3 c = pow(acc / wsum, vec3(1.0 / uGamma));
  gl_FragColor = mix(vec4(c, alpha / 64.0), orig, uMix);
}
"""

    /** v_FilmGlow stage 1: bright parts, desaturated and scaled per channel. */
    const val GLOW_PREP = HEADER + """
uniform float uThreshold;
uniform float uDesat;
uniform vec3 uScale;
void main() {
  vec4 src = texture2D(uTex, vUv);
  float l = dot(src.rgb, vec3(0.299, 0.587, 0.114));
  float k = smoothstep(uThreshold, min(uThreshold + 0.25, 1.0), l);
  vec3 c = mix(src.rgb, vec3(l), uDesat) * k * uScale;
  gl_FragColor = vec4(c, src.a);
}
"""

    /** v_FilmGlow stage 3: a tight and a wide glow, put back by screen, add or normal. */
    const val FILM_GLOW_COMBINE = HEADER + """
uniform sampler2D uGlow;
uniform sampler2D uGlowWide;
uniform float uIntensity;
uniform float uMode;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 g = (texture2D(uGlow, vUv).rgb * 0.55 + texture2D(uGlowWide, vUv).rgb * 0.45) * uIntensity;
  vec3 c;
  if (uMode > 1.5) {
    c = mix(src.rgb, clamp(g, 0.0, 1.0), clamp(max(g.r, max(g.g, g.b)), 0.0, 1.0));
  } else if (uMode > 0.5) {
    c = src.rgb + g;
  } else {
    c = 1.0 - (1.0 - src.rgb) * (1.0 - clamp(g, 0.0, 1.0));
  }
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
}
"""

    /**
     * v_Sharpen: detail bands from three blurs (tiny, small, medium, large), each scaled, ignored
     * below the edge threshold, then split into luma and chroma parts.
     */
    const val DETAIL_SHARPEN = HEADER + """
uniform sampler2D uB1;
uniform sampler2D uB2;
uniform sampler2D uB3;
uniform vec4 uBands;
uniform float uAmount;
uniform float uEdge;
uniform float uLuma;
uniform float uChroma;
vec3 gate(vec3 d) {
  float m = max(abs(d.r), max(abs(d.g), abs(d.b)));
  return d * smoothstep(uEdge * 0.5, uEdge, m);
}
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 b1 = texture2D(uB1, vUv).rgb;
  vec3 b2 = texture2D(uB2, vUv).rgb;
  vec3 b3 = texture2D(uB3, vUv).rgb;
  vec3 d = gate(src.rgb - b1) * uBands.x + gate(b1 - b2) * uBands.y + gate(b2 - b3) * uBands.z;
  d += gate(b3 - (b1 + b2 + b3) / 3.0) * uBands.w;
  float dl = dot(d, vec3(0.299, 0.587, 0.114));
  vec3 detail = vec3(dl) * uLuma + (d - vec3(dl)) * uChroma;
  gl_FragColor = vec4(clamp(src.rgb + detail * uAmount, 0.0, 1.0), src.a);
}
"""

    /** Unsharp Mask: adds back the difference from a blur where it beats the threshold. */
    const val UNSHARP = HEADER + """
uniform sampler2D uBlur;
uniform float uAmount;
uniform float uThreshold;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 d = src.rgb - texture2D(uBlur, vUv).rgb;
  float m = abs(dot(d, vec3(0.299, 0.587, 0.114)));
  float k = uThreshold <= 0.0 ? 1.0 : step(uThreshold, m);
  gl_FragColor = vec4(clamp(src.rgb + d * uAmount * k, 0.0, 1.0), src.a);
}
"""

    /**
     * Brightness & Contrast: brightness bends the curve (black and white stay put, like the
     * modern After Effects version), contrast steepens it about mid-grey.
     */
    const val BRIGHTNESS_CONTRAST = HEADER + """
uniform float uBrightness;
uniform float uContrast;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = clamp(src.rgb, 0.0, 1.0);
  if (uBrightness > 0.0) {
    c = 1.0 - pow(1.0 - c, vec3(1.0 + uBrightness));
  } else {
    c = pow(c, vec3(1.0 - uBrightness));
  }
  c = (c - 0.5) * uContrast + 0.5;
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
}
"""

    /** Exposure: stops of gain, then offset, then gamma correction. */
    const val EXPOSURE = HEADER + """
uniform float uGain;
uniform float uOffset;
uniform float uInvGamma;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = max(src.rgb * uGain + uOffset, 0.0);
  gl_FragColor = vec4(clamp(pow(c, vec3(uInvGamma)), 0.0, 1.0), src.a);
}
"""

    // endregion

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
     * Pixel motion, the way a retiming plug-in builds in-between frames: A is moved forward and B
     * back along the motion to the in-between time, then mixed by time. The motion is looked up
     * once more where the pixel was at that time, so fast-moving edges land in place. Where the
     * two moved frames still disagree (something is uncovered or hidden) the frame nearer in time
     * wins on its own, which stretches slightly instead of showing a double image.
     *
     * `uBlur` > 0 adds motion blur: the same in-between frame is built at twelve times across the
     * shutter (in A-to-B units) and averaged, so the blur follows each pixel's own motion.
     */
    const val FRAME_WARP = HEADER + """
uniform sampler2D uTexB;
uniform sampler2D uFlow;
uniform float uWeight;
uniform vec2 uFlowScale;
uniform float uBlur;
const float RANGE = $FLOW_RANGE;

vec2 flowAt(vec2 uv) {
  return (texture2D(uFlow, uv).rg - 0.5) * (2.0 * RANGE) * uFlowScale;
}

vec3 between(vec2 f, float w) {
  vec3 a = texture2D(uTex, vUv - w * f).rgb;
  vec3 b = texture2D(uTexB, vUv + (1.0 - w) * f).rgb;
  float miss = smoothstep(0.06, 0.2, length(a - b));
  vec3 near = w < 0.5 ? a : b;
  return mix(mix(a, b, w), near, miss);
}

void main() {
  vec2 f0 = flowAt(vUv);
  vec2 f = flowAt(vUv - (uWeight - 0.5) * f0);
  if (uBlur < 0.01) {
    gl_FragColor = vec4(between(f, uWeight), 1.0);
    return;
  }
  // Twelve times across the shutter, shifted per pixel so any leftover steps become fine grain.
  float jitter = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;
  vec3 acc = vec3(0.0);
  for (int i = 0; i < 12; i++) {
    float w = clamp(uWeight + ((float(i) + 0.5 + jitter) / 12.0 - 0.5) * uBlur, -0.5, 1.5);
    acc += between(f, w);
  }
  gl_FragColor = vec4(acc / 12.0, 1.0);
}
"""

    // region Looks ------------------------------------------------------------------------------------

    /** v_Looks: the look's colour tools baked into a 3D table (2D-packed like the grade LUT), mixed by strength. */
    const val LOOK = HEADER + """
uniform sampler2D uLut;
uniform float uLutSize;
uniform float uMix;
vec3 applyLut(vec3 c) {
  float n = uLutSize;
  float b = c.b * (n - 1.0);
  float b0 = floor(b);
  float b1 = min(b0 + 1.0, n - 1.0);
  float fb = b - b0;
  float x = c.r * (n - 1.0) + 0.5;
  float y = (c.g * (n - 1.0) + 0.5) / n;
  vec2 uv0 = vec2((b0 * n + x) / (n * n), y);
  vec2 uv1 = vec2((b1 * n + x) / (n * n), y);
  return mix(texture2D(uLut, uv0).rgb, texture2D(uLut, uv1).rgb, fb);
}
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 c = clamp(src.rgb, 0.0, 1.0);
  gl_FragColor = vec4(mix(c, applyLut(c), uMix), src.a);
}
"""

    /** v_Diffusion, step 1: what spreads. With highlights only, just the parts above the bias point. */
    const val DIFFUSE_PREP = HEADER + """
uniform float uHighlights;
uniform float uThreshold;
void main() {
  vec4 src = texture2D(uTex, vUv);
  float l = dot(src.rgb, vec3(0.2126, 0.7152, 0.0722));
  float k = smoothstep(uThreshold - 0.25, uThreshold + 0.25, l);
  gl_FragColor = vec4(src.rgb * mix(1.0, k, uHighlights), src.a);
}
"""

    /** v_Diffusion, step 2: the spread light screened over the picture. */
    const val DIFFUSE_COMBINE = HEADER + """
uniform sampler2D uGlow;
uniform float uStrength;
uniform float uGain;
uniform vec3 uTint;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 g = clamp(texture2D(uGlow, vUv).rgb * uGain * uTint, 0.0, 1.0);
  vec3 lit = 1.0 - (1.0 - src.rgb) * (1.0 - g);
  gl_FragColor = vec4(mix(src.rgb, lit, uStrength), src.a);
}
"""

    /** v_Haze: a coloured veil (from flat colour to the softened picture) screened over the frame. */
    const val HAZE = HEADER + """
uniform sampler2D uBlur;
uniform float uStrength;
uniform float uVeil;
uniform float uGain;
uniform vec3 uColor;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec3 b = texture2D(uBlur, vUv).rgb;
  vec3 veil = clamp(uColor * uGain * mix(b, vec3(1.0), uVeil), 0.0, 1.0);
  vec3 hazed = 1.0 - (1.0 - src.rgb) * (1.0 - veil);
  gl_FragColor = vec4(mix(src.rgb, hazed, uStrength), src.a);
}
"""

    /** v_EdgeSoftness: the softened picture toward the frame edges, sharp in the middle. */
    const val EDGE_SOFT = HEADER + """
uniform sampler2D uBlur;
uniform float uStrength;
uniform float uRadius;
uniform float uFeather;
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec4 b = texture2D(uBlur, vUv);
  float d = length((vUv - 0.5) * 2.0) * 0.70710678;
  float m = smoothstep(uRadius * (1.0 - uFeather), uRadius, d) * uStrength;
  gl_FragColor = mix(src, b, m);
}
"""

    // endregion

    // region Warps, wipes, scratches and slices -------------------------------------------------------
    // Positions are in output pixels (uSize) so circles stay round; uCenter is a 0..1 point, y up.

    /** Samples the input at [uv], handling points outside the frame by `uWrap`: 0 none (transparent), 1 tile, 2 reflect. */
    private const val EDGE = """
uniform float uWrap;
vec4 tapEdge(vec2 uv) {
  vec2 w = uv;
  if (uWrap > 1.5) {
    w = 1.0 - abs(mod(uv, 2.0) - 1.0);
  } else if (uWrap > 0.5) {
    w = fract(uv);
  }
  vec4 c = texture2D(uTex, clamp(w, 0.0, 1.0));
  if (uWrap < 0.5) {
    vec2 inside = step(vec2(0.0), uv) * step(uv, vec2(1.0));
    c.a *= inside.x * inside.y;
  }
  return c;
}
"""

    /**
     * Barrel (positive uK) or pincushion (negative) lens distortion. Corners stay put at zoom 1;
     * uFringe pulls red and blue apart toward the edges like a cheap lens.
     */
    const val FISHEYE = HEADER + EDGE + """
uniform vec2 uSize;
uniform vec2 uCenter;
uniform float uK;
uniform float uZoom;
uniform float uFringe;
void main() {
  vec2 c = uCenter * uSize;
  vec2 d = vUv * uSize - c;
  float r = length(d) / (0.5 * length(uSize));
  float f = (1.0 - uK + uK * r * r) / uZoom;
  vec4 g = tapEdge((c + d * f) / uSize);
  if (uFringe > 0.0) {
    float s = uFringe * r * r;
    vec4 rr = tapEdge((c + d * f * (1.0 + s)) / uSize);
    vec4 bb = tapEdge((c + d * f * (1.0 - s)) / uSize);
    g = vec4(rr.r, g.g, bb.b, max(g.a, max(rr.a, bb.a)));
  }
  gl_FragColor = g;
}
"""

    /**
     * Squeezes the picture toward the centre line (uPow < 1) or stretches it out (uPow > 1) along
     * one axis or both; the frame edges stay put. uAxis 0 horizontal, 1 vertical, 2 both.
     */
    const val SQUEEZE = HEADER + """
uniform vec2 uCenter;
uniform float uPow;
uniform float uAxis;
void main() {
  vec2 c = clamp(uCenter, 0.001, 0.999);
  vec2 d = vUv - c;
  vec2 span = mix(c, 1.0 - c, step(0.0, d));
  vec2 u = clamp(d / span, -1.0, 1.0);
  vec2 src = c + sign(u) * pow(abs(u), vec2(uPow)) * span;
  if (uAxis < 0.5) src.y = vUv.y;
  else if (uAxis < 1.5) src.x = vUv.x;
  gl_FragColor = texture2D(uTex, src);
}
"""

    /** Bulge (positive uK) or pinch (negative) inside a circle of uRadius pixels, smooth at its rim. */
    const val BULGE = HEADER + EDGE + """
uniform vec2 uSize;
uniform vec2 uCenter;
uniform float uRadius;
uniform float uK;
void main() {
  vec2 p = vUv * uSize;
  vec2 c = uCenter * uSize;
  vec2 d = p - c;
  float r = length(d) / max(uRadius, 0.001);
  vec2 src = p;
  if (r < 1.0) {
    float q = 1.0 - r * r;
    src = c + d * (1.0 - uK * q * q);
  }
  gl_FragColor = tapEdge(src / uSize);
}
"""

    /** Turns the picture by up to uAngle radians at the centre, easing to none at uRadius pixels. Positive turns clockwise. */
    const val TWIRL = HEADER + EDGE + """
uniform vec2 uSize;
uniform vec2 uCenter;
uniform float uRadius;
uniform float uAngle;
void main() {
  vec2 p = vUv * uSize;
  vec2 c = uCenter * uSize;
  vec2 d = p - c;
  float r = length(d) / max(uRadius, 0.001);
  vec2 src = p;
  if (r < 1.0) {
    float t = 1.0 - r;
    float a = uAngle * t * t;
    float cs = cos(a);
    float sn = sin(a);
    src = c + vec2(cs * d.x - sn * d.y, sn * d.x + cs * d.y);
  }
  gl_FragColor = tapEdge(src / uSize);
}
"""

    /**
     * Waves travelling along uDir (a unit vector, y up), moving the picture across it by uHeight
     * pixels. uPhase is in cycles and carries the wave's speed. uType 0 sine, 1 triangle, 2 square, 3 sawtooth.
     */
    const val WAVES = HEADER + EDGE + """
uniform vec2 uSize;
uniform vec2 uDir;
uniform float uHeight;
uniform float uWidth;
uniform float uPhase;
uniform float uType;
float wave(float x) {
  if (uType < 0.5) return sin(x * 6.2831853);
  if (uType < 1.5) return 1.0 - 4.0 * abs(fract(x + 0.25) - 0.5);
  if (uType < 2.5) return fract(x) < 0.5 ? 1.0 : -1.0;
  return 2.0 * fract(x + 0.5) - 1.0;
}
void main() {
  vec2 p = vUv * uSize;
  vec2 n = vec2(-uDir.y, uDir.x);
  float x = dot(p - 0.5 * uSize, uDir) / max(uWidth, 1.0) - uPhase;
  vec2 src = p - n * uHeight * wave(x);
  gl_FragColor = tapEdge(src / uSize);
}
"""

    /** Rings spreading out from uCenter, fading out toward uRadius pixels (0: no limit). */
    const val RIPPLE = HEADER + EDGE + """
uniform vec2 uSize;
uniform vec2 uCenter;
uniform float uHeight;
uniform float uWidth;
uniform float uRadius;
uniform float uPhase;
void main() {
  vec2 p = vUv * uSize;
  vec2 d = p - uCenter * uSize;
  float r = length(d);
  float fall = uRadius > 0.0 ? 1.0 - smoothstep(0.7, 1.0, r / uRadius) : 1.0;
  // Calm at the very centre so the rings don't pinch it.
  fall *= smoothstep(0.0, 0.5 * uWidth, r);
  vec2 dir = r > 0.001 ? d / r : vec2(0.0);
  float w = sin((r / max(uWidth, 1.0) - uPhase) * 6.2831853);
  gl_FragColor = tapEdge((p - dir * uHeight * w * fall) / uSize);
}
"""

    /**
     * A circle of uRadius pixels around uCenter wiped away (made transparent), or with uInvert
     * everything but the circle; uFeather softens the rim. Colour is untouched.
     */
    const val CIRCLE_WIPE = HEADER + """
uniform vec2 uSize;
uniform vec2 uCenter;
uniform float uRadius;
uniform float uFeather;
uniform float uInvert;
void main() {
  vec4 src = texture2D(uTex, vUv);
  float r = length((vUv - uCenter) * uSize);
  float keep = clamp((r - uRadius) / max(uFeather, 1.0) + 0.5, 0.0, 1.0);
  if (uInvert > 0.5) keep = 1.0 - keep;
  gl_FragColor = vec4(src.rgb, src.a * keep);
}
"""

    /** Everything behind a straight edge (moving along uDir, y up) wiped away; uEdge is its distance from the frame centre in pixels. */
    const val LINEAR_WIPE = HEADER + """
uniform vec2 uSize;
uniform vec2 uDir;
uniform float uEdge;
uniform float uFeather;
void main() {
  vec4 src = texture2D(uTex, vUv);
  float s = dot((vUv - 0.5) * uSize, uDir);
  float keep = clamp((s - uEdge) / max(uFeather, 1.0) + 0.5, 0.0, 1.0);
  gl_FragColor = vec4(src.rgb, src.a * keep);
}
"""

    /**
     * Film scratches: up to 24 thin vertical lines that hold their place for a few changes, jitter
     * and flicker, plus dust specks. uStep counts changes (time times rate); uTone 0 light, 1 dark, 2 both.
     */
    const val SCRATCHES = HEADER + HASH + """
uniform vec2 uSize;
uniform float uScale;
uniform float uCount;
uniform float uThickness;
uniform float uOpacity;
uniform float uTone;
uniform float uStep;
uniform float uWobble;
uniform float uDust;
uniform float uSeed;
float toneOf(float h) {
  if (uTone < 0.5) return 1.0;
  if (uTone < 1.5) return -1.0;
  return h < 0.5 ? 1.0 : -1.0;
}
void main() {
  vec4 src = texture2D(uTex, vUv);
  vec2 p = vUv * uSize;
  float light = 0.0;
  float dark = 0.0;
  for (int i = 0; i < 24; i++) {
    float fi = float(i);
    if (fi >= uCount) break;
    // A line keeps roughly the same place for about eight changes, then moves on.
    float life = floor((uStep + hash(vec2(fi, uSeed)) * 8.0) / 8.0);
    float x = hash(vec2(fi * 1.31 + uSeed, life)) * uSize.x;
    x += (hash(vec2(fi + 0.5, uStep + uSeed)) - 0.5) * 6.0 * uScale;
    x += sin(p.y / (uSize.y * (0.2 + 0.6 * hash(vec2(fi, life + 3.0)))) * 6.2831853 + fi) * uWobble * uScale;
    // Some lines run the full height, others only part of it; each flickers.
    float top = hash(vec2(fi + 7.0, life)) < 0.5 ? 0.0 : hash(vec2(fi + 9.0, life)) * 0.6;
    float len = 0.4 + 0.6 * hash(vec2(fi + 11.0, life));
    float yn = 1.0 - vUv.y;
    float span = step(top, yn) * step(yn, top + len);
    float on = step(0.3, hash(vec2(fi + 13.0, uStep + uSeed)));
    float strength = (0.5 + 0.5 * hash(vec2(fi + 17.0, uStep))) * (0.7 + 0.3 * sin(p.y * 0.031 / uScale + fi));
    float w = max(uThickness * uScale, 0.5);
    float line = 1.0 - smoothstep(0.0, w, abs(p.x - x));
    float v = line * span * on * strength;
    if (toneOf(hash(vec2(fi + 19.0, life))) > 0.0) light = max(light, v); else dark = max(dark, v);
  }
  if (uDust > 0.0) {
    float cell = 48.0 * uScale;
    vec2 id = floor(p / cell);
    vec2 k = id + vec2(uStep * 13.7 + uSeed, uSeed * 3.3);
    if (hash(k) < uDust * 0.04) {
      vec2 at = (id + vec2(hash(k + 1.7), hash(k + 4.1))) * cell;
      float rad = (0.8 + 2.2 * hash(k + 8.3)) * uScale;
      float speck = 1.0 - smoothstep(rad - 0.75, rad + 0.75, length(p - at));
      if (toneOf(hash(k + 2.9)) > 0.0) light = max(light, speck); else dark = max(dark, speck);
    }
  }
  vec3 c = mix(src.rgb, vec3(1.0), light * uOpacity);
  c = mix(c, vec3(0.0), dark * uOpacity);
  gl_FragColor = vec4(c, src.a);
}
"""

    /**
     * Strips that slide sideways (uAxis 0: horizontal strips sliding left and right, 1: vertical
     * strips sliding up and down) by up to uAmount pixels. Strip heights vary by uVar; uT is time
     * times speed; uJumpy picks a new place each step instead of gliding. uSplit pulls red and blue
     * apart along the slide.
     */
    const val SLICE_SHIFT = HEADER + HASH + EDGE + """
uniform vec2 uSize;
uniform float uAmount;
uniform float uSlices;
uniform float uVar;
uniform float uT;
uniform float uJumpy;
uniform float uAxis;
uniform float uSplit;
uniform float uSeed;
void main() {
  float a = uAxis < 0.5 ? 1.0 - vUv.y : vUv.x;
  float u = a * max(uSlices, 1.0);
  float i = floor(u);
  // Strip boundaries move by up to half a strip so the strips differ in height.
  float b0 = i + (hash(vec2(i, uSeed)) - 0.5) * uVar;
  float b1 = i + 1.0 + (hash(vec2(i + 1.0, uSeed)) - 0.5) * uVar;
  if (u < b0) i -= 1.0;
  else if (u >= b1) i += 1.0;
  float s;
  if (uJumpy > 0.5) {
    s = hash(vec2(i + 0.37, floor(uT) + uSeed * 1.7)) * 2.0 - 1.0;
  } else {
    float t = uT + hash(vec2(i, uSeed + 5.0)) * 10.0;
    float k = floor(t);
    float f = fract(t);
    f = f * f * (3.0 - 2.0 * f);
    s = mix(hash(vec2(i, k + uSeed)), hash(vec2(i, k + 1.0 + uSeed)), f) * 2.0 - 1.0;
  }
  // Not every strip moves as far.
  s *= 0.25 + 0.75 * hash(vec2(i + 3.3, uSeed));
  vec2 along = uAxis < 0.5 ? vec2(1.0 / uSize.x, 0.0) : vec2(0.0, 1.0 / uSize.y);
  vec2 uv = vUv - along * s * uAmount;
  vec4 c = tapEdge(uv);
  if (uSplit > 0.0) {
    vec4 r = tapEdge(uv - along * s * uSplit);
    vec4 b = tapEdge(uv + along * s * uSplit);
    c = vec4(r.r, c.g, b.b, max(c.a, max(r.a, b.a)));
  }
  gl_FragColor = c;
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
            "warp" to WARP, "lens_blur" to LENS_BLUR, "glow_prep" to GLOW_PREP, "film_glow_combine" to FILM_GLOW_COMBINE,
            "detail_sharpen" to DETAIL_SHARPEN, "unsharp" to UNSHARP, "brightness_contrast" to BRIGHTNESS_CONTRAST, "exposure" to EXPOSURE,
            "look" to LOOK, "diffuse_prep" to DIFFUSE_PREP, "diffuse_combine" to DIFFUSE_COMBINE, "haze" to HAZE, "edge_soft" to EDGE_SOFT,
            "fisheye" to FISHEYE, "squeeze" to SQUEEZE, "bulge" to BULGE, "twirl" to TWIRL, "waves" to WAVES, "ripple" to RIPPLE,
            "circle_wipe" to CIRCLE_WIPE, "linear_wipe" to LINEAR_WIPE, "scratches" to SCRATCHES, "slice_shift" to SLICE_SHIFT,
        )
}
