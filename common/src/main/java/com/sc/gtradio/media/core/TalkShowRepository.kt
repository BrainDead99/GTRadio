package com.sc.gtradio.media.core

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

data class TalkEpisodeInfo(
    val showId: String,
    val order: Int,
    val audioKey: String,
    val episodeTitle: String,
    val guests: String,
    val durationSec: Int,
    val description: String
)

data class TalkShowInfo(
    val seriesKey: String,
    val stationKey: String,
    val showId: String,
    val showTitle: String,
    val host: String,
    val stationLabel: String,
    val description: String,
    val episodes: List<TalkEpisodeInfo>
)

/**
 * Loads and caches bundled offline talk-show & episode metadata from assets/metadata/talk_shows.tsv.
 */
object TalkShowRepository {

    const val SERIES_GEN4_RPF9 = "gen4_rpf9"
    private const val ASSET_PATH = "metadata/talk_shows.tsv"

    @Volatile
    private var cachedShows: List<TalkShowInfo>? = null
    @Volatile
    private var cachedById: Map<String, TalkShowInfo>? = null
    @Volatile
    private var cachedEpisodesByShow: Map<String, Map<String, TalkEpisodeInfo>>? = null
    @Volatile
    private var cachedEpisodesByShowOrder: Map<String, Map<Int, TalkEpisodeInfo>>? = null
    private val loadLock = Any()

    fun isLoaded(): Boolean = cachedShows != null

    fun ensureLoaded(context: Context): List<TalkShowInfo> {
        cachedShows?.let { return it }
        synchronized(loadLock) {
            cachedShows?.let { return it }
            val loaded = parseAsset(context.applicationContext)
            indexShowsLocked(loaded)
            return loaded
        }
    }

    fun getShowById(context: Context, showId: String): TalkShowInfo? {
        ensureLoaded(context)
        return cachedById?.get(showId)
    }

    fun getShowById(showId: String): TalkShowInfo? = cachedById?.get(showId)

    fun getCachedShowById(showId: String): TalkShowInfo? = cachedById?.get(showId)

    fun findEpisode(context: Context, showId: String, audioKey: String): TalkEpisodeInfo? {
        ensureLoaded(context)
        return findEpisode(showId, audioKey)
    }

    fun findEpisode(showId: String, audioKey: String): TalkEpisodeInfo? {
        if (showId.isBlank() || audioKey.isBlank()) return null
        return cachedEpisodesByShow?.get(showId)?.get(audioKey.lowercase(Locale.ROOT))
    }

    fun findEpisodeWithFallback(
        context: Context,
        showId: String,
        primaryAudioKey: String?,
        fallbackAudioKey: String?
    ): TalkEpisodeInfo? {
        ensureLoaded(context)
        return findCachedEpisodeWithFallback(showId, primaryAudioKey, fallbackAudioKey)
    }

    fun findCachedEpisodeWithFallback(
        showId: String,
        primaryAudioKey: String?,
        fallbackAudioKey: String?
    ): TalkEpisodeInfo? {
        if (!primaryAudioKey.isNullOrBlank()) {
            findEpisode(showId, primaryAudioKey)?.let { return it }
        }
        if (!fallbackAudioKey.isNullOrBlank()) {
            findEpisode(showId, fallbackAudioKey)?.let { return it }
        }
        return null
    }

    fun findPodcastEpisode(
        context: Context,
        channelId: String,
        trackId: Int,
        episodeOrder: Int
    ): TalkEpisodeInfo? {
        ensureLoaded(context)
        return findCachedPodcastEpisode(channelId, trackId, episodeOrder)
    }

    fun findCachedPodcastEpisode(
        channelId: String,
        trackId: Int,
        episodeOrder: Int
    ): TalkEpisodeInfo? {
        val showId = rpf9PodcastShowId(channelId)
        val primaryKey = if (trackId > 1) "tid_$trackId" else null
        val fallbackKey = if (episodeOrder > 0) "ep_$episodeOrder" else null
        findCachedEpisodeWithFallback(showId, primaryKey, fallbackKey)?.let { return it }
        if (episodeOrder > 0) {
            return cachedEpisodesByShowOrder?.get(showId)?.get(episodeOrder)
        }
        return null
    }

    fun rpf9TalkShowId(trackId: Int): String = "rpf9_talk_$trackId"

    fun rpf9TalkShowIdFromDynamicId(dynamicShowId: String): String? {
        if (dynamicShowId.startsWith("rpf9_talk_")) return dynamicShowId
        val marker = "_show_"
        val idx = dynamicShowId.lastIndexOf(marker)
        if (idx < 0) return null
        val tid = dynamicShowId.substring(idx + marker.length).toIntOrNull() ?: return null
        return if (tid > 1) rpf9TalkShowId(tid) else null
    }

    fun rpf9PodcastShowId(channelId: String): String = "rpf9_podcast_$channelId"

    fun getShowsForSeriesAndStation(
        context: Context,
        seriesKeys: Collection<String>,
        stationKey: String
    ): List<TalkShowInfo> {
        ensureLoaded(context)
        return getCachedShowsForSeriesAndStation(seriesKeys, stationKey)
    }

    fun getCachedShowsForSeriesAndStation(
        seriesKeys: Collection<String>,
        stationKey: String
    ): List<TalkShowInfo> {
        val all = cachedShows ?: return emptyList()
        val normStation = stationKey.lowercase(Locale.ROOT).removeSuffix(".rpf")
        val normSeries = seriesKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        return all.filter { show ->
            show.seriesKey.lowercase(Locale.ROOT) in normSeries &&
                show.stationKey.lowercase(Locale.ROOT) == normStation
        }
    }

    fun getShowsForSeries(context: Context, seriesKey: String): List<TalkShowInfo> {
        ensureLoaded(context)
        return getCachedShowsForSeries(seriesKey)
    }

    fun getCachedShowsForSeries(seriesKey: String): List<TalkShowInfo> {
        val all = cachedShows ?: return emptyList()
        val normSeries = seriesKey.lowercase(Locale.ROOT)
        return all.filter { it.seriesKey.lowercase(Locale.ROOT) == normSeries }
    }

    internal fun loadForTest(reader: BufferedReader): List<TalkShowInfo> {
        synchronized(loadLock) {
            val loaded = parseReader(reader)
            indexShowsLocked(loaded)
            return loaded
        }
    }

    internal fun clearCacheForTest() {
        synchronized(loadLock) {
            cachedShows = null
            cachedById = null
            cachedEpisodesByShow = null
            cachedEpisodesByShowOrder = null
        }
    }

    private fun indexShowsLocked(loaded: List<TalkShowInfo>) {
        val byId = HashMap<String, TalkShowInfo>(loaded.size)
        val epsByShow = HashMap<String, Map<String, TalkEpisodeInfo>>(loaded.size)
        val epsByOrder = HashMap<String, Map<Int, TalkEpisodeInfo>>(loaded.size)
        for (show in loaded) {
            byId[show.showId] = show
            if (show.episodes.isNotEmpty()) {
                val keyMap = HashMap<String, TalkEpisodeInfo>(show.episodes.size)
                val orderMap = HashMap<Int, TalkEpisodeInfo>(show.episodes.size)
                for (ep in show.episodes) {
                    keyMap[ep.audioKey.lowercase(Locale.ROOT)] = ep
                    orderMap.putIfAbsent(ep.order, ep)
                }
                epsByShow[show.showId] = keyMap
                epsByOrder[show.showId] = orderMap
            }
        }
        cachedById = byId
        cachedEpisodesByShow = epsByShow
        cachedEpisodesByShowOrder = epsByOrder
        cachedShows = loaded
    }

    private fun parseAsset(context: Context): List<TalkShowInfo> {
        return try {
            context.assets.open(ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    parseReader(reader)
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("TalkShowRepository: Failed loading $ASSET_PATH", e)
            emptyList()
        }
    }

    internal fun parseReader(reader: BufferedReader): List<TalkShowInfo> {
        val showDrafts = ArrayList<ShowDraft>()
        val episodesByShow = HashMap<String, ArrayList<TalkEpisodeInfo>>()

        reader.forEachLine { rawLine ->
            val line = rawLine.trimEnd('\r', '\n')
            if (line.isBlank() || line.startsWith("#")) return@forEachLine
            val cols = line.split('|')
            when (cols.firstOrNull()) {
                "SHOW" -> {
                    if (cols.size >= 8) {
                        showDrafts.add(
                            ShowDraft(
                                seriesKey = cols[1].trim(),
                                stationKey = cols[2].trim(),
                                showId = cols[3].trim(),
                                showTitle = cols[4].trim(),
                                host = cols[5].trim(),
                                stationLabel = cols[6].trim(),
                                description = cols[7].trim()
                            )
                        )
                    }
                }
                "EPISODE" -> {
                    if (cols.size >= 8) {
                        val showId = cols[1].trim()
                        val order = cols[2].trim().toIntOrNull() ?: 0
                        val durationSec = cols[6].trim().toIntOrNull() ?: 0
                        val ep = TalkEpisodeInfo(
                            showId = showId,
                            order = order,
                            audioKey = cols[3].trim(),
                            episodeTitle = cols[4].trim(),
                            guests = cols[5].trim(),
                            durationSec = durationSec,
                            description = cols[7].trim()
                        )
                        episodesByShow.getOrPut(showId) { ArrayList() }.add(ep)
                    }
                }
            }
        }

        return showDrafts.map { draft ->
            val eps = episodesByShow[draft.showId]?.sortedBy { it.order } ?: emptyList()
            TalkShowInfo(
                seriesKey = draft.seriesKey,
                stationKey = draft.stationKey,
                showId = draft.showId,
                showTitle = draft.showTitle,
                host = draft.host,
                stationLabel = draft.stationLabel,
                description = draft.description,
                episodes = eps
            )
        }
    }

    private data class ShowDraft(
        val seriesKey: String,
        val stationKey: String,
        val showId: String,
        val showTitle: String,
        val host: String,
        val stationLabel: String,
        val description: String
    )
}
