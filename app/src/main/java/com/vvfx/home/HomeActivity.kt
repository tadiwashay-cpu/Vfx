package com.vvfx.home

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.vvfx.R
import com.vvfx.core.model.ProjectSummary
import com.vvfx.core.model.VfxFile
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.launchOrSay
import com.vvfx.core.ui.pressScale
import com.vvfx.feature.editor.EditorActivity
import com.vvfx.feature.editor.EditorViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Launcher screen: the project grid and the entry point for new projects. */
@AndroidEntryPoint
class HomeActivity : AppCompatActivity() {

    private val vm: HomeViewModel by viewModels()

    /** Videos shared to VVFX, waiting for their new project to be created. */
    private var pendingImport: ArrayList<Uri>? = null

    /** The project whose .vfx is being saved, while the save picker is open. */
    private var pendingSaveId: String? = null

    /** The project whose media is being picked: id and name. */
    private var relinkTarget: Pair<String, String>? = null

    private lateinit var root: View

    private val openVfx = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::openFile)
    }
    private val saveVfx = registerForActivityResult(ActivityResultContracts.CreateDocument(VfxFile.MIME)) { uri ->
        val id = pendingSaveId
        pendingSaveId = null
        if (uri != null && id != null) vm.saveTo(id, uri)
    }
    private val pickMedia = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = relinkTarget
        relinkTarget = null
        if (target != null && uris.isNotEmpty()) vm.relink(target.first, target.second, uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        root = findViewById(R.id.homeRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        val list = findViewById<RecyclerView>(R.id.projectList)
        val empty = findViewById<View>(R.id.emptyState)
        val section = findViewById<View>(R.id.sectionLabel)
        val count = findViewById<android.widget.TextView>(R.id.projectCount)
        val newProject = findViewById<View>(R.id.newProject)

        val adapter = ProjectAdapter(
            thumbnails = ProjectThumbnails(this, lifecycleScope),
            onOpen = { startActivity(EditorActivity.intent(this, it.id)) },
            onMore = ::showProjectMenu,
        )
        list.layoutManager = GridLayoutManager(this, 2)
        list.adapter = adapter
        list.itemAnimator = null

        newProject.pressScale()
        newProject.setOnClickListener { showNewProject() }
        findViewById<View>(R.id.openFile).apply {
            pressScale()
            setOnClickListener { openVfx.launchOrSay(this@HomeActivity, arrayOf("*/*")) }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.projects.collect { projects ->
                        if (projects == null) return@collect
                        adapter.submitList(projects)
                        val hasProjects = projects.isNotEmpty()
                        empty.visibility = if (hasProjects) View.GONE else View.VISIBLE
                        section.visibility = if (hasProjects) View.VISIBLE else View.INVISIBLE
                        count.text = when (projects.size) {
                            0 -> ""
                            1 -> "1 project"
                            else -> "${projects.size} projects"
                        }
                    }
                }
                launch {
                    vm.open.collect { id -> openEditor(id) }
                }
                launch {
                    vm.fileUpdates.collect(::onFileEvent)
                }
            }
        }
        if (savedInstanceState == null) handleIncoming(intent)
        else {
            pendingImport = savedInstanceState.uris(KEY_PENDING)
            pendingSaveId = savedInstanceState.getString(KEY_SAVE)
            val relinkId = savedInstanceState.getString(KEY_RELINK_ID)
            if (relinkId != null) relinkTarget = relinkId to savedInstanceState.getString(KEY_RELINK_NAME).orEmpty()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingImport?.let { outState.putParcelableArrayList(KEY_PENDING, it) }
        pendingSaveId?.let { outState.putString(KEY_SAVE, it) }
        relinkTarget?.let { (id, name) ->
            outState.putString(KEY_RELINK_ID, id)
            outState.putString(KEY_RELINK_NAME, name)
        }
    }

    /** Videos shared from another app start a new project; a .vfx file opened or shared to VVFX is added as a project. */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let(vm::openFile)
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE ->
                if (intent.type?.startsWith("video/") == true) handleShare(intent) else sharedUris(intent).firstOrNull()?.let(vm::openFile)
        }
    }

    /** Videos shared from another app start a new project: same settings sheet, then the editor imports them. */
    private fun handleShare(intent: Intent) {
        val uris = sharedUris(intent)
        if (uris.isEmpty()) return
        pendingImport = ArrayList(uris)
        NewProjectSheet(this, vm.defaultName()) { name, canvas, fps -> vm.create(name, canvas, fps) }.apply {
            setOnCancelListener { pendingImport = null }
        }.show()
    }

    private fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.stream())
        Intent.ACTION_SEND_MULTIPLE -> intent.streams()
        else -> emptyList()
    }

    @Suppress("DEPRECATION")
    private fun Intent.stream(): Uri? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun Intent.streams(): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()

    @Suppress("DEPRECATION")
    private fun Bundle.uris(key: String): ArrayList<Uri>? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableArrayList(key, Uri::class.java) else getParcelableArrayList(key)

    private fun openEditor(id: String) {
        val intent = EditorActivity.intent(this, id)
        pendingImport?.let { uris ->
            intent.putParcelableArrayListExtra(EditorViewModel.EXTRA_IMPORT, uris)
            // Pass on read access to the shared files.
            intent.clipData = ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingImport = null
        startActivity(intent)
    }

    private fun showNewProject() {
        pendingImport = null
        NewProjectSheet(this, vm.defaultName()) { name, canvas, fps -> vm.create(name, canvas, fps) }.show()
    }

    private fun showProjectMenu(project: ProjectSummary, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 0, 0, "Open")
            menu.add(0, 1, 1, "Rename")
            menu.add(0, 3, 2, "Send .vfx file")
            menu.add(0, 4, 3, "Save .vfx file")
            menu.add(0, 5, 4, "Find missing media")
            menu.add(0, 2, 5, "Delete")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> startActivity(EditorActivity.intent(this@HomeActivity, project.id))
                    1 -> showRename(project)
                    2 -> confirmDelete(project)
                    3 -> vm.share(project)
                    4 -> {
                        pendingSaveId = project.id
                        saveVfx.launchOrSay(this@HomeActivity, vm.fileName(project))
                    }
                    5 -> vm.checkMedia(project)
                }
                true
            }
        }.show()
    }

    private fun showRename(project: ProjectSummary) {
        val layout = TextInputLayout(this).apply {
            hint = getString(R.string.project_name)
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(project.name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSelection(text?.length ?: 0)
        }
        layout.addView(edit)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename project")
            .setView(layout)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ -> vm.rename(project.id, edit.text?.toString().orEmpty()) }
            .show()
        edit.requestFocus()
    }

    private fun confirmDelete(project: ProjectSummary) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete \"${project.name}\"?")
            .setMessage("The edit is removed from this device. Your original video files are not touched.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> vm.delete(project.id) }
            .show()
    }

    private fun onFileEvent(e: HomeViewModel.FileEvent) {
        when (e) {
            is HomeViewModel.FileEvent.Message -> Snackbar.make(root, e.text, Snackbar.LENGTH_LONG).show()
            is HomeViewModel.FileEvent.Share -> shareFile(e)
            is HomeViewModel.FileEvent.NeedsMedia -> askForMedia(e)
        }
    }

    private fun shareFile(e: HomeViewModel.FileEvent.Share) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", e.file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = VfxFile.MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, e.file.name)
            clipData = ClipData.newRawUri(e.file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Send \"${e.projectName}\""))
    }

    /** Lists the media a project is missing and lets the user pick the files; VVFX matches them by name. */
    private fun askForMedia(e: HomeViewModel.FileEvent.NeedsMedia) {
        val names = e.missing.take(MAX_LISTED).joinToString("\n") { "•  ${it.fileName}" } +
            if (e.missing.size > MAX_LISTED) "\n•  and ${e.missing.size - MAX_LISTED} more" else ""
        val title = when (e.linked) {
            null -> if (e.missing.size == 1) "\"${e.name}\" needs 1 file" else "\"${e.name}\" needs ${e.missing.size} files"
            else -> "Linked ${e.linked}. ${e.missing.size} still missing"
        }
        val body = (if (e.linked == null) "These files aren't on this phone yet. Pick them and VVFX matches them by name.\n\n" else "Pick the rest. A renamed file is matched by its length.\n\n") + names
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setNegativeButton("Later", null)
            .setPositiveButton("Pick files") { _, _ ->
                relinkTarget = e.projectId to e.name
                pickMedia.launchOrSay(this, arrayOf("video/*", "audio/*"))
            }
            .show()
    }

    private companion object {
        const val KEY_PENDING = "pendingImport"
        const val KEY_SAVE = "pendingSave"
        const val KEY_RELINK_ID = "relinkId"
        const val KEY_RELINK_NAME = "relinkName"
        const val MAX_LISTED = 8
    }
}
