# VVFX roadmap

VVFX aims to bring the desktop compositor workflow (After Effects style) to phones and tablets one-to-one: the same concepts and controls, laid out and optimised for touch and mobile GPUs. Getting the editor right comes before adding more effects.

## 0. Editor work in progress

Done in this round: playhead at the screen centre; preview Transform mode; effects run on the clip's own frame; keyframes on effect settings; clearer selection; layer switches (graph, motion blur, frame blending, visibility); motion blur; the graph editor (value and speed graphs with bezier handles).

Next, in this order:

1. **Clip speed and frame blending**: constant speed per clip, then Frame mix and Pixel motion for the frame blending switch.
2. **Precompose**: turn selected clips or layers into a compound clip that can be opened and edited, with its own transform, effects and motion blur.
3. **Colour scopes**: waveform, vectorscope and histogram in the Color panel.
4. **Tablets**: a landscape layout for large screens.
5. **Graph editor extras**: several properties overlaid at once, box-select of keyframes, and separate position X/Y versus a combined motion path.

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

- Colour scopes (waveform, vectorscope, histogram) in the Color panel.
- The Outfit font across the UI. It is free on Google Fonts under the SIL OFL, and the `.ttf` files go in `core/ui/src/main/res/font/`.
- Blur behind bottom sheets. This needs `RenderEffect` on Android 12 and later; older versions get a dim instead.
- MotionLayout for panel transitions. Panels use ValueAnimator today, so switch only if it adds something.
- Windsurf prompts. These need the plan's reference docs (`references/*.md`), which are missing from the installed skill.

## 3. Limits to lift

- Overlays show only within the main layer's length. The program length could become the longest layer instead.
- Speed ramps and slow motion.
- Still images on the timeline.
- More than four overlay decoders at once.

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
