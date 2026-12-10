package com.vvfx.feature.editor.panels

import android.content.Context
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel

/** Audio tools: import music, pull the sound out of a video, and the mixer strips. */
class AudioPanel(
    context: Context,
    private val vm: EditorViewModel,
    private val onImportAudio: () -> Unit,
) : EditorPanel(context) {

    private val mixer = MixerPanel(context, vm)
    private val extract = button("Extract audio", UiR.drawable.ic_extract_audio) { vm.extractAudio() }

    init {
        val column = context.vertical()
        val actions = context.horizontal().apply { setPadding(dp(14), dp(2), dp(14), dp(2)) }
        actions.addView(
            button("Import audio", UiR.drawable.ic_audio, onImportAudio),
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) },
        )
        actions.addView(extract, LinearLayout.LayoutParams(0, dp(40), 1f))
        column.addView(actions)
        column.addView(mixer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun button(label: String, icon: Int, onClick: () -> Unit) =
        MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            setIconResource(icon)
            iconSize = dp(18)
            insetTop = 0
            insetBottom = 0
            pressScale()
            setOnClickListener { onClick() }
        }

    override fun bind(state: EditorState, positionUs: Long) {
        val source = vm.audioSourceClip(state.project)
        extract.isEnabled = source != null
        extract.contentDescription = source?.let { "Extract audio from ${it.displayName}" } ?: "Extract audio (select a video with sound)"
        mixer.bind(state, positionUs)
    }
}
