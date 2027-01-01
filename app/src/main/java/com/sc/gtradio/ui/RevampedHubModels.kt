package com.sc.gtradio.ui

import android.net.Uri

enum class RevampedHubTab(val index: Int) {
    HOME(0),
    RADIO(1),
    TRACKLIST(2)
}

enum class RevampedTracklistFilter {
    MUSIC,
    PODCAST_TALK
}

enum class RevampedDrillDownMode {
    RADIO,
    TRACKLIST_MUSIC,
    TRACKLIST_PODCAST_TALK
}

data class RevampedLiveStationItem(
    val mediaId: String,
    val groupId: String,
    val seriesName: String,
    val stationName: String,
    val subtitle: String,
    val iconUri: Uri?,
    val isTalkStation: Boolean = false,
    val djHost: String = "",
    val genre: String = "",
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val radioConfKey: String = "",
    val owningGroupId: String = "",
    val owningSeriesId: String = "",
    val owningFolderUri: String = "",
    val owningIconFolder: String = "",
    val owningRadioConfUri: String? = null
)

data class RevampedTracklistStationItem(
    val stationBrowseId: String,
    val rawStationId: String,
    val groupId: String,
    val seriesName: String,
    val stationName: String,
    val genre: String,
    val trackCount: Int,
    val subtitle: String,
    val iconUri: Uri?,
    val sectionKind: String = "STATION", // STATION, MIX, AMBIENT
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val radioConfKey: String = "",
    val owningGroupId: String = "",
    val owningSeriesId: String = "",
    val owningFolderUri: String = "",
    val owningIconFolder: String = "",
    val owningRadioConfUri: String? = null
)

data class RevampedShowItem(
    val showBrowseId: String,
    val groupId: String,
    val seriesName: String,
    val title: String,
    val host: String,
    val networkLabel: String,
    val description: String,
    val episodeCount: Int,
    val totalDurationSec: Int,
    val isPodcast: Boolean,
    val iconUri: Uri?,
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val radioConfKey: String = "",
    val owningGroupId: String = "",
    val owningSeriesId: String = "",
    val owningFolderUri: String = "",
    val owningIconFolder: String = "",
    val owningRadioConfUri: String? = null
)

data class RevampedSeriesCatalog(
    val groupId: String,
    val seriesName: String,
    val isIndexing: Boolean,
    val logoUri: Uri?,
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val seriesId: String = "",
    val folderUri: String = "",
    val baseDisplayName: String = "",
    val customDisplayName: String? = null,
    val radioConfUri: String? = null,
    val iconFolder: String = "icons",
    val owningGroupId: String = "",
    val episodicOwningGroupId: String = "",
    val episodicOwningSeriesId: String = "",
    val episodicOwningFolderUri: String = "",
    val episodicOwningIconFolder: String = "icons",
    val episodicOwningRadioConfUri: String? = null,
    val knownStationCount: Int = -1,
    val liveStationsLoaded: Boolean = false,
    val liveStations: List<RevampedLiveStationItem> = emptyList(),
    val musicStations: List<RevampedTracklistStationItem> = emptyList(),
    val clubMixes: List<RevampedTracklistStationItem> = emptyList(),
    val ambientCollections: List<RevampedTracklistStationItem> = emptyList(),
    val talkShows: List<RevampedShowItem> = emptyList(),
    val podcastShows: List<RevampedShowItem> = emptyList(),
    val tracklistLoaded: Boolean = false
) {
    val allShows: List<RevampedShowItem>
        get() = podcastShows + talkShows

    val displayStationCount: Int
        get() = when {
            liveStations.isNotEmpty() -> liveStations.size
            knownStationCount >= 0 -> knownStationCount
            liveStationsLoaded -> 0
            else -> -1
        }
}

/**
 * Compact card representation rendered in 2-column paired rows across Radio, Tracklist,
 * and Series Drill-Down feeds (keeping one flat RecyclerView for 60 fps scrolling).
 */
data class RevampedGridCard(
    val stableKey: String,
    val title: String,
    val subtitle: String,
    val metaLine: String = "",
    val seriesName: String,
    val iconUri: Uri?,
    val fallbackIconRes: Int,
    val showLiveDot: Boolean = false,
    val isEpisodic: Boolean = false,
    val activeBadgeText: String = "On Air",
    val isActive: Boolean,
    val isPlaying: Boolean,
    val payload: Any,
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val mediaId: String = ""
)

sealed class RevampedFeedRow(val stableId: Long) {
    data class Eyebrow(val text: String) : RevampedFeedRow(("eyebrow|$text").hashCode().toLong())

    data class SeriesHeader(
        val groupId: String,
        val seriesName: String,
        val subLeft: String,
        val subRight: String,
        val drillDownMode: RevampedDrillDownMode
    ) : RevampedFeedRow(("hdr|$groupId|$drillDownMode").hashCode().toLong())

    data class SectionHeader(
        val key: String,
        val title: String,
        val countLabel: String,
        val iconRes: Int,
        val iconTintColor: Int
    ) : RevampedFeedRow(("sec|$key").hashCode().toLong())

    data class CardPair(
        val rowKey: String,
        val left: RevampedGridCard,
        val right: RevampedGridCard?
    ) : RevampedFeedRow(("pair|$rowKey").hashCode().toLong())

    data class MorePill(
        val groupId: String,
        val drillDownMode: RevampedDrillDownMode
    ) : RevampedFeedRow(("more|$groupId|$drillDownMode").hashCode().toLong())

    data class Divider(val key: String) : RevampedFeedRow(("div|$key").hashCode().toLong())

    data class EmptyMessage(val message: String) : RevampedFeedRow(("empty|$message").hashCode().toLong())
}
