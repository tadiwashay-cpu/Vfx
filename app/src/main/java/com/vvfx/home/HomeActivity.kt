package com.vvfx.home

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.PopupMenu
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.vvfx.R
import com.vvfx.core.model.ProjectSummary
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.feature.editor.EditorActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Launcher screen: the project grid and the entry point for new projects. */
@AndroidEntryPoint
class HomeActivity : AppCompatActivity() {

    private val vm: HomeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        val root = findViewById<View>(R.id.homeRoot)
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
                    vm.open.collect { id -> startActivity(EditorActivity.intent(this@HomeActivity, id)) }
                }
            }
        }
    }

    private fun showNewProject() {
        NewProjectSheet(this, vm.defaultName()) { name, canvas, fps -> vm.create(name, canvas, fps) }.show()
    }

    private fun showProjectMenu(project: ProjectSummary, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 0, 0, "Open")
            menu.add(0, 1, 1, "Rename")
            menu.add(0, 2, 2, "Delete")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> startActivity(EditorActivity.intent(this@HomeActivity, project.id))
                    1 -> showRename(project)
                    2 -> confirmDelete(project)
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
}
