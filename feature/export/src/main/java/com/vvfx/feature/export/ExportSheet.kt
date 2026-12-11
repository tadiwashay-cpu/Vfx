package com.vvfx.feature.export

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.ExportProgress
import com.vvfx.core.model.Project
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.VideoCodec
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.setChoices
import kotlin.math.roundToInt

/**
 * Export settings and progress. The export itself runs in the editor's ViewModel (so it survives
 * the sheet); this sheet only renders [ExportProgress] states and sends intents through [Listener].
 */
class ExportSheet(
    context: Context,
    private val project: Project,
    private val listener: Listener,
) : BottomSheetDialog(context) {

    interface Listener {
        fun onStartExport(preset: ExportPreset)
        fun onCancelExport()
    }

    // Frame rate comes from the project (as a composition's does), so 1080p60 is just 1080p.
    private val presets = ExportPreset.all.filter { it != ExportPreset.FHD_1080_60 }
    private var presetIndex = presets.indexOf(ExportPreset.FHD_1080).coerceAtLeast(0)
    private var codec = VideoCodec.H264
    private var savedUri: Uri? = null

    private val settingsGroup: View
    private val progressGroup: View
    private val doneGroup: View
    private val errorGroup: View
    private val summary: TextView
    private val percent: TextView
    private val progressBar: LinearProgressIndicator
    private val donePath: TextView
    private val errorText: TextView
    private val codecChips: ChipGroup

    init {
        setContentView(R.layout.vvfx_sheet_export)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true

        settingsGroup = findViewById(R.id.settingsGroup)!!
        progressGroup = findViewById(R.id.progressGroup)!!
        doneGroup = findViewById(R.id.doneGroup)!!
        errorGroup = findViewById(R.id.errorGroup)!!
        summary = findViewById(R.id.exportSummary)!!
        percent = findViewById(R.id.progressPercent)!!
        progressBar = findViewById(R.id.progressBar)!!
        donePath = findViewById(R.id.donePath)!!
        errorText = findViewById(R.id.errorText)!!
        codecChips = findViewById(R.id.codecChips)!!

        findViewById<TextView>(R.id.exportSubtitle)!!.text =
            "${project.name} · ${project.canvas.label} · ${TimeFormat.short(project.durationUs)}"

        findViewById<ChipGroup>(R.id.presetChips)!!.setChoices(presets.map { it.label }, presetIndex) {
            presetIndex = it
            refreshCodecs()
            refreshSummary()
        }
        refreshCodecs()
        refreshSummary()

        findViewById<MaterialButton>(R.id.exportButton)!!.apply {
            pressScale()
            setOnClickListener { listener.onStartExport(currentPreset()) }
        }
        findViewById<MaterialButton>(R.id.retryButton)!!.setOnClickListener { listener.onStartExport(currentPreset()) }
        findViewById<MaterialButton>(R.id.cancelButton)!!.setOnClickListener { listener.onCancelExport() }
        findViewById<MaterialButton>(R.id.shareButton)!!.setOnClickListener { share() }
        findViewById<MaterialButton>(R.id.openButton)!!.setOnClickListener { open() }
    }

    private fun currentPreset(): ExportPreset = presets[presetIndex].forFps(project.fps).copy(codec = codec)

    private fun refreshCodecs() {
        val (w, h) = presets[presetIndex].outputSize(project.canvas)
        val hevcOk = ExportEngine.isEncoderSupported(VideoCodec.HEVC, w, h)
        if (!hevcOk) codec = VideoCodec.H264
        val codecs = VideoCodec.entries
        codecChips.setChoices(codecs.map { it.label }, codecs.indexOf(codec)) {
            codec = codecs[it]
            refreshSummary()
        }
        (codecChips.getChildAt(codecs.indexOf(VideoCodec.HEVC)) as? Chip)?.apply {
            isEnabled = hevcOk
            if (!hevcOk) text = "${VideoCodec.HEVC.label} (not supported)"
        }
    }

    private fun refreshSummary() {
        val preset = currentPreset()
        val (w, h) = preset.outputSize(project.canvas)
        val size = Formatter.formatShortFileSize(context, preset.estimatedBytes(project.durationUs))
        summary.text = "$w × $h · ${preset.fps} fps · ${preset.codec.label} · ${preset.bitrateMbps.roundToInt()} Mbps\n≈ $size · MP4 · AAC 192 kbps"
    }

    /** Shows settings for null, or the given export state. */
    fun render(state: ExportProgress?) {
        settingsGroup.visibility = if (state == null) View.VISIBLE else View.GONE
        progressGroup.visibility = if (state is ExportProgress.Running) View.VISIBLE else View.GONE
        doneGroup.visibility = if (state is ExportProgress.Saved) View.VISIBLE else View.GONE
        errorGroup.visibility = if (state is ExportProgress.Failed) View.VISIBLE else View.GONE
        val running = state is ExportProgress.Running
        setCancelable(!running)
        setCanceledOnTouchOutside(!running)
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        when (state) {
            is ExportProgress.Running -> {
                val p = (state.fraction * 1000).roundToInt()
                percent.text = "${p / 10}%"
                progressBar.setProgressCompat(p, true)
            }
            is ExportProgress.Saved -> {
                savedUri = Uri.parse(state.uri)
                val size = if (state.bytes > 0) " · " + Formatter.formatShortFileSize(context, state.bytes) else ""
                donePath.text = state.displayPath + size
            }
            is ExportProgress.Failed -> errorText.text = state.message
            ExportProgress.Cancelled, null -> Unit
        }
    }

    private fun share() {
        val uri = savedUri ?: return
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launch(Intent.createChooser(send, "Share video"))
    }

    private fun open() {
        val uri = savedUri ?: return
        launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun launch(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "No app can open this video", Toast.LENGTH_SHORT).show()
        } catch (e: RuntimeException) {
            Toast.makeText(context, "Couldn't open the video", Toast.LENGTH_SHORT).show()
        }
    }
}
