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

    private const val ASSET_PATH = "metadata/talk_shows.tsv"

    @Volatile
    private var cachedShows: List<TalkShowInfo>? = null
    @Volatile
    private var cachedById: Map<String, TalkShowInfo>? = null
    private val loadLock = Any()

    fun ensureLoaded(context: Context): List<TalkShowInfo> {
        cachedShows?.let { return it }
        synchronized(loadLock) {
            cachedShows?.let { return it }
            val loaded = parseAsset(context.applicationContext)
            val byId = HashMap<String, TalkShowInfo>(loaded.size)
            for (show in loaded) {
                byId[show.showId] = show
            }
            cachedById = byId
            cachedShows = loaded
            return loaded
        }
    }

    fun getShowById(context: Context, showId: String): TalkShowInfo? {
        ensureLoaded(context)
        return cachedById?.get(showId)
    }

    fun getShowsForSeriesAndStation(
        context: Context,
        seriesKeys: Collection<String>,
        stationKey: String
    ): List<TalkShowInfo> {
        val all = ensureLoaded(context)
        val normStation = stationKey.lowercase(Locale.ROOT).removeSuffix(".rpf")
        val normSeries = seriesKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        return all.filter { show ->
            show.seriesKey.lowercase(Locale.ROOT) in normSeries &&
                show.stationKey.lowercase(Locale.ROOT) == normStation
        }
    }

    fun getShowsForSeries(context: Context, seriesKey: String): List<TalkShowInfo> {
        val all = ensureLoaded(context)
        val normSeries = seriesKey.lowercase(Locale.ROOT)
        return all.filter { it.seriesKey.lowercase(Locale.ROOT) == normSeries }
    }

    private fun parseAsset(context: Context): List<TalkShowInfo> {
        val showDrafts = ArrayList<ShowDraft>()
        val episodesByShow = HashMap<String, ArrayList<TalkEpisodeInfo>>()

        try {
            context.assets.open(ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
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
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("TalkShowRepository: Failed loading $ASSET_PATH", e)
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
