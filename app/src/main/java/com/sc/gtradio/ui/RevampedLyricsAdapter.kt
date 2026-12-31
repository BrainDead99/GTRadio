package com.sc.gtradio.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sc.gtradio.databinding.ItemRevampedLyricLineBinding
import com.sc.gtradio.media.lyrics.LyricLine
import kotlin.math.roundToInt

/**
 * Line-by-line Pearl-Aurora Lyrics RecyclerView adapter supporting both:
 * - Synced Mode: bold Aurora-violet/obsidian active line, softly faded past lines (~35% alpha),
 *   and subtle upcoming lines (~55% alpha), with low-allocation 2-row payload updates.
 * - Plain Fallback Mode: clean readable static scrollable lyrics with zero fake highlighting.
 */
class RevampedLyricsAdapter(
    private val onLineClicked: (index: Int, timeMs: Long?) -> Unit
) : RecyclerView.Adapter<RevampedLyricsAdapter.LyricLineVH>() {

    private var syncedLines: List<LyricLine> = emptyList()
    private var plainLines: List<String> = emptyList()
    private var syncedMode: Boolean = false
    private var activeIndex: Int = -1

    fun submitSynced(lines: List<LyricLine>, currentActiveIndex: Int) {
        syncedLines = lines
        plainLines = emptyList()
        syncedMode = true
        activeIndex = currentActiveIndex
        notifyDataSetChanged()
    }

    fun submitPlain(lines: List<String>) {
        syncedLines = emptyList()
        plainLines = lines
        syncedMode = false
        activeIndex = -1
        notifyDataSetChanged()
    }

    fun clear() {
        if (syncedLines.isEmpty() && plainLines.isEmpty()) return
        syncedLines = emptyList()
        plainLines = emptyList()
        syncedMode = false
        activeIndex = -1
        notifyDataSetChanged()
    }

    /**
     * Updates the highlighted line index using payload-only rebinds so scrolling stays 60 fps.
     */
    fun updateActiveIndex(newIndex: Int) {
        if (!syncedMode || newIndex == activeIndex) return
        val oldIndex = activeIndex
        activeIndex = newIndex
        if (oldIndex in syncedLines.indices) {
            notifyItemChanged(oldIndex, PAYLOAD_ACTIVE_STATE)
        }
        if (newIndex in syncedLines.indices) {
            notifyItemChanged(newIndex, PAYLOAD_ACTIVE_STATE)
        }
    }

    override fun getItemCount(): Int = if (syncedMode) syncedLines.size else plainLines.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LyricLineVH {
        val binding = ItemRevampedLyricLineBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LyricLineVH(binding)
    }

    override fun onBindViewHolder(holder: LyricLineVH, position: Int) {
        bindInternal(holder, position)
    }

    override fun onBindViewHolder(holder: LyricLineVH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_ACTIVE_STATE } && syncedMode) {
            holder.applySyncedStyle(position, activeIndex)
            return
        }
        bindInternal(holder, position)
    }

    private fun bindInternal(holder: LyricLineVH, position: Int) {
        val density = holder.itemView.resources.displayMetrics.density
        if (syncedMode) {
            val line = syncedLines[position]
            holder.binding.lyricLineRoot.isClickable = true
            holder.binding.lyricLineRoot.setPadding(
                (6f * density).roundToInt(),
                (9f * density).roundToInt(),
                (6f * density).roundToInt(),
                (9f * density).roundToInt()
            )
            holder.binding.lyricLineText.text = line.text
            holder.applySyncedStyle(position, activeIndex)
            holder.binding.lyricLineRoot.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in syncedLines.indices) {
                    onLineClicked(pos, syncedLines[pos].timeMs)
                }
            }
        } else {
            val text = plainLines[position]
            holder.binding.lyricLineRoot.isClickable = false
            holder.binding.lyricLineRoot.setOnClickListener(null)
            if (text.isBlank()) {
                holder.binding.lyricLineText.text = ""
                holder.binding.lyricLineRoot.setPadding(0, (6f * density).roundToInt(), 0, (6f * density).roundToInt())
            } else {
                holder.binding.lyricLineRoot.setPadding(
                    (6f * density).roundToInt(),
                    (7f * density).roundToInt(),
                    (6f * density).roundToInt(),
                    (7f * density).roundToInt()
                )
                holder.binding.lyricLineText.text = text
                holder.binding.lyricLineText.setTypeface(null, Typeface.NORMAL)
                holder.binding.lyricLineText.setTextColor(COLOR_PLAIN)
                holder.binding.lyricLineText.alpha = 0.90f
            }
        }
    }

    class LyricLineVH(val binding: ItemRevampedLyricLineBinding) : RecyclerView.ViewHolder(binding.root) {
        fun applySyncedStyle(position: Int, activeIndex: Int) {
            val tv = binding.lyricLineText
            when {
                position == activeIndex -> {
                    tv.setTypeface(null, Typeface.BOLD)
                    tv.setTextColor(COLOR_ACTIVE_VIOLET)
                    tv.alpha = 1.0f
                }
                activeIndex >= 0 && position < activeIndex -> {
                    tv.setTypeface(null, Typeface.NORMAL)
                    tv.setTextColor(COLOR_OBSIDIAN)
                    tv.alpha = 0.35f
                }
                else -> {
                    tv.setTypeface(null, Typeface.NORMAL)
                    tv.setTextColor(COLOR_OBSIDIAN)
                    tv.alpha = 0.56f
                }
            }
        }
    }

    companion object {
        private const val PAYLOAD_ACTIVE_STATE = "active_state"
        private val COLOR_ACTIVE_VIOLET = Color.parseColor("#6D28D9")
        private val COLOR_OBSIDIAN = Color.parseColor("#0F0D1A")
        private val COLOR_PLAIN = Color.parseColor("#1F2937")
    }
}
