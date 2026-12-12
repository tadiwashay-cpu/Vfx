package com.vvfx.feature.effects

/** A small copy of a preview frame for the colour scopes: [rgba] holds [width]x[height] RGBA bytes, top row first. */
class ScopeFrame(val width: Int, val height: Int, val rgba: ByteArray)

/**
 * Hands small copies of the preview's finished frames to the colour scopes. The preview's renderer
 * copies a frame only while [listener] is set; it is called on the GL thread.
 */
object ScopeTap {
    @Volatile
    var listener: ((ScopeFrame) -> Unit)? = null

    /** Long side of the copy, in pixels: enough for the scopes, cheap to read back. */
    const val MAX_SIDE = 192
}
