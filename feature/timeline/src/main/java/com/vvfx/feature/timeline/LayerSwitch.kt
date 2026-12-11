package com.vvfx.feature.timeline

/** Switches on a timeline layer header. */
enum class LayerSwitch {
    /** Opens the graph editor for the layer's keyframes. */
    GRAPH,
    MOTION_BLUR,
    /** Cycles Off, Frame mix, Pixel motion. */
    FRAME_BLEND,
    /** Show/hide for visual layers, mute for audio layers. */
    VISIBILITY,
}
