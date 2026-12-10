package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.min

@Serializable
enum class FontStyle(val label: String) {
    SANS("Sans"),
    SANS_BOLD("Bold"),
    DISPLAY("Display"),
    CONDENSED("Condensed"),
    SERIF("Serif"),
    MONO("Mono"),
}

@Serializable
enum class TextAlign { LEFT, CENTER, RIGHT }

@Serializable
data class TextStyle(
    val font: FontStyle = FontStyle.SANS_BOLD,
    /** Font size as a fraction of the canvas height, so text scales with export resolution. */
    val size: Float = 0.055f,
    val color: Int = 0xFFFFFFFF.toInt(),
    /** 0 means no background box. */
    val backgroundColor: Int = 0,
    val strokeColor: Int = 0xFF000000.toInt(),
    /** Stroke width as a fraction of the font size. 0 disables the stroke. */
    val strokeWidth: Float = 0f,
    val shadow: Boolean = true,
    val align: TextAlign = TextAlign.CENTER,
    /** Letter spacing in ems. */
    val letterSpacing: Float = 0f,
)

@Serializable
enum class TextAnimation(val label: String) {
    NONE("None"),
    FADE("Fade"),
    SLIDE_UP("Slide up"),
    POP("Pop"),
    TYPEWRITER("Typewriter"),
}

/** The animated state of a text clip at one instant, layered on top of its transform. */
data class TextFrameState(
    val alpha: Float = 1f,
    /** Vertical offset as a fraction of the canvas height. */
    val offsetY: Float = 0f,
    val scale: Float = 1f,
    /** Number of characters shown; [Int.MAX_VALUE] shows everything. */
    val visibleChars: Int = Int.MAX_VALUE,
)

/** Evaluates in/out animations for text clips. Shared by the preview and the export renderer. */
object TextAnimator {
    const val ANIMATION_US = 450_000L

    fun evaluate(clip: TextClip, localUs: Long): TextFrameState {
        val inDur = min(ANIMATION_US, clip.durationUs / 2)
        val outDur = min(ANIMATION_US, clip.durationUs / 2)
        var state = TextFrameState()
        if (clip.animationIn != TextAnimation.NONE && localUs < inDur && inDur > 0) {
            val p = Easing.EASE_OUT.apply(localUs.toFloat() / inDur)
            state = blend(state, clip.animationIn, p, clip.text.length, entering = true)
        }
        val outStart = clip.durationUs - outDur
        if (clip.animationOut != TextAnimation.NONE && localUs > outStart && outDur > 0) {
            val p = Easing.EASE_IN.apply((clip.durationUs - localUs).toFloat() / outDur)
            state = blend(state, clip.animationOut, p, clip.text.length, entering = false)
        }
        return state
    }

    /** [p] is 0 at the hidden end of the animation and 1 when fully shown. */
    private fun blend(s: TextFrameState, anim: TextAnimation, p: Float, length: Int, entering: Boolean): TextFrameState =
        when (anim) {
            TextAnimation.NONE -> s
            TextAnimation.FADE -> s.copy(alpha = s.alpha * p)
            TextAnimation.SLIDE_UP -> s.copy(
                alpha = s.alpha * p,
                offsetY = s.offsetY + (1f - p) * (if (entering) 0.06f else -0.06f),
            )
            TextAnimation.POP -> s.copy(
                alpha = s.alpha * p.coerceIn(0f, 1f),
                scale = s.scale * (if (entering) Easing.BACK_OUT.apply(p) else p).coerceAtLeast(0.01f),
            )
            TextAnimation.TYPEWRITER -> s.copy(visibleChars = (length * p).toInt().coerceIn(0, length))
        }
}
