package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.vvfx.core.model.Layer
import com.vvfx.core.model.LayerType
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.feature.audio.MixerStripView
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel

/** Audio mode: one channel strip per layer that carries sound, plus the master bus. */
class MixerPanel(context: Context, private val vm: EditorViewModel) : EditorPanel(context) {

    private val strips = context.horizontal().apply {
        gravity = Gravity.TOP
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }
    private val scroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFillViewport = true
        addView(strips, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
    private val empty = context.bodyText("Add a video with sound or an audio track to mix it here.").apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
    }
    private var layerIds: List<String> = emptyList()
    private val layerStrips = HashMap<String, MixerStripView>()
    private var master: MixerStripView? = null

    init {
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun bind(state: EditorState, positionUs: Long) {
        val p = state.project ?: return
        val layers = p.layers.filter { it.hasAudio }
        empty.visibility = if (layers.isEmpty()) View.VISIBLE else View.GONE
        scroll.visibility = if (layers.isEmpty()) View.GONE else View.VISIBLE
        val ids = layers.map { it.id }
        if (ids != layerIds) {
            layerIds = ids
            rebuild(layers)
        }
        layers.forEach { l ->
            layerStrips[l.id]?.apply {
                label = l.name
                bind(l.volume, l.pan, l.muted, l.solo)
            }
        }
        master?.bind(p.masterVolume, 0f, p.masterVolume == 0f, false)
    }

    private fun rebuild(layers: List<Layer>) {
        strips.removeAllViews()
        layerStrips.clear()
        layers.forEach { l ->
            val strip = MixerStripView(context).apply {
                label = l.name
                accent = if (l.type == LayerType.AUDIO) VvfxColors.CLIP_AUDIO_EDGE else VvfxColors.CLIP_VIDEO_EDGE
                contentDescription = "${l.name} channel"
                listener = object : MixerStripView.Listener {
                    override fun onVolume(volume: Float, final: Boolean) = vm.setLayerVolume(l.id, volume, final)
                    override fun onPan(pan: Float, final: Boolean) = vm.setLayerPan(l.id, pan, final)
                    override fun onMute() = vm.toggleLayerMute(l.id)
                    override fun onSolo() = vm.toggleLayerSolo(l.id)
                }
            }
            layerStrips[l.id] = strip
            strips.addView(strip, stripParams())
        }
        strips.addView(
            View(context).apply { setBackgroundColor(VvfxColors.BORDER) },
            LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(10) },
        )
        master = MixerStripView(context).apply {
            label = "Master"
            isMaster = true
            accent = VvfxColors.CYAN
            contentDescription = "Master channel"
            listener = object : MixerStripView.Listener {
                override fun onVolume(volume: Float, final: Boolean) = vm.setMasterVolume(volume, final)
                override fun onPan(pan: Float, final: Boolean) = Unit
                override fun onMute() {
                    val p = vm.project ?: return
                    vm.setMasterVolume(if (p.masterVolume == 0f) 1f else 0f, true)
                }
                override fun onSolo() = Unit
            }
        }
        strips.addView(master, stripParams())
    }

    private fun stripParams() = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(10) }
}
