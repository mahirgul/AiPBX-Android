package com.mhrgl.aipbx.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.databinding.ItemExternalThreadBinding
import com.mhrgl.aipbx.model.ExternalThread

class ExternalThreadAdapter(
    private val onClick: (ExternalThread) -> Unit
) : ListAdapter<ExternalThread, ExternalThreadAdapter.VH>(DIFF) {

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ExternalThread>() {
            override fun areItemsTheSame(oldItem: ExternalThread, newItem: ExternalThread): Boolean =
                oldItem.channel == newItem.channel && oldItem.threadId == newItem.threadId

            override fun areContentsTheSame(oldItem: ExternalThread, newItem: ExternalThread): Boolean =
                oldItem == newItem
        }
    }

    inner class VH(val binding: ItemExternalThreadBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemExternalThreadBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        val displayName = item.peerName.ifBlank { item.peerId.ifBlank { item.channelLabel } }
        val color = ExternalChannelUi.colorInt(item.channelColor, item.channelIcon)

        b.tvExtAvatar.text = displayName.trim().take(1).uppercase().ifEmpty { "?" }
        b.tvExtAvatar.backgroundTintList = ColorStateList.valueOf(0xFF475569.toInt())
        b.flExtProviderBadge.backgroundTintList = ColorStateList.valueOf(color)
        b.ivExtProviderIcon.setImageResource(ExternalChannelUi.iconRes(item.channelIcon))

        b.tvExtPeerName.text = displayName
        b.tvExtTime.text = ExternalChannelUi.shortTimestamp(item.lastMessageAt)

        val sub = if (item.accountLabel.isNotBlank()) {
            "${item.channelLabel} · ${item.accountLabel}"
        } else {
            item.channelLabel
        }
        b.tvExtChannelSub.text = sub
        b.tvExtChannelSub.setTextColor(color)

        when (item.status) {
            "unassigned" -> {
                b.tvExtStatusPill.visibility = View.VISIBLE
                b.tvExtStatusPill.text = ctx.getString(R.string.ext_status_queue)
                b.tvExtStatusPill.backgroundTintList = ColorStateList.valueOf(0xFFF59E0B.toInt())
            }
            "closed" -> {
                b.tvExtStatusPill.visibility = View.VISIBLE
                b.tvExtStatusPill.text = ctx.getString(R.string.ext_status_closed)
                b.tvExtStatusPill.backgroundTintList = ColorStateList.valueOf(0xFF64748B.toInt())
            }
            else -> {
                b.tvExtStatusPill.visibility = View.GONE
            }
        }

        b.tvExtPreview.text = item.lastPreview.ifBlank { item.peerId }

        if (item.unreadCount > 0) {
            b.tvExtUnread.visibility = View.VISIBLE
            b.tvExtUnread.text = if (item.unreadCount > 99) "99+" else item.unreadCount.toString()
        } else {
            b.tvExtUnread.visibility = View.GONE
        }

        b.root.setOnClickListener { onClick(item) }
    }
}
