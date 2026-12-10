# VVFX

VVFX is a portrait-only video editor for Android, written in Kotlin with XML layouts. Its dark, panel-based layout follows the DaVinci Resolve style. There are no third-party video SDKs: preview runs on Media3 ExoPlayer, export runs on Media3 Transformer (MediaCodec underneath), and every effect is an OpenGL ES fragment shader.

- **Min SDK** 26 · **target SDK** 34 · **compile SDK** 36
- MVVM, Hilt, Room, Coroutines/Flow
- Kotlin 2.2, AGP 8.13, Media3 1.10

## Features

| Area | What it does |
| --- | --- |
| Projects | Home grid with poster frames, rename and delete. New projects pick a frame size: 9:16, 16:9, 1:1, 4:5 or 21:9. Projects autosave to Room. |
| Timeline | Custom Canvas view, not a RecyclerView. It has a fixed centre playhead and pinch zoom (two fingers or one after another) down to frame-accurate ticks. Fling scrub, snapping, edge trim handles, long-press move between layers, a collapsible layer header column, and 48dp/96dp rows with thumbnails, waveforms, fades and keyframe diamonds. |
| Editing | Split, duplicate, delete, trim and move. Undo/redo works across every edit, and a gesture counts as one undo step. |
| Preview | SurfaceView plus ExoPlayer, with the GL effect chain applied live. An on-canvas transform overlay supports move and pinch-rotate-scale, with centre and 90° snapping and haptics. |
| Keyframes | Position, scale, rotation and opacity can be keyframed. Easing options are linear, ease in, ease out, ease in-out, overshoot and hold. You can jump between keyframes from the Properties panel. |
| Node graph | Canvas node editor with Blur, Sharpen, Vignette, Film grain, Chromatic aberration, Pixelate, Glitch, Mirror, Invert, Mono and Glow. Nodes can be bypassed. The graph applies per clip or to an adjustment layer. |
| Color | Lift/gamma/gain wheels with master sliders, plus exposure, contrast, saturation, temperature, tint and hue. Six built-in LUTs ship: Cinematic, Warm, Cold, B&W, Fade and Punchy. You can import `.cube` LUTs and set a LUT mix. |
| Text | Title clips with font, size, colour, box/outline styles, alignment and spacing. In/out animations: Fade, Slide up, Pop and Typewriter. Titles are rendered into the same GL pass as the video. |
| Audio | Audio layers from imported files. Clip volume, mute and fades. Mixer strips per layer have volume, pan, mute and solo, plus a master strip. |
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
:core:model          Pure Kotlin: Project/Layer/Clip, keyframes, node graph, grade, LUT parser,
                     TimelineEditor (all edit operations), FrameRecipe (what to draw at time t), History
:core:ui             Design tokens, theme, icons, ModeSwitcherView, DragHandleView, PropertyRowView
:core:database       Room store; a project is one JSON document plus summary columns
:feature:effects     GL shaders, FxRenderer, VvfxGlEffect (Media3 GlEffect), LutStore, TextEngine,
                     NodeGraphView, ColorWheelView
:feature:timeline    TimelineView, PlayheadView, ThumbnailCache
:feature:preview     VvfxPlayer (ExoPlayer + per-layer audio players), PreviewView, TransformOverlayView
:feature:audio       GainPanAudioProcessor, WaveformRepository, MixerStripView
:feature:export      ExportEngine (Transformer), ExportSheet
:feature:editor      EditorActivity, EditorViewModel, smart panels (Properties, Node, Color, Mixer)
```

The editor screen is four stacked zones:

1. A 56dp top bar.
2. The preview, about 35% of the height.
3. A 40dp mode switcher with Timeline, Node Graph, Color and Audio, followed by the smart panel at about 22%. The panel collapses to nothing through its drag handle.
4. The timeline.

### How a frame is drawn

`FrameRecipes.build(project, timeUs)` resolves everything visible at one instant: the main clip's transform, its grade, its node chain, any adjustment-layer effects and any active titles. The result is an immutable value.

`VvfxGlEffect` asks for a recipe for every frame and renders it in one GL pass chain. Preview and export use the same effect. Preview resolves timeline time from ExoPlayer's position. Export resolves it per clip, so what you see in the editor is what gets encoded.

### State

`EditorViewModel` holds a `History<Project>`. Gesture edits (drag, trim, slider) are applied live from a base snapshot. Only the final event pushes a history entry, so one drag is one undo step. Saving is debounced by 700 ms, and the editor also saves when it goes to the background.

## Deviations from the original spec

- **Export uses Media3 Transformer instead of a hand-written MediaCodec/MediaMuxer loop.** Transformer is a thin layer over MediaCodec and MediaMuxer. It handles audio/video interleaving, encoder fallback and HDR-to-SDR tone mapping, so the custom GL effect can be shared with preview unchanged.
- **LUTs are packed into a 2D strip texture** (N slices of N×N side by side, so 33³ becomes 1089×33) and sampled with manual blue-axis interpolation, instead of `GL_TEXTURE_3D`. The shaders are GLSL ES 1.00 so they run in any context Media3 creates, and that version has no 3D samplers.
- **No RenderScript or Vulkan.** RenderScript is deprecated, so all image processing is GLES fragment shaders.
- **Only the main layer carries video.** Other layers hold audio, titles or adjustment effects. Picture-in-picture video overlays and speed ramps are not implemented.
- **Video-only import on the main layer.** Stills are not supported yet.
- **SDR output.** HDR sources are tone-mapped to SDR on export.
- **Paused preview** re-renders after a grade or transform change by re-seeking to the current frame. ExoPlayer does not expose a frame redraw for custom effects.
- **targetSdk 34** follows the spec. Google Play currently requires a newer target for new uploads.
- **Portrait lock** is declared in the manifest. Android 16 ignores it on large screens.

## Status

Checked in CI-like conditions, without a device:

- `:core:model` has 49 unit tests, all passing. They cover keyframes, timeline edits, the node graph, the LUT parser, the colour model and JSON round-trips.
- Debug and minified release builds succeed.
- Lint reports no errors.
- All GLSL shaders pass `glslangValidator`.

Not yet checked on a device or emulator: GL rendering output, playback and A/V sync, and export.
