package com.sc.gtradio.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.sc.gtradio.R
import kotlin.math.roundToInt
import com.sc.gtradio.databinding.ItemRevampedFeedEyebrowBinding
import com.sc.gtradio.databinding.ItemRevampedFeedMorePillBinding
import com.sc.gtradio.databinding.ItemRevampedFeedSectionHeaderBinding
import com.sc.gtradio.databinding.ItemRevampedFeedSeriesHeaderBinding
import com.sc.gtradio.databinding.ItemRevampedGridCardPairBinding
import com.sc.gtradio.databinding.ItemRevampedLibraryCardBinding
import kotlinx.coroutines.CoroutineScope

/**
 * Horizontal carousel adapter for the Home tab's "Your Libraries" series cards.
 */
class RevampedLibraryCardsAdapter(
    private val imageScope: CoroutineScope,
    private val onSeriesClicked: (RevampedSeriesCatalog, View) -> Unit,
    private val onSeriesLongClicked: (RevampedSeriesCatalog) -> Unit = {}
) : ListAdapter<RevampedSeriesCatalog, RevampedLibraryCardsAdapter.LibraryVH>(DIFF) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).groupId.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LibraryVH {
        val binding = ItemRevampedLibraryCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LibraryVH(binding, imageScope, onSeriesClicked, onSeriesLongClicked)
    }

    override fun onBindViewHolder(holder: LibraryVH, position: Int) {
        holder.bind(getItem(position), position)
    }

    class LibraryVH(
        private val binding: ItemRevampedLibraryCardBinding,
        private val imageScope: CoroutineScope,
        private val onSeriesClicked: (RevampedSeriesCatalog, View) -> Unit,
        private val onSeriesLongClicked: (RevampedSeriesCatalog) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: RevampedSeriesCatalog? = null

        init {
            RevampedArtworkLoader.applyRoundedCornerClip(binding.libraryCardLogo, 10f)
            RevampedArtworkLoader.attachSpringPress(binding.libraryCardRoot, 0.96f)
            binding.libraryCardRoot.setOnClickListener { view ->
                boundItem?.let { onSeriesClicked(it, view) }
            }
            binding.libraryCardRoot.setOnLongClickListener {
                boundItem?.let { onSeriesLongClicked(it) }
                true
            }
        }

        fun bind(item: RevampedSeriesCatalog, position: Int) {
            boundItem = item
            val density = binding.root.resources.displayMetrics.density
            val palette = CARD_GRADIENTS[position % CARD_GRADIENTS.size]
            binding.libraryCardRoot.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                palette
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * density
            }
            binding.libraryCardRoot.clipToOutline = true
            binding.libraryCardDecor.setImageResource(
                if (position % 2 == 0) R.drawable.ic_revamped_decor_waves else R.drawable.ic_revamped_decor_broadcast
            )
            if (item.logoUri != null) {
                binding.libraryCardLogo.visibility = View.VISIBLE
                RevampedArtworkLoader.bindStationOrShowIcon(
                    imageView = binding.libraryCardLogo,
                    scope = imageScope,
                    explicitUri = item.logoUri,
                    seriesName = item.seriesName,
                    label = item.seriesName,
                    fallbackRes = R.drawable.ic_revamped_radio_20,
                    maxDimPx = RevampedArtworkLoader.TARGET_TILE_DIM_PX,
                    seriesSubEra = item.seriesSubEra,
                    seriesFormat = item.seriesFormat,
                    cornerRadiusDp = 10f
                )
            } else {
                RevampedArtworkLoader.clearViewTag(binding.libraryCardLogo)
                binding.libraryCardLogo.visibility = View.GONE
                binding.libraryCardLogo.setImageDrawable(null)
            }
            binding.libraryCardTitle.text = item.seriesName
            val count = item.displayStationCount
            val stillIndexing = item.isIndexing && item.liveStations.isEmpty() && count <= 0
            if (stillIndexing) {
                binding.libraryCardSubtitle.text = "Indexing..."
                binding.libraryCardIndexingSpinner.visibility = View.VISIBLE
            } else if (count < 0) {
                binding.libraryCardSubtitle.text = "Stations"
                binding.libraryCardIndexingSpinner.visibility = View.GONE
            } else {
                binding.libraryCardSubtitle.text = if (count == 1) "1 Station" else "$count Stations"
                binding.libraryCardIndexingSpinner.visibility = View.GONE
            }
        }
    }

    companion object {
        private val CARD_GRADIENTS = arrayOf(
            intArrayOf(Color.parseColor("#7C3AED"), Color.parseColor("#D946EF"), Color.parseColor("#EC4899")),
            intArrayOf(Color.parseColor("#4C1D95"), Color.parseColor("#3B82F6"), Color.parseColor("#38BDF8")),
            intArrayOf(Color.parseColor("#A855F7"), Color.parseColor("#EC4899"), Color.parseColor("#FB7185")),
            intArrayOf(Color.parseColor("#5B21B6"), Color.parseColor("#9333EA"), Color.parseColor("#06B6D4")),
            intArrayOf(Color.parseColor("#6D28D9"), Color.parseColor("#C026D3"), Color.parseColor("#F43F5E"))
        )

        private val DIFF = object : DiffUtil.ItemCallback<RevampedSeriesCatalog>() {
            override fun areItemsTheSame(a: RevampedSeriesCatalog, b: RevampedSeriesCatalog): Boolean =
                a.groupId == b.groupId

            override fun areContentsTheSame(a: RevampedSeriesCatalog, b: RevampedSeriesCatalog): Boolean =
                a.seriesName == b.seriesName &&
                    a.isIndexing == b.isIndexing &&
                    a.displayStationCount == b.displayStationCount &&
                    a.logoUri == b.logoUri
        }
    }
}

/**
 * Single flat high-performance RecyclerView adapter backing Radio, Tracklist, and Series Drill-Down
 * feeds with DiffUtil + stable IDs for 60 fps scrolling.
 */
class RevampedFeedAdapter(
    private val imageScope: CoroutineScope,
    private val onSeriesDrillDown: (groupId: String, mode: RevampedDrillDownMode, anchor: View) -> Unit,
    private val onCardClicked: (RevampedGridCard, View) -> Unit,
    private val onCardLongClicked: (RevampedGridCard) -> Unit = {}
) : ListAdapter<RevampedFeedRow, RecyclerView.ViewHolder>(DIFF) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).stableId

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is RevampedFeedRow.Eyebrow -> TYPE_EYEBROW
        is RevampedFeedRow.SeriesHeader -> TYPE_SERIES_HEADER
        is RevampedFeedRow.SectionHeader -> TYPE_SECTION_HEADER
        is RevampedFeedRow.CardPair -> TYPE_CARD_PAIR
        is RevampedFeedRow.MorePill -> TYPE_MORE_PILL
        is RevampedFeedRow.Divider -> TYPE_DIVIDER
        is RevampedFeedRow.EmptyMessage -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val density = parent.resources.displayMetrics.density
        return when (viewType) {
            TYPE_EYEBROW -> EyebrowVH(ItemRevampedFeedEyebrowBinding.inflate(inflater, parent, false))
            TYPE_SERIES_HEADER -> SeriesHeaderVH(
                ItemRevampedFeedSeriesHeaderBinding.inflate(inflater, parent, false),
                onSeriesDrillDown
            )
            TYPE_SECTION_HEADER -> SectionHeaderVH(
                ItemRevampedFeedSectionHeaderBinding.inflate(inflater, parent, false)
            )
            TYPE_CARD_PAIR -> {
                val binding = ItemRevampedGridCardPairBinding.inflate(inflater, parent, false)
                val padH = (20f * density).toInt()
                binding.root.setPadding(padH, 0, padH, 0)
                CardPairVH(binding, imageScope, onCardClicked, onCardLongClicked)
            }
            TYPE_MORE_PILL -> MorePillVH(
                ItemRevampedFeedMorePillBinding.inflate(inflater, parent, false),
                onSeriesDrillDown
            )
            TYPE_DIVIDER -> {
                val container = FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    val padH = (20f * density).toInt()
                    val padV = (10f * density).toInt()
                    setPadding(padH, padV, padH, padV)
                }
                val line = View(parent.context).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (1f * density).toInt().coerceAtLeast(1)
                    )
                    setBackgroundColor(Color.parseColor("#EAE2FF"))
                }
                container.addView(line)
                SimpleVH(container)
            }
            else -> {
                val tv = TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    val padH = (28f * density).toInt()
                    val padV = (44f * density).toInt()
                    setPadding(padH, padV, padH, padV)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.parseColor("#6B7280"))
                    textSize = 14.5f
                }
                EmptyVH(tv)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is RevampedFeedRow.Eyebrow -> (holder as EyebrowVH).bind(row)
            is RevampedFeedRow.SeriesHeader -> (holder as SeriesHeaderVH).bind(row)
            is RevampedFeedRow.SectionHeader -> (holder as SectionHeaderVH).bind(row)
            is RevampedFeedRow.CardPair -> (holder as CardPairVH).bind(row)
            is RevampedFeedRow.MorePill -> (holder as MorePillVH).bind(row)
            is RevampedFeedRow.Divider -> Unit
            is RevampedFeedRow.EmptyMessage -> (holder as EmptyVH).bind(row)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() &&
            holder is CardPairVH &&
            payloads.all { it == PAYLOAD_ACTIVE_STATE }
        ) {
            val row = getItem(position) as? RevampedFeedRow.CardPair
            if (row != null) {
                holder.bindActiveStateOnly(row)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private class SimpleVH(view: View) : RecyclerView.ViewHolder(view)

    private class EyebrowVH(
        private val binding: ItemRevampedFeedEyebrowBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: RevampedFeedRow.Eyebrow) {
            binding.eyebrowText.text = row.text
        }
    }

    private class EmptyVH(private val tv: TextView) : RecyclerView.ViewHolder(tv) {
        fun bind(row: RevampedFeedRow.EmptyMessage) {
            tv.text = row.message
        }
    }

    private class SeriesHeaderVH(
        private val binding: ItemRevampedFeedSeriesHeaderBinding,
        private val onSeriesDrillDown: (String, RevampedDrillDownMode, View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        private var currentRow: RevampedFeedRow.SeriesHeader? = null

        init {
            binding.seriesHeaderClickRow.setOnClickListener { v ->
                currentRow?.let { onSeriesDrillDown(it.groupId, it.drillDownMode, v) }
            }
        }

        fun bind(row: RevampedFeedRow.SeriesHeader) {
            currentRow = row
            binding.seriesHeaderTitle.text = row.seriesName
            binding.seriesSubLeft.text = row.subLeft
            binding.seriesSubRight.text = row.subRight
        }
    }

    private class SectionHeaderVH(
        private val binding: ItemRevampedFeedSectionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: RevampedFeedRow.SectionHeader) {
            binding.sectionHeaderTitle.text = row.title
            binding.sectionHeaderCount.text = row.countLabel
            binding.sectionHeaderIcon.setImageResource(row.iconRes)
            ImageViewCompat.setImageTintList(
                binding.sectionHeaderIcon,
                ColorStateList.valueOf(row.iconTintColor)
            )
        }
    }

    private class MorePillVH(
        private val binding: ItemRevampedFeedMorePillBinding,
        private val onSeriesDrillDown: (String, RevampedDrillDownMode, View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        private var currentRow: RevampedFeedRow.MorePill? = null

        init {
            RevampedArtworkLoader.attachSpringPress(binding.morePillBtn, 0.95f)
            binding.morePillBtn.setOnClickListener { v ->
                currentRow?.let { onSeriesDrillDown(it.groupId, it.drillDownMode, v) }
            }
        }

        fun bind(row: RevampedFeedRow.MorePill) {
            currentRow = row
        }
    }

    class CardPairVH(
        private val binding: ItemRevampedGridCardPairBinding,
        private val imageScope: CoroutineScope,
        private val onCardClicked: (RevampedGridCard, View) -> Unit,
        private val onCardLongClicked: (RevampedGridCard) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var leftCard: RevampedGridCard? = null
        private var rightCard: RevampedGridCard? = null

        init {
            RevampedArtworkLoader.attachSpringPress(binding.cardLeft, 0.96f)
            RevampedArtworkLoader.attachSpringPress(binding.cardRight, 0.96f)
            binding.cardLeft.setOnClickListener { v -> leftCard?.let { onCardClicked(it, v) } }
            binding.cardRight.setOnClickListener { v -> rightCard?.let { onCardClicked(it, v) } }
            binding.cardLeft.setOnLongClickListener {
                leftCard?.let { onCardLongClicked(it) }
                true
            }
            binding.cardRight.setOnLongClickListener {
                rightCard?.let { onCardLongClicked(it) }
                true
            }
        }

        fun bind(row: RevampedFeedRow.CardPair) {
            leftCard = row.left
            rightCard = row.right
            bindSingleCard(
                cardView = binding.cardLeft,
                artContainer = binding.cardLeftArtContainer,
                iconView = binding.cardLeftIcon,
                episodicPill = binding.cardLeftEpisodicPill,
                activePill = binding.cardLeftActivePill,
                miniEq = binding.cardLeftMiniEq,
                activeBadgeText = binding.cardLeftActiveBadgeText,
                titleView = binding.cardLeftTitle,
                subtitleView = binding.cardLeftSubtitle,
                metaView = binding.cardLeftMeta,
                card = row.left,
                scope = imageScope
            )
            if (row.right != null) {
                binding.cardRight.visibility = View.VISIBLE
                bindSingleCard(
                    cardView = binding.cardRight,
                    artContainer = binding.cardRightArtContainer,
                    iconView = binding.cardRightIcon,
                    episodicPill = binding.cardRightEpisodicPill,
                    activePill = binding.cardRightActivePill,
                    miniEq = binding.cardRightMiniEq,
                    activeBadgeText = binding.cardRightActiveBadgeText,
                    titleView = binding.cardRightTitle,
                    subtitleView = binding.cardRightSubtitle,
                    metaView = binding.cardRightMeta,
                    card = row.right,
                    scope = imageScope
                )
            } else {
                binding.cardRight.visibility = View.INVISIBLE
                binding.cardRightMiniEq.setAnimating(false)
            }
        }

        fun bindActiveStateOnly(row: RevampedFeedRow.CardPair) {
            leftCard = row.left
            rightCard = row.right
            bindSingleCardActiveState(
                cardView = binding.cardLeft,
                activePill = binding.cardLeftActivePill,
                miniEq = binding.cardLeftMiniEq,
                activeBadgeText = binding.cardLeftActiveBadgeText,
                card = row.left
            )
            if (row.right != null) {
                binding.cardRight.visibility = View.VISIBLE
                bindSingleCardActiveState(
                    cardView = binding.cardRight,
                    activePill = binding.cardRightActivePill,
                    miniEq = binding.cardRightMiniEq,
                    activeBadgeText = binding.cardRightActiveBadgeText,
                    card = row.right
                )
            } else {
                binding.cardRight.visibility = View.INVISIBLE
                binding.cardRightMiniEq.setAnimating(false)
            }
        }
    }

    companion object {
        const val PAYLOAD_ACTIVE_STATE = "payload_active_state"

        private const val TYPE_EYEBROW = 1
        private const val TYPE_SERIES_HEADER = 2
        private const val TYPE_SECTION_HEADER = 3
        private const val TYPE_CARD_PAIR = 4
        private const val TYPE_MORE_PILL = 5
        private const val TYPE_DIVIDER = 6
        private const val TYPE_EMPTY = 7

        fun bindSingleCardActiveState(
            cardView: MaterialCardView,
            activePill: View,
            miniEq: RevampedMiniEqView,
            activeBadgeText: TextView,
            card: RevampedGridCard
        ) {
            val density = cardView.resources.displayMetrics.density
            cardView.strokeColor = Color.parseColor(if (card.isActive) "#8B5CF6" else "#E9D5FF")
            cardView.strokeWidth = ((if (card.isActive) 1.7f else 1f) * density).roundToInt().coerceAtLeast(1)
            cardView.setCardBackgroundColor(Color.parseColor(if (card.isActive) "#FBF8FF" else "#FAFFFFFF"))
            if (card.isActive) {
                activePill.visibility = View.VISIBLE
                activeBadgeText.text = card.activeBadgeText
                miniEq.setAnimating(card.isPlaying)
            } else {
                activePill.visibility = View.GONE
                miniEq.setAnimating(false)
            }
        }

        fun bindSingleCard(
            cardView: MaterialCardView,
            artContainer: View,
            iconView: ImageView,
            episodicPill: View,
            activePill: View,
            miniEq: RevampedMiniEqView,
            activeBadgeText: TextView,
            titleView: TextView,
            subtitleView: TextView,
            metaView: TextView,
            card: RevampedGridCard,
            scope: CoroutineScope
        ) {
            bindSingleCardActiveState(cardView, activePill, miniEq, activeBadgeText, card)
            titleView.text = card.title
            subtitleView.text = card.subtitle
            subtitleView.visibility = if (card.subtitle.isBlank()) View.GONE else View.VISIBLE
            metaView.text = card.metaLine
            metaView.visibility = if (card.metaLine.isBlank()) View.GONE else View.VISIBLE
            episodicPill.visibility = if (card.isEpisodic) View.VISIBLE else View.GONE

            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = iconView,
                scope = scope,
                explicitUri = card.iconUri,
                seriesName = card.seriesName,
                label = card.title,
                fallbackRes = card.fallbackIconRes,
                maxDimPx = 320,
                isWideHeader = true,
                backingContainer = artContainer,
                seriesSubEra = card.seriesSubEra,
                seriesFormat = card.seriesFormat,
                mediaId = card.mediaId
            )
        }

        private fun isOnlyActiveStateChanged(oldCard: RevampedGridCard?, newCard: RevampedGridCard?): Boolean {
            if (oldCard == null && newCard == null) return true
            if (oldCard == null || newCard == null) return false
            return oldCard.stableKey == newCard.stableKey &&
                oldCard.title == newCard.title &&
                oldCard.subtitle == newCard.subtitle &&
                oldCard.metaLine == newCard.metaLine &&
                oldCard.seriesName == newCard.seriesName &&
                oldCard.iconUri == newCard.iconUri &&
                oldCard.fallbackIconRes == newCard.fallbackIconRes &&
                oldCard.isEpisodic == newCard.isEpisodic &&
                oldCard.activeBadgeText == newCard.activeBadgeText &&
                oldCard.seriesSubEra == newCard.seriesSubEra &&
                oldCard.seriesFormat == newCard.seriesFormat &&
                oldCard.mediaId == newCard.mediaId
        }

        private val DIFF = object : DiffUtil.ItemCallback<RevampedFeedRow>() {
            override fun areItemsTheSame(a: RevampedFeedRow, b: RevampedFeedRow): Boolean =
                a.stableId == b.stableId

            override fun areContentsTheSame(a: RevampedFeedRow, b: RevampedFeedRow): Boolean =
                a == b

            override fun getChangePayload(oldItem: RevampedFeedRow, newItem: RevampedFeedRow): Any? {
                if (oldItem is RevampedFeedRow.CardPair && newItem is RevampedFeedRow.CardPair) {
                    if (isOnlyActiveStateChanged(oldItem.left, newItem.left) &&
                        isOnlyActiveStateChanged(oldItem.right, newItem.right)
                    ) {
                        return PAYLOAD_ACTIVE_STATE
                    }
                }
                return null
            }
        }
    }
}
