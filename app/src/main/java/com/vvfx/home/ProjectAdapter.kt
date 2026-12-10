package com.vvfx.home

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.vvfx.R
import com.vvfx.core.model.ProjectSummary
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.ui.pressScale

class ProjectAdapter(
    private val thumbnails: ProjectThumbnails,
    private val onOpen: (ProjectSummary) -> Unit,
    private val onMore: (ProjectSummary, View) -> Unit,
) : ListAdapter<ProjectSummary, ProjectAdapter.Holder>(Diff) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).id.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_project, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val poster: ImageView = view.findViewById(R.id.poster)
        private val aspect: TextView = view.findViewById(R.id.aspect)
        private val duration: TextView = view.findViewById(R.id.duration)
        private val name: TextView = view.findViewById(R.id.name)
        private val edited: TextView = view.findViewById(R.id.edited)
        private val more: View = view.findViewById(R.id.moreButton)

        init {
            view.pressScale()
            view.setOnClickListener { current()?.let(onOpen) }
            more.setOnClickListener { v -> current()?.let { onMore(it, v) } }
        }

        private fun current(): ProjectSummary? =
            bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { getItem(it) }

        fun bind(item: ProjectSummary) {
            name.text = item.name
            aspect.text = item.canvas.label
            duration.text = if (item.durationUs > 0) TimeFormat.short(item.durationUs) else "Empty"
            edited.text = DateUtils.getRelativeTimeSpanString(
                item.updatedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE,
            )
            val width = itemView.width.takeIf { it > 0 } ?: itemView.resources.displayMetrics.widthPixels / 2
            thumbnails.bind(item.thumbnailUri, poster, width)
            more.contentDescription = "More options for ${item.name}"
        }
    }

    private object Diff : DiffUtil.ItemCallback<ProjectSummary>() {
        override fun areItemsTheSame(a: ProjectSummary, b: ProjectSummary) = a.id == b.id
        override fun areContentsTheSame(a: ProjectSummary, b: ProjectSummary) = a == b
    }
}
