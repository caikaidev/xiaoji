package com.fuji.xiaoji.settings

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.fuji.xiaoji.R

enum class SettingsDestination { HOME, VOICE, CONNECTION, PERMISSIONS, VEHICLE_PLATE, CAMERA_PREVIEW, CAMERA, DIAGNOSTICS, OPEN_APP_TEST, UPLOAD_LOGS, ABOUT }

sealed interface SettingsRow {
    data class Header(@StringRes val title: Int) : SettingsRow
    data class Entry(
        val destination: SettingsDestination,
        @StringRes val title: Int,
        val summary: String,
        @DrawableRes val icon: Int,
    ) : SettingsRow
}

/** 入口以数据声明，后续新增设置只需新增目标页面和一行入口。 */
class SettingsAdapter(private val onClick: (SettingsDestination) -> Unit) :
    ListAdapter<SettingsRow, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<SettingsRow>() {
        override fun areItemsTheSame(oldItem: SettingsRow, newItem: SettingsRow): Boolean = when {
            oldItem is SettingsRow.Header && newItem is SettingsRow.Header -> oldItem.title == newItem.title
            oldItem is SettingsRow.Entry && newItem is SettingsRow.Entry -> oldItem.destination == newItem.destination
            else -> false
        }

        override fun areContentsTheSame(oldItem: SettingsRow, newItem: SettingsRow) = oldItem == newItem
    }) {

    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun getItemViewType(position: Int): Int = if (getItem(position) is SettingsRow.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) HeaderHolder(inflater.inflate(R.layout.item_settings_header, parent, false))
        else EntryHolder(inflater.inflate(R.layout.item_settings_entry, parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is SettingsRow.Header -> (holder as HeaderHolder).bind(row)
            is SettingsRow.Entry -> (holder as EntryHolder).bind(row)
        }
    }

    private class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        fun bind(row: SettingsRow.Header) {
            (itemView as TextView).setText(row.title)
            ViewCompat.setAccessibilityHeading(itemView, true)
        }
    }

    private inner class EntryHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title = view.findViewById<TextView>(R.id.settings_item_title)
        private val summary = view.findViewById<TextView>(R.id.settings_item_summary)
        private val icon = view.findViewById<ImageView>(R.id.settings_item_icon)

        fun bind(row: SettingsRow.Entry) {
            title.setText(row.title)
            summary.text = row.summary
            icon.setImageResource(row.icon)
            itemView.contentDescription = "${title.text}，${row.summary}"
            itemView.setOnClickListener { onClick(row.destination) }
        }
    }
}
