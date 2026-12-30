package com.litetv.iptv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.litetv.iptv.R
import com.litetv.iptv.data.Channel
import com.litetv.iptv.data.EpgProgram
import com.litetv.iptv.data.EpgRepository
import com.litetv.iptv.databinding.ItemChannelBinding
import com.litetv.iptv.databinding.ItemEpgRowBinding
import com.litetv.iptv.databinding.ItemGroupBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GroupEntry(
    val key: String,
    val title: String,
    val count: Int
)

class GroupAdapter(
    private val onGroupFocusedOrClicked: (GroupEntry, Boolean) -> Unit
) : RecyclerView.Adapter<GroupAdapter.VH>() {

    private var items: List<GroupEntry> = emptyList()
    // [v1.0.4] Giữ tham chiếu RecyclerView để cập nhật isSelected trực tiếp mà không gọi notifyItemChanged()
    private var attachedRecyclerView: RecyclerView? = null
    var selectedKey: String = ""
        private set

    init {
        // [v1.0.3] Fix focus remote TV: bật stableIds để RecyclerView giữ nguyên focus khi cập nhật item
        setHasStableIds(true)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun getItemId(position: Int): Long = items[position].key.hashCode().toLong()

    // [v1.0.3] Hỗ trợ tìm đúng vị trí nhóm đang chọn để focus khi bấm ◄
    fun indexOfKey(key: String): Int = items.indexOfFirst { it.key == key }

    fun submitList(newItems: List<GroupEntry>, selected: String) {
        items = newItems
        selectedKey = selected
        notifyDataSetChanged()
    }

    // [v1.0.4] Fix mất trỏ khi cuộn cột Nhóm: cập nhật trực tiếp isSelected trên ViewHolder đang hiển thị
    // thay vì gọi notifyItemChanged() trong onFocusChangeListener (tránh kích hoạt requestLayout làm rơi focus)
    private fun updateSelectedKey(newKey: String) {
        if (selectedKey == newKey) return
        val oldIdx = items.indexOfFirst { it.key == selectedKey }
        val newIdx = items.indexOfFirst { it.key == newKey }
        selectedKey = newKey
        val rv = attachedRecyclerView
        if (rv != null) {
            if (oldIdx >= 0) rv.findViewHolderForAdapterPosition(oldIdx)?.itemView?.isSelected = false
            if (newIdx >= 0) rv.findViewHolderForAdapterPosition(newIdx)?.itemView?.isSelected = true
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    // [v1.0.3] Chỉ cập nhật trạng thái isSelected mà không bind lại toàn bộ ViewHolder
    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.itemView.isSelected = items[position].key == selectedKey
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvGroupName.text = item.title
        holder.binding.tvGroupCount.text = item.count.toString()
        holder.itemView.isSelected = item.key == selectedKey

        holder.itemView.setOnClickListener {
            updateSelectedKey(item.key)
            onGroupFocusedOrClicked(item, true)
        }
        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && item.key != selectedKey) {
                updateSelectedKey(item.key)
                onGroupFocusedOrClicked(item, false)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemGroupBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val PAYLOAD_SELECTION = "selection"
    }
}

class ChannelAdapter(
    private val epgRepository: EpgRepository,
    private val isFavorite: (String) -> Boolean,
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelLongClick: (Channel) -> Unit,
    private val onChannelFocused: (Channel) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.VH>() {

    private var items: List<Channel> = emptyList()
    // [v1.0.4] Tách backing field để submitList không gọi notifyDataSetChanged() 2 lần liên tiếp khi đổi nhóm
    private var _playingChannelId: String = ""
    var playingChannelId: String
        get() = _playingChannelId
        set(value) {
            if (_playingChannelId == value) return
            _playingChannelId = value
            notifyDataSetChanged()
        }

    fun submitList(newItems: List<Channel>, currentPlayingId: String) {
        items = newItems
        _playingChannelId = currentPlayingId
        notifyDataSetChanged()
    }

    fun getItemAt(position: Int): Channel? = items.getOrNull(position)

    fun indexOfChannel(channelId: String): Int = items.indexOfFirst { it.id == channelId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ch = items[position]
        val b = holder.binding
        b.tvChNum.text = ch.number.toString()
        b.tvChName.text = ch.name
        b.tvChFav.visibility = if (isFavorite(ch.id)) View.VISIBLE else View.GONE
        b.tvChBadge.text = ch.protocolBadge
        holder.itemView.isSelected = ch.id == playingChannelId

        if (ch.logoUrl.isNotBlank()) {
            b.ivChLogo.load(ch.logoUrl) {
                placeholder(R.drawable.ic_launcher_tv)
                error(R.drawable.ic_launcher_tv)
                size(120, 80)
            }
        } else {
            b.ivChLogo.setImageResource(R.drawable.ic_launcher_tv)
        }

        val nowMs = System.currentTimeMillis()
        val epg = epgRepository.getCurrentProgram(ch.tvgId, nowMs)
        if (epg != null) {
            b.tvChEpg.visibility = View.VISIBLE
            b.tvChEpg.text = epg.title
            b.pbChEpg.visibility = View.VISIBLE
            b.pbChEpg.progress = epg.progressPercent(nowMs)
        } else {
            b.tvChEpg.visibility = View.GONE
            b.pbChEpg.visibility = View.GONE
        }

        holder.itemView.setOnClickListener { onChannelClick(ch) }
        holder.itemView.setOnLongClickListener {
            onChannelLongClick(ch)
            true
        }
        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) onChannelFocused(ch)
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemChannelBinding) : RecyclerView.ViewHolder(binding.root)
}

class EpgPreviewAdapter : RecyclerView.Adapter<EpgPreviewAdapter.VH>() {

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var items: List<EpgProgram> = emptyList()

    fun submitList(newItems: List<EpgProgram>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemEpgRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvEpgStart.text = timeFmt.format(Date(item.startMs))
        holder.binding.tvEpgEnd.text = timeFmt.format(Date(item.endMs))
        holder.binding.tvEpgTitle.text = item.title
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemEpgRowBinding) : RecyclerView.ViewHolder(binding.root)
}
