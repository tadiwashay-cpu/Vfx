# VVFX roadmap

VVFX aims to bring the desktop compositor workflow (After Effects style) to phones and tablets one-to-one: the same concepts and controls, laid out and optimised for touch and mobile GPUs. Getting the editor right comes before adding more effects.

## 0. Editor work in progress

Done in this round: playhead at the screen centre; preview Transform mode; effects run on the clip's own frame; keyframes on effect settings; clearer selection; layer switches (graph, motion blur, frame blending, visibility); motion blur; the graph editor (value and speed graphs with bezier handles); constant clip speed with a Keep pitch choice, and frame blending (Frame mix and Pixel motion); precompose into compound clips that open as their own timeline, with a path bar; After Effects preset (.ffx) import with the first v_ effects and an import log.

Next, in this order:

1. **Colour scopes**: done in December 2026. Waveform, RGB parade, vectorscope and histogram, behind the scope button in the Color panel.
2. **Smooth preview on weak phones**: the preview drops to a lower resolution while playing or scrubbing and goes back to full when it stops, with a badge showing the resolution in use (for example "Auto · 50%"). It renders only the pixels the screen shows, and heavy effects are prepared off the playback path so the preview keeps responding.
3. **Keyframe drag-past and lock**: drag one or more keyframes past their neighbours to swap their order, and lock a keyframe so a drag can't move it.
4. **More v_ effects** from the import log: v_ film stocks (Magic Bullet Film, FilmConvert) and a motion warp: see section 4. Done in December 2026: v_Looks, Twitch time twitches, the warps (v_Fisheye, v_Squeeze, v_Bulge, v_Twirl, v_Waves, v_Ripple, with Sapphire, BCC and After Effects warps mapped to them), v_CircleWipe, v_LinearWipe, v_Scratches and v_SliceShift. `.vfx` project files are done too (project and LUTs only; the media is relinked by file name), and so are masks with rotoscoping (hand-drawn shapes keyframed over time; no automatic tracking yet), text animators (per-character range and wiggly selectors with presets) and shape layers (rectangle, ellipse, polygon, star and pen paths, gradients, strokes and the path operators). Next: the whole-UI design pass.
5. **Tablets**: a landscape layout for large screens.
6. **Graph editor extras**: several properties overlaid at once, box-select of keyframes, and separate position X/Y versus a combined motion path.
7. **Speed extras**: time remapping (speed that changes over a clip, keyframed in the graph editor), reverse, and freeze frame.

Later: Google sign-in, once there is an online feature behind it (project backup or a shared preset library).

Section 1 covers the effects the owner asked for after the first builds. Section 2 lists what is still open from the original VVFX plan.

## 1. Pro effect pack (native)

The After Effects plugins used on desktop are Boris FX Sapphire, Boris FX Continuum (BCC), Video Copilot Twitch and Magic Bullet Looks. They are compiled for desktop hosts on Windows or macOS and licensed to one machine. They cannot run inside an Android app or ship with one.

VVFX gets its own GPU versions of the effects those plugins are used for instead. Each one is a GLSL pass in the existing effect stack, works on the main clip, on overlays and on adjustment layers, and has a VVFX name rather than the plugin's.

| Area | What VVFX builds | Plugin effects it replaces |
| --- | --- | --- |
| Light | Light rays, procedural lens flares, light leaks, halation. Glow already exists. | Sapphire glows, flares and rays; BCC lights |
| Blur and lens | Directional, zoom and radial blur; lens distortion; prism. RGB split already exists. | Sapphire blur and lens effects; BCC lens |
| Stylize | Film damage (dust, scratches, flicker), VHS/analog, halftone, glowing edges. Glitch already exists. | Sapphire stylize; BCC film and stylize |
| Camera | Shake with seed, frequency and amplitude; slow handheld drift | Sapphire shake; BCC camera shake |
| Jitter | Random jolts that mix blur, RGB offset, exposure flash, scale punch and slide. Has amount, speed and seed, and a keyframable amount for hitting beats. | Video Copilot Twitch. Its time jitter (frame repeat/skip) needs a frame cache, so it comes after the rest. |
| Transitions | Dissolves, whip pan, zoom, glitch, light-leak and flash transitions between main-layer clips | Sapphire and BCC transitions |
| Looks | Diffusion (pro-mist), halation, graduated filter, film-stock presets, curves, and look presets with thumbnails | Magic Bullet Looks |

Groundwork these need:

- **A transition model on the timeline.** Clips have to overlap at cuts and the renderer needs both frames.
- **The curve editor from section 2**, for curves in Looks.
- **A bundled-LUT loader.** Built-in LUTs are generated in code today. Shipped `.cube` files would live in `feature/effects/src/main/assets/luts/`.

## 2. Still open from the original plan

- The Outfit font across the UI. It is free on Google Fonts under the SIL OFL, and the `.ttf` files go in `core/ui/src/main/res/font/`.
- Blur behind bottom sheets. This needs `RenderEffect` on Android 12 and later; older versions get a dim instead.
- MotionLayout for panel transitions. Panels use ValueAnimator today, so switch only if it adds something.
- Windsurf prompts. These need the plan's reference docs (`references/*.md`), which are missing from the installed skill.

## 3. Limits to lift

- Overlays show only within the main layer's length. The program length could become the longest layer instead.
- Speed ramps and slow motion.
- Still images on the timeline.
- More than four overlay decoders at once.

## 4. After Effects preset import and the S_ look library

Added after reviewing the public feature list of another mobile editor in December 2026. Only the ideas were taken; VVFX writes its own code and nothing from that app is used.

- **Status, December 2026.** Preset import is in: the reader, the mapping and the import log. The first v_ effects cover every effect in the presets used to build it, except Magic Bullet Film and FilmConvert, which are logged as missing (Magic Bullet Looks now imports as v_Looks). S_WarpFishEye, S_WarpBubble, S_WarpTwist, S_WarpWaves, S_WarpPuddle and S_WipeCircle import as VVFX warps and wipes, matched by setting name and marked approximate until checked against reference renders. v_ names start with a lowercase v. The v_ effects are first versions; each gets tuned against After Effects reference renders.
- **Preset import (.ffx).** An After Effects preset is a binary RIFX file listing effects by their match names, with parameter values and keyframes. VVFX reads it, applies the effects it has an equivalent for (with their values and keyframes, transform keyframes included), and shows a report of what was mapped, approximated or skipped. Import is from Presets or the Effects panel.
- **The S_ look library.** Many presets use Sapphire effects, whose names start with `S_`. VVFX builds its own GPU versions of the looks they produce, under VVFX names, and the preset importer maps each `S_` name to its VVFX equivalent so those presets still load. First set, in this order: S_Glow and S_ZGlow, S_Sharpen, S_Tint and S_DuoTone, S_Grain, S_Vignette, S_EdgeDetect, S_HalfToneColor, S_WarpWaves and S_WarpPuddle, S_DistortBlur, S_JpegDamage, S_WipeLine and S_WipeCircle. Each is tuned against reference renders (see "Bringing plugin looks over"). No plugin code or files are used.

## Bringing plugin looks over (when ready)

**Do not commit** plugin installers, `.aex`/`.plugin` files, licence files or the plugins' preset folders. Three reasons:

- They cannot run on Android.
- Their licences do not allow redistributing them.
- Everything in this repo is pushed to GitHub.

These things do carry over:

1. **Magic Bullet Looks colour, as LUTs.** Looks can export a look as a `.cube` LUT. Only the colour tools come through. Diffusion, vignette, grain and lens tools do not, and VVFX builds its own versions (section 1).
   - For your own edits, import the `.cube` in VVFX with Color panel → Import LUT. Nothing goes in the repo.
   - To ship looks inside the app, use only LUTs you made or whose licence allows redistribution. Put them in `feature/effects/src/main/assets/luts/`.
2. **Reference renders.** For each effect you want matched, render a short before/after from After Effects with settings you like: a 2–3 second clip or a few PNG frames. Note the settings. Put small files in `docs/reference/<effect-name>/`. For anything large, put a link to it in a README in that folder instead. The VVFX version is tuned to match the look; the plugins' code is compiled and is never copied.
3. **A short priority list** of the effects and presets used most, so those are built first.
