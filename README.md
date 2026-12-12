# VVFX

VVFX is a compositing video editor for Android phones and tablets, modelled on desktop compositors such as After Effects: layers with switches, keyframes on every property, effect stacks, nulls, adjustment layers, blend modes and motion blur, laid out for touch. It is written in Kotlin with XML layouts and runs in portrait. Its dark layout follows the DaVinci Resolve style: preview on top, timeline in the middle, and a bar of squircle tools at the bottom that open editors over the bottom half of the screen. There are no third-party video SDKs: preview runs on Media3 ExoPlayer, export runs on Media3 Transformer (MediaCodec underneath), and every effect is an OpenGL ES fragment shader.

- **Min SDK** 26 · **target SDK** 34 · **compile SDK** 36
- MVVM, Hilt, Room, Coroutines/Flow
- Kotlin 2.2, AGP 8.13, Media3 1.10

## Features

| Area | What it does |
| --- | --- |
| Projects | Home grid with poster frames, rename and delete. New projects pick a frame size: 9:16, 16:9, 1:1, 4:5 or 21:9. Projects autosave to Room. |
| Project files (.vfx) | A project's menu on the home screen has Send .vfx file and Save .vfx file; the folder button at the top opens one, and so does tapping a .vfx in a file manager or chat. A .vfx holds the edit and any imported LUTs its grades use, but not the videos or music, so it stays small. On another phone VVFX lists the files it needs and you pick them: it matches them by file name, ignoring case, extension and copy marks like " (1)", and by length when a chat app has renamed them. Find missing media in the project menu does the same later. |
| Timeline | Custom Canvas view, not a RecyclerView. Its playhead is fixed at the centre of the screen, and it has pinch zoom (two fingers or one after another) down to frame-accurate ticks. Fling scrub, snapping, edge trim handles, long-press move between layers, a collapsible layer header column with per-layer switches (graph editor, motion blur, frame blending, visibility or mute), and 48dp/96dp rows with thumbnails, waveforms, fades and keyframe diamonds. Every clip shows its keyframes (transform and effect) as diamonds; the one under the playhead is outlined. The selected clip gets a cyan outline, handles and label, and its layer header is highlighted. |
| Bookmarks | Drop a bookmark anywhere with the Bookmark tool. Each has a name and one of eight colours, shows as a flag on the ruler and a line across the rows, can be dragged along the ruler, and is a snap point. Tap a flag to rename, recolour or delete it; the Timeline panel lists them and jumps between them. |
| Editing | Split, duplicate, delete, trim and move. Undo/redo works across every edit, and a gesture counts as one undo step. |
| Overlays | Extra video layers above the main one, picture-in-picture by default (Overlay tool). Each overlay has its own transform and keyframes, parent null, grade, effect stack and blend mode: Normal, Screen, Multiply, Overlay, Add, Lighten, Darken, Difference or Soft light. Its sound plays through its layer's mixer strip, and Extract audio works on it too. Drag videos between the main layer and overlay layers on the timeline; tap an overlay on the preview to select it. |
| Preview | SurfaceView plus ExoPlayer, with the GL effect chain applied live. Tapping selects a clip. Move and pinch-rotate-scale on the canvas only work in Transform mode (the button in the preview's corner), so the picture never slides by accident; snapping to the centre and to 90° comes with haptics. |
| Keyframes | Position, scale, rotation and opacity can be keyframed, and so can every continuous effect setting (the diamond next to each slider; long-press it to stop animating). The Keyframe tool keys every property of the selected clip (or the video under the playhead) at the playhead, and a diamond appears on the clip. Easing options are linear, ease in, ease out, ease in-out, overshoot and hold. You can jump between keyframes from the Properties panel. |
| Graph editor | Opened from a layer's graph switch, the graph button in Properties or the Effects keyframe bar. Pick an animated property, then edit its value graph or its speed graph. Drag a keyframe to retime it (and change its value on the value graph). Drag the selected keyframe's bezier handles to set the speed and influence on each side. One-tap Easy ease, Ease in, Ease out, Linear and Hold. Pinch to zoom time, drag to pan, double-tap to fit, and tap the ruler to move the playhead. |
| Nulls | Invisible transform controllers. Set a video's or title's Parent to a null and it moves, scales and rotates with the null, including the null's keyframes. Nulls can be parented to other nulls (loops are refused) and show as a crosshair on the preview, with a dashed line to each child. |
| Effects | An ordered effect stack per clip or adjustment layer: Blur, Sharpen, Vignette, Film grain, RGB split, Pixelate, Glitch, Mirror, Invert, Mono tint, Glow, Brightness & Contrast, Exposure and Unsharp Mask, plus the v_ effects (VVFX's own versions of popular plugin looks): v_Shake, v_Flicker, v_Twitch, v_BlurMoCurves (zoom, spin and shift with motion blur), v_LensBlur (polygon iris bokeh), v_FilmGlow, v_Sharpen (detail bands), v_Retime (speed curve with frame interpolation), v_Looks (a graded look with curves), v_Diffusion, v_Haze, v_EdgeSoftness, the warps v_Fisheye, v_Squeeze, v_Bulge, v_Twirl, v_Waves and v_Ripple, the wipes v_CircleWipe and v_LinearWipe (animate Completion; the wiped part shows the layer below), v_Scratches (film line scratches and dust) and v_SliceShift (strips sliding sideways). v_Twitch's Time channel jumps the picture a few frames ahead or back, on a clip or on an adjustment layer (it then pushes the video under it). Effects run top to bottom on the clip's own frame (the empty canvas around a moved or letterboxed clip stays black) and can be reordered, switched off, reset, removed and keyframed. An adjustment layer applies its grade and effects to everything below it while it plays. |
| Masks and rotoscoping | The Masks section in Properties (videos, overlays, compound clips and adjustment layers) adds a rectangle, an ellipse or a pen shape. Tap a mask's edit button to shape it on the preview: drag points, drag a round point's handles, tap an edge to add a point, double-tap a point to round it or make it a corner, long-press to remove it, drag inside to move the whole shape. The pen adds a point per tap (drag while tapping to round it) and closes on the first point. Each mask has a mode (Add, Subtract, Intersect, Lighten, Darken, Difference or None) and combines with the masks above it, plus Invert, Feather, Opacity and Expansion; the last three keyframe like any setting. The path diamond animates the shape itself: set it, move the playhead, reshape, and VVFX blends between the shapes (rotoscoping). Masks cut the clip out before its effects, as in a compositor; on an adjustment layer they limit where its grade and effects apply. Trims, splits, speed changes and precompose keep masks and their keyframes in step. |
| Motion blur | A per-layer switch. Moving clips, titles and overlays (including movement inherited from nulls) are drawn at several sub-frame times across the shutter and averaged. Shutter angle, phase and samples are project settings in the Timeline panel. |
| Clip speed and frame blending | Speed in Properties for video and audio clips: presets from 25% to 4× and a fine slider from 0.1× to 10×. The clip's length on the timeline follows; keyframes and fades stretch with it. Keep pitch is a per-clip choice. A layer's frame blending (its switch, or the chips under Speed) fills slowed or sped-up clips: Frame mix cross-fades neighbouring source frames, Pixel motion estimates movement between them on the GPU and draws true in-between frames. While playing, the preview shows plain frames to stay smooth; a paused frame, scrubbing and the export get the full blend. |
| Compound clips (precompose) | The Select tool picks several clips or whole layers; Precompose (or a layer's menu, "Precompose layer…") turns them into a compound clip. As in After Effects, a single clip offers "Leave all attributes" (its transform, effects and keyframes stay on the compound clip) or "Move all attributes into the new composition". Double-tap a compound clip, or use Open composition, to edit it on its own full timeline; a path bar ("Project › Precomp 1") and Back go up a level. Compositions nest, have their own length, and get their own transform, effects, blend mode, fades, volume and motion blur. Preview and export render them inline on the GPU. |
| After Effects presets (.ffx) | Effects panel → Import .ffx preset. VVFX reads the preset's effects, settings and keyframes (with their eases) and maps each to its counterpart: Sapphire S_Shake, S_Flicker, S_BlurMoCurves and S_Sharpen, BCC Lens Blur and Fast Film Glow, Video Copilot Twitch (Time channel included), Twixtor, Magic Bullet Looks, and After Effects' own Brightness & Contrast, Exposure, Unsharp Mask, Optics Compensation, Bulge, Twirl, Wave Warp, Ripple, Linear Wipe and layer opacity. Sapphire (S_WarpFishEye, S_WarpBubble, S_WarpTwist, S_WarpWaves, S_WarpPuddle, S_WipeCircle) and BCC (Bulge, Twirl, Wave, Ripple) warps are matched by their usual setting names and marked approximate. A summary shows what each effect becomes and what is missing, then the preset goes on the clip, on a new adjustment layer over it, or on a new adjustment layer at the playhead, keeping its timing or stretched to fit. Effects with no VVFX version yet (such as Magic Bullet Film and FilmConvert) are written to an import log you can share. |
| Color | Lift/gamma/gain wheels with master sliders, plus exposure, contrast, saturation, temperature, tint and hue. Six built-in LUTs ship: Cinematic, Warm, Cold, B&W, Fade and Punchy. You can import `.cube` LUTs and set a LUT mix. The scope button opens colour scopes of the preview frame: luma waveform, RGB parade, vectorscope (with 75% colour targets and a skin-tone line) and histogram. |
| Text | Title clips with font, size, colour, box/outline styles, alignment and spacing. In/out animations: Fade, Slide up, Pop and Typewriter. Titles are rendered into the same GL pass as the video. |
| Text animators | The Animators section of a title's Properties adds animators that work per character, as in After Effects: a preset (Typewriter, Fade in, Slide up, Pop in, Blur in, Tracking in, Random fade, Wave, Drop words, Rotate in, Jitter) or an empty one. Each animator sets any of Position, Scale, Rotation, Opacity, Tracking, Blur and Fill color on the characters its range selector picks. The range works on characters, characters without spaces, words or lines, with Start, End, Offset, Amount, a shape (Square, Ramp up, Ramp down, Triangle, Round, Smooth), smoothness, ease high and low, and an in-order or random order. A wiggly selector makes the selection wander, with wiggles per second and correlation. Every value keyframes. Animators stack top to bottom and can be turned off, reordered and deleted. |
| Shape layers | The Shape tool adds a shape layer holding a rectangle, ellipse, polygon, star or a path drawn with the pen on the preview. A layer holds any number of shapes, each with its own size settings, fill (none, solid, linear or radial gradient), stroke (colour, width, dashes, cap and join), transform and operators: Trim paths, Repeater, Round corners, Offset paths, Wiggle paths, Zig zag, Twist, and Pucker & bloat, applied in order. Every setting keyframes, and a drawn path keyframes its shape like a mask. Shape layers sit among the video layers in timeline order, with the layer's own transform, parent, masks, blend mode, grade and effects. |
| Audio | Audio layers from imported files. Extract audio moves a video's sound onto its own audio layer, lined up with the video, and mutes the video. Clip volume, mute and fades. Mixer strips per layer have volume, pan, mute and solo, plus a master strip. |
| Export | 720p, 1080p, 1080p60 or 4K, in H.264 or HEVC (HEVC only where the device encoder supports it). Shows progress and supports cancel. Saves to `Movies/VVFX` through MediaStore, then offers Play and Share. |

## Building

You need JDK 17 or newer and an Android SDK with platform 36. Create `local.properties` with `sdk.dir=...`, or set `ANDROID_HOME`.

```bash
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew :core:model:test         # model unit tests
./gradlew lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Modules

```
:app                 HomeActivity (project grid, new-project sheet), VvfxApp (Hilt)
:core:model          Pure Kotlin: Project/Layer/Clip, keyframes, effect stack, nulls and parenting,
                     bookmarks, blend modes, grade, LUT parser, TimelineEditor (all edit operations),
                     FrameRecipe (what to draw at time t), Sound (what each audio player plays), History
:core:ui             Design tokens, theme, icons, SquircleToolButton, DragHandleView, PropertyRowView
:core:database       Room store; a project is one JSON document plus summary columns
:feature:effects     GL shaders, FxRenderer, VvfxGlEffect (Media3 GlEffect), VideoFrameDecoder (overlay
                     frames), LutStore, TextEngine,
                     ColorWheelView
:feature:timeline    TimelineView, PlayheadView, ThumbnailCache
:feature:preview     VvfxPlayer (ExoPlayer + per-layer audio players), PreviewView, TransformOverlayView
:feature:audio       GainPanAudioProcessor, WaveformRepository, MixerStripView
:feature:export      ExportEngine (Transformer), ExportSheet
:feature:editor      EditorActivity, EditorViewModel, panels (Properties, Effects, Color, Audio)
```

The editor screen is stacked zones:

1. A 56dp top bar.
2. The preview and transport, about 40% of the height.
3. The timeline, which takes what is left.
4. The bottom zone. Normally this is the tool bar: Timeline, Media, Overlay, Audio, Text, Effects, Color, Adjust, Null, Keyframe, Bookmark, Split, Duplicate and Delete, each in a squircle. Opening a tool, or tapping a clip, slides an editor panel up over the bottom half. The preview shrinks and a shorter timeline stays visible above the panel. The panel header has the title, quick Split, Duplicate and Delete for the selected clip, and a ✓ that closes it. Dragging the handle down or pressing Back also closes it.

### How a frame is drawn

`FrameRecipes.build(project, timeUs)` resolves everything visible at one instant: the main clip's world transform (its own transform composed with any parent nulls), its grade, its effect stack, the overlay videos (source time, world transform, fade, blend mode, grade and effects), any adjustment-layer effects and any active titles.

Passes run in this order: main clip transform and grade, main clip effects, then each overlay bottom-up (placed and graded onto a transparent layer, its own effects, blended onto the frame), then adjustment layers, then text. Overlay frames come from one `VideoFrameDecoder` per overlay clip: MediaCodec decodes into a SurfaceTexture on the GL thread, stepping forward to the exact source time of each output frame and seeking only for backward or long jumps. The result is an immutable value.

`VvfxGlEffect` asks for a recipe for every frame and renders it in one GL pass chain. Preview and export use the same effect. Preview resolves timeline time from ExoPlayer's position. Export resolves it per clip, so what you see in the editor is what gets encoded.

### State

`EditorViewModel` holds a `History<Project>`. Gesture edits (drag, trim, slider) are applied live from a base snapshot. Only the final event pushes a history entry, so one drag is one undo step. Saving is debounced by 700 ms, and the editor also saves when it goes to the background.

## Deviations from the original spec

- **Export uses Media3 Transformer instead of a hand-written MediaCodec/MediaMuxer loop.** Transformer is a thin layer over MediaCodec and MediaMuxer. It handles audio/video interleaving, encoder fallback and HDR-to-SDR tone mapping, so the custom GL effect can be shared with preview unchanged.
- **LUTs are packed into a 2D strip texture** (N slices of N×N side by side, so 33³ becomes 1089×33) and sampled with manual blue-axis interpolation, instead of `GL_TEXTURE_3D`. The shaders are GLSL ES 1.00 so they run in any context Media3 creates, and that version has no 3D samplers.
- **No RenderScript or Vulkan.** RenderScript is deprecated, so all image processing is GLES fragment shaders.
- **Overlays are composited by VVFX's own GL passes, not Media3's video compositor.** Media3 1.10's `CompositionPlayer` can play several video sequences, but adopting it would replace the preview player and the per-layer audio path, and its default compositor has no blend modes. Decoding overlay frames inside the effect gives blend modes and frame-identical preview and export.
- **Overlays show only while the main layer plays.** The program length is the main layer's length. At most four overlay decoders are open at once; a fifth simultaneous overlay is skipped. Speed ramps are not implemented.
- **Video-only import on the main layer.** Stills are not supported yet.
- **SDR output.** HDR sources are tone-mapped to SDR on export.
- **Paused preview** re-renders after a grade or transform change by re-seeking to the current frame. ExoPlayer does not expose a frame redraw for custom effects.
- **targetSdk 34** follows the spec. Google Play currently requires a newer target for new uploads.
- **Portrait lock** is declared in the manifest. Android 16 ignores it on large screens.

## Status

Checked in CI-like conditions, without a device:

- `:core:model` has 230 unit tests (228 passing, 2 skipped: they read real preset files only when pointed at them). They cover keyframes (transform and effect, bezier handles and speed), timeline edits, clip speed (lengths, trims, splits, keyframe stretch, playback maps), the effect stack, parenting maths, bookmarks, extract audio, overlays (placement, stacking, recipe, moving between layers, sound), compositions (precompose, editing inside, nested paths, sound and clock playlists), motion blur sampling, .ffx preset reading and mapping, v_ warps and retiming, v_Twitch Time, v_Looks, colour scope maths, .vfx files and relinking, masks (shapes, path keyframes, combine modes, feather and expansion, timeline edits), text animators (selectors, eases, random order, presets, wiggly, timeline edits), shape layers (geometry, operators, gradients and dashes, layer order, keyframes under trims, splits and moves), the LUT parser, the colour model and JSON round-trips.
- Debug and minified release builds succeed.
- Lint reports no errors.
- All 18 GLSL fragment shaders, including the multi-sample grade and overlay placement passes, pass `glslangValidator`.

Tried on a software Android emulator (API 30, no GPU): opening projects and .vfx files, playback, path keyframes on masks, the pen tool, mask modes, shape layers (star, repeater), titles drawn over shapes and the Typewriter animator. The emulator renders slowly, so a paused frame can take several seconds to refresh. Not yet checked on a phone: the graph editor's touch handling, motion blur, overlay decoding and blending, A/V sync, export, and speed on real hardware.

## Roadmap

What comes next, including the native pro effect pack and how to bring your own plugin looks over, is in [docs/ROADMAP.md](docs/ROADMAP.md).
