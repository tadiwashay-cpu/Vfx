package com.vvfx.feature.effects

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.vvfx.core.model.FrameRecipe
import com.vvfx.core.model.FrameRecipes
import com.vvfx.core.model.Clip
import com.vvfx.core.model.Project
import com.vvfx.feature.effects.gl.FxRenderer

/** Supplies the recipe for each frame the FX renderer draws. Called on the GL thread. */
fun interface FrameRecipeProvider {
    /**
     * @param presentationTimeUs the frame timestamp as Media3 reports it.
     * @param sinceFirstFrameUs time since the first frame this renderer instance drew.
     */
    fun recipeAt(presentationTimeUs: Long, sinceFirstFrameUs: Long): FrameRecipe
}

/**
 * The single Media3 effect that runs the whole VVFX pipeline for a stream of frames. With
 * [scopes] on (the preview), finished frames also go to [ScopeTap] while the scopes are showing.
 */
@UnstableApi
class VvfxGlEffect(private val provider: FrameRecipeProvider, private val scopes: Boolean = false) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        FxRenderer(context, provider, useHdr, scopes)
}

/**
 * Export-time provider for one main-layer clip (a video or a compound clip). Transformer feeds
 * each clip as its own item, so time since the clip's first frame is the clip-local time.
 */
class ClipRecipeProvider(
    private val project: Project,
    private val clip: Clip,
) : FrameRecipeProvider {
    override fun recipeAt(presentationTimeUs: Long, sinceFirstFrameUs: Long): FrameRecipe {
        val local = sinceFirstFrameUs.coerceIn(0, clip.durationUs)
        return FrameRecipes.build(project, clip.startUs + local, forClip = clip)
    }
}
