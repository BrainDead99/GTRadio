package com.sc.gtradio.media.core

import com.sc.gtradio.media.GTRadioPlayer
import java.util.Locale

data class TracklistTrack(
    val id: String,
    val title: String,
    val artist: String,
    val stationName: String,
    val maxYear: Int,
    val skipAlbumArt: Boolean = false
)

interface TracklistCapableStation : RadioStation {
    fun supportsTracklist(): Boolean
    fun getCleanTracks(): List<TracklistTrack>
    fun playCleanTrack(
        trackId: String,
        player: GTRadioPlayer,
        onTrackFinished: () -> Unit,
        onMetadataReady: (title: String, artist: String, album: String, maxYear: Int) -> Unit
    )
    fun stopCleanTrackPlayback()
}

data class TalkEpisodeItem(
    val showId: String,
    val episodeKey: String,
    val showTitle: String,
    val episodeTitle: String,
    val host: String,
    val guests: String,
    val stationLabel: String,
    val durationSec: Int,
    val description: String,
    val isPodcast: Boolean = false
)

interface TalkTracklistCapableStation : RadioStation {
    fun supportsTalkTracklist(): Boolean
    fun getTalkSeriesKeys(): List<String>
    fun getTalkStationKey(): String
    fun getAvailableTalkEpisodeKeys(): Set<String>
    fun getTalkEpisodeDurationSec(audioKey: String): Int? = null
    /**
     * Optional dynamic talk-show catalog for archive formats whose show/episode structure is
     * discovered directly from binary containers rather than bundled metadata tables.
     * Returning `null` falls back to [TalkShowRepository].
     */
    fun getDynamicTalkShows(): List<TalkShowInfo>? = null
    fun playTalkEpisode(
        audioKey: String,
        player: GTRadioPlayer,
        onEpisodeFinished: () -> Unit,
        onMetadataReady: (durationMs: Long) -> Unit
    )
    fun stopTalkEpisodePlayback()
}

object TracklistContract {
    const val ROOT_ID = "tracklist_root"
    const val GROUP_PREFIX = "tracklist_group::"
    const val STATION_PREFIX = "tracklist_station::"
    const val SONG_PREFIX = "tracklist_song::"
    const val TALK_DIVIDER_PREFIX = "tracklist_talk_divider::"
    const val TALK_SHOW_PREFIX = "tracklist_talk_show::"
    const val TALK_EPISODE_PREFIX = "tracklist_talk_ep::"
    const val PODCAST_DIVIDER_PREFIX = "tracklist_podcast_divider::"
    const val PODCAST_SHOW_PREFIX = "tracklist_podcast_show::"
    const val PODCAST_EPISODE_PREFIX = "tracklist_podcast_ep::"
    const val MIX_DIVIDER_PREFIX = "tracklist_mix_divider::"
    const val AMBIENT_DIVIDER_PREFIX = "tracklist_ambient_divider::"
    // Pipe-delimited virtual Tracklist station IDs (never contain "::" so SONG_PREFIX splitting stays exact)
    const val RPF9_MIX_STATION_PREFIX = "rpf9_mix|"
    const val RPF9_AMBIENT_STATION_PREFIX = "rpf9_ambient|"
    const val RPF3_AMBIENT_STATION_PREFIX = "rpf3_ambient|"
    const val RPF7_AMBIENT_STATION_PREFIX = "rpf7_ambient|"
    const val ACTION_TOGGLE_SHUFFLE = "com.sc.gtradio.ACTION_TOGGLE_SHUFFLE"
    const val ACTION_CYCLE_REPEAT = "com.sc.gtradio.ACTION_CYCLE_REPEAT"
    const val ACTION_SEEK_BACK_15 = "com.sc.gtradio.ACTION_SEEK_BACK_15"
    const val ACTION_SEEK_FORWARD_15 = "com.sc.gtradio.ACTION_SEEK_FORWARD_15"
    const val REPEAT_MODE_NONE = 0
    const val REPEAT_MODE_ONE = 1
    const val REPEAT_MODE_ALL = 2
    const val ITEM_TYPE_STATION = "STATION"
    const val ITEM_TYPE_TALK_DIVIDER = "TALK_DIVIDER"
    const val ITEM_TYPE_TALK_SHOW = "TALK_SHOW"
    const val ITEM_TYPE_TALK_EPISODE = "TALK_EPISODE"
    const val EXTRA_ITEM_TYPE = "gtradio_tracklist_item_type"
    const val EXTRA_IS_TALK_EPISODE = "gtradio_is_talk_episode"
    const val EXTRA_IS_PODCAST_EPISODE = "gtradio_is_podcast_episode"
    const val EXTRA_SHOW_HOST = "gtradio_show_host"
    const val EXTRA_SHOW_DESCRIPTION = "gtradio_show_description"
    const val EXTRA_EPISODE_GUESTS = "gtradio_episode_guests"
    const val EXTRA_EPISODE_DURATION_SEC = "gtradio_episode_duration_sec"
    const val EXTRA_STATION_LABEL = "gtradio_station_label"
    const val EXTRA_EPISODE_COUNT = "gtradio_episode_count"
    const val EXTRA_TOTAL_DURATION_SEC = "gtradio_total_duration_sec"
    const val EXTRA_PLAYBACK_MODE = "com.sc.gtradio.EXTRA_PLAYBACK_MODE"
    const val EXTRA_SHUFFLE_ENABLED = "gtradio_shuffle_enabled"
    const val EXTRA_REPEAT_MODE = "gtradio_repeat_mode"
    const val EXTRA_STATION_ID = "gtradio_station_id"
    const val EXTRA_STATION_NAME = "station_name"
    const val EXTRA_STATION_TRACK_COUNT = "station_track_count"
    const val EXTRA_TRACK_ID = "gtradio_track_id"
    const val EXTRA_TRACK_TITLE = "track_title"
    const val EXTRA_TRACK_ARTIST = "track_artist"
    const val EXTRA_TRACK_ALBUM = "track_album"
    const val EXTRA_TRACK_MAX_YEAR = "track_max_year"
    const val EXTRA_TRACK_COUNT = "gtradio_track_count"
    const val EXTRA_TRACK_INDEX = "gtradio_track_index"
    const val EXTRA_DURATION_MS = "duration_ms"
    const val EXTRA_STATION_GROUP_ID = "gtradio_station_group_id"
    const val EXTRA_SKIP_ALBUM_ART = "gtradio_skip_album_art"
    const val EXTRA_SYNC_TRACK_TITLE = "gtradio_sync_track_title"
    const val EXTRA_SYNC_TRACK_ARTIST = "gtradio_sync_track_artist"
    const val EXTRA_SYNC_OFFSET_MS = "gtradio_sync_offset_ms"

    /**
     * Parses `<prefix><groupId>|<collectionId>` safely by splitting on the LAST `|` so virtual
     * group IDs that themselves contain `|` (such as combined Gen3.1 groups) round-trip cleanly.
     */
    fun parseVirtualStationGroupAndCollection(mediaId: String?, prefix: String): Pair<String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(prefix)) return null
        val payload = mediaId.removePrefix(prefix)
        val sep = payload.lastIndexOf('|')
        if (sep <= 0 || sep + 1 >= payload.length) return null
        val groupId = payload.substring(0, sep)
        val collectionId = payload.substring(sep + 1)
        return if (groupId.isNotBlank() && collectionId.isNotBlank()) groupId to collectionId else null
    }

    fun buildSongMediaId(stationId: String, trackId: String): String =
        "$SONG_PREFIX$stationId::$trackId"

    /**
     * Parses `tracklist_song::<stationId>::<trackId>` safely by splitting on the last `::` so
     * even legacy IDs containing `::` remain backwards-safe while `::`-free IDs round-trip cleanly.
     */
    fun parseSongMediaId(mediaId: String?): Pair<String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(SONG_PREFIX)) return null
        val payload = mediaId.removePrefix(SONG_PREFIX)
        val sep = payload.lastIndexOf("::")
        if (sep <= 0 || sep + 2 >= payload.length) return null
        val stationId = payload.substring(0, sep)
        val trackId = payload.substring(sep + 2)
        return if (stationId.isNotBlank() && trackId.isNotBlank()) stationId to trackId else null
    }

    fun buildTalkShowBrowseId(stationId: String, showId: String): String =
        "$TALK_SHOW_PREFIX$stationId::$showId"

    fun parseTalkShowBrowseId(mediaId: String?): Pair<String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(TALK_SHOW_PREFIX)) return null
        return parseTwoPartFromEnd(mediaId.removePrefix(TALK_SHOW_PREFIX))
    }

    fun buildTalkEpisodeMediaId(stationId: String, showId: String, audioKey: String): String =
        "$TALK_EPISODE_PREFIX$stationId::$showId::$audioKey"

    fun parseTalkEpisodeMediaId(mediaId: String?): Triple<String, String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(TALK_EPISODE_PREFIX)) return null
        return parseThreePartFromEnd(mediaId.removePrefix(TALK_EPISODE_PREFIX))
    }

    fun buildPodcastShowBrowseId(groupId: String, channelId: String): String =
        "$PODCAST_SHOW_PREFIX$groupId::$channelId"

    fun parsePodcastShowBrowseId(mediaId: String?): Pair<String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(PODCAST_SHOW_PREFIX)) return null
        return parseTwoPartFromEnd(mediaId.removePrefix(PODCAST_SHOW_PREFIX))
    }

    fun buildPodcastEpisodeMediaId(groupId: String, channelId: String, episodeKey: String): String =
        "$PODCAST_EPISODE_PREFIX$groupId::$channelId::$episodeKey"

    fun parsePodcastEpisodeMediaId(mediaId: String?): Triple<String, String, String>? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(PODCAST_EPISODE_PREFIX)) return null
        return parseThreePartFromEnd(mediaId.removePrefix(PODCAST_EPISODE_PREFIX))
    }

    fun parseTwoPartFromEnd(payload: String): Pair<String, String>? {
        val sep = payload.lastIndexOf("::")
        if (sep <= 0 || sep + 2 >= payload.length) return null
        val first = payload.substring(0, sep)
        val second = payload.substring(sep + 2)
        return if (first.isNotBlank() && second.isNotBlank()) first to second else null
    }

    fun parseThreePartFromEnd(payload: String): Triple<String, String, String>? {
        val lastSep = payload.lastIndexOf("::")
        if (lastSep <= 2 || lastSep + 2 >= payload.length) return null
        val third = payload.substring(lastSep + 2)
        val head = payload.substring(0, lastSep)
        val prevSep = head.lastIndexOf("::")
        if (prevSep <= 0 || prevSep + 2 >= head.length) return null
        val first = head.substring(0, prevSep)
        val second = head.substring(prevSep + 2)
        return if (first.isNotBlank() && second.isNotBlank() && third.isNotBlank()) {
            Triple(first, second, third)
        } else {
            null
        }
    }

    /**
     * Resolves `(isTalkEpisode, isPodcastEpisode)` cleanly across `Podcast -> Talk Radio -> Music`
     * transitions without letting stale `sessionExtras` / `playbackState.extras` override an
     * explicit `nowPlaying` mediaId or metadata flags.
     */
    fun resolveSpokenWordFlags(
        nowPlayingMediaId: String?,
        nowPlayingIsTalk: Boolean?,
        nowPlayingIsPodcast: Boolean?,
        sessionIsTalk: Boolean,
        sessionIsPodcast: Boolean,
        stateIsTalk: Boolean,
        stateIsPodcast: Boolean
    ): Pair<Boolean, Boolean> {
        if (!nowPlayingMediaId.isNullOrBlank()) {
            when {
                nowPlayingMediaId.startsWith(PODCAST_EPISODE_PREFIX) -> return true to true
                nowPlayingMediaId.startsWith(TALK_EPISODE_PREFIX) -> return true to false
                nowPlayingMediaId.startsWith(SONG_PREFIX) -> return false to false
            }
        }
        if (nowPlayingIsPodcast == true) {
            return true to true
        }
        if (nowPlayingIsTalk != null) {
            return nowPlayingIsTalk to (nowPlayingIsTalk && nowPlayingIsPodcast == true)
        }
        val fallbackPodcast = sessionIsPodcast || stateIsPodcast
        val fallbackTalk = fallbackPodcast || sessionIsTalk || stateIsTalk
        return fallbackTalk to (fallbackTalk && fallbackPodcast)
    }

    /**
     * Reconciles `player.duration` against authoritative container/metadata duration so a
     * truncated or stale player duration never shrinks the Tracklist/Podcast progress bar below
     * the known episode duration.
     */
    fun resolveEffectiveDurationMs(
        playerDurationMs: Long,
        sessionDurationMs: Long,
        metadataDurationMs: Long,
        currentPositionMs: Long = 0L
    ): Long {
        val validPlayer = if (playerDurationMs > 0L && playerDurationMs != androidx.media3.common.C.TIME_UNSET) {
            playerDurationMs
        } else {
            0L
        }
        val validMeta = metadataDurationMs.coerceAtLeast(0L)
        val validSession = sessionDurationMs.coerceAtLeast(0L)
        val authoritative = if (validMeta > 0L) validMeta else validSession

        if (validPlayer <= 0L) {
            return authoritative
        }
        if (authoritative <= 0L) {
            return validPlayer
        }
        // Player reported a shorter/truncated duration than metadata (or playback already exceeded it)
        if (validPlayer + 2_000L < authoritative || (currentPositionMs > validPlayer + 1_000L && authoritative > validPlayer)) {
            return authoritative
        }
        // Stale player timeline from a previous longer item before timeline update settles
        if (validMeta > 0L && validPlayer > validMeta + 10_000L && (validSession <= 0L || kotlin.math.abs(validSession - validMeta) <= 2_000L)) {
            return validMeta
        }
        return maxOf(validPlayer, authoritative)
    }

    /**
     * Formats the subtitle metadata line on Talk Radio & Podcast show cards while avoiding
     * an empty `"Host:  •"` prefix when the host is unconfirmed/blank.
     */
    fun formatTalkShowMetaLine(
        host: String,
        stationLabel: String,
        isPodcastShow: Boolean,
        episodeCount: Int,
        formattedDuration: String
    ): String {
        val epWord = if (episodeCount == 1) "Episode" else "Episodes"
        val cleanHost = host.trim()
        val cleanStation = stationLabel.trim()
        return when {
            cleanHost.isNotBlank() -> "Host: $cleanHost • $episodeCount $epWord • $formattedDuration"
            !isPodcastShow && cleanStation.isNotBlank() -> "$cleanStation • $episodeCount $epWord • $formattedDuration"
            else -> "$episodeCount $epWord • $formattedDuration"
        }
    }

    /**
     * Formats optional episode guest credits for episode rows, preserving legacy rows that
     * already include `"Host:"` / `"Guest:"` / `"Guests:"` labels and prefixing raw guest
     * credits with `"Guests: "`.
     */
    fun formatTalkEpisodeGuestsLine(guests: String): String {
        val clean = guests.trim()
        if (clean.isEmpty()) return ""
        val lower = clean.lowercase(Locale.ROOT)
        return if (lower.startsWith("host:") || lower.startsWith("guest:") || lower.startsWith("guests:")) {
            clean
        } else {
            "Guests: $clean"
        }
    }

    fun cycleRepeatMode(current: Int): Int = when (current) {
        REPEAT_MODE_NONE -> REPEAT_MODE_ALL
        REPEAT_MODE_ALL -> REPEAT_MODE_ONE
        else -> REPEAT_MODE_NONE
    }

    fun toPlayerRepeatMode(tracklistRepeatMode: Int): Int = when (tracklistRepeatMode) {
        REPEAT_MODE_ONE -> androidx.media3.common.Player.REPEAT_MODE_ONE
        REPEAT_MODE_ALL -> androidx.media3.common.Player.REPEAT_MODE_ALL
        else -> androidx.media3.common.Player.REPEAT_MODE_OFF
    }

    fun fromPlayerRepeatMode(playerRepeatMode: Int): Int = when (playerRepeatMode) {
        androidx.media3.common.Player.REPEAT_MODE_ONE -> REPEAT_MODE_ONE
        androidx.media3.common.Player.REPEAT_MODE_ALL -> REPEAT_MODE_ALL
        else -> REPEAT_MODE_NONE
    }
}

sealed class TracklistQueueDecision {
    data class RepeatCurrent(val index: Int) : TracklistQueueDecision()
    data class AdvanceTo(val index: Int) : TracklistQueueDecision()
    object StopQueue : TracklistQueueDecision()
}

/**
 * Pure, JVM-testable Tracklist queue & repeat state resolver shared by music tracks, venue
 * collections, Talk Radio episodes, and Podcasts.
 */
object TracklistRepeatController {

    fun resolveOnTrackEnded(
        repeatMode: Int,
        currentIndex: Int,
        itemCount: Int,
        shuffleEnabled: Boolean,
        playedIndices: MutableList<Int>,
        randomPicker: (List<Int>) -> Int = { candidates -> candidates.random() }
    ): TracklistQueueDecision {
        if (itemCount <= 0) return TracklistQueueDecision.StopQueue
        val safeIdx = currentIndex.coerceIn(0, itemCount - 1)

        return when (repeatMode) {
            TracklistContract.REPEAT_MODE_ONE -> TracklistQueueDecision.RepeatCurrent(safeIdx)
            TracklistContract.REPEAT_MODE_ALL -> {
                val nextIdx = resolveNextIndex(
                    currentIndex = safeIdx,
                    itemCount = itemCount,
                    loopAll = true,
                    shuffleEnabled = shuffleEnabled,
                    playedIndices = playedIndices,
                    randomPicker = randomPicker
                )
                if (nextIdx != null) {
                    TracklistQueueDecision.AdvanceTo(nextIdx)
                } else {
                    TracklistQueueDecision.StopQueue
                }
            }
            else -> {
                val nextIdx = resolveNextIndex(
                    currentIndex = safeIdx,
                    itemCount = itemCount,
                    loopAll = false,
                    shuffleEnabled = shuffleEnabled,
                    playedIndices = playedIndices,
                    randomPicker = randomPicker
                )
                if (nextIdx != null) {
                    TracklistQueueDecision.AdvanceTo(nextIdx)
                } else {
                    TracklistQueueDecision.StopQueue
                }
            }
        }
    }

    /**
     * Resolves a manual Next skip while preserving the active [repeatMode].
     */
    fun resolveOnManualNext(
        repeatMode: Int,
        currentIndex: Int,
        itemCount: Int,
        shuffleEnabled: Boolean,
        playedIndices: MutableList<Int>,
        randomPicker: (List<Int>) -> Int = { candidates -> candidates.random() }
    ): Int? {
        if (itemCount <= 0) return null
        val safeIdx = currentIndex.coerceIn(0, itemCount - 1)
        val loopAll = (repeatMode == TracklistContract.REPEAT_MODE_ALL)
        return resolveNextIndex(
            currentIndex = safeIdx,
            itemCount = itemCount,
            loopAll = loopAll,
            shuffleEnabled = shuffleEnabled,
            playedIndices = playedIndices,
            randomPicker = randomPicker
        )
    }

    /**
     * Resolves a manual Previous skip while preserving the active [repeatMode].
     * Returns `null` when the caller should seek the current track back to `00:00`.
     */
    fun resolveOnManualPrevious(
        repeatMode: Int,
        currentIndex: Int,
        itemCount: Int,
        positionMs: Long,
        shuffleEnabled: Boolean,
        playedIndices: MutableList<Int>
    ): Int? {
        if (itemCount <= 0) return null
        if (positionMs > 3_000L) return null
        val safeIdx = currentIndex.coerceIn(0, itemCount - 1)
        if (shuffleEnabled && playedIndices.size > 1) {
            playedIndices.removeAt(playedIndices.lastIndex)
            return playedIndices.removeAt(playedIndices.lastIndex).coerceIn(0, itemCount - 1)
        }
        return when {
            safeIdx - 1 >= 0 -> safeIdx - 1
            repeatMode == TracklistContract.REPEAT_MODE_ALL -> itemCount - 1
            else -> 0
        }
    }

    private fun resolveNextIndex(
        currentIndex: Int,
        itemCount: Int,
        loopAll: Boolean,
        shuffleEnabled: Boolean,
        playedIndices: MutableList<Int>,
        randomPicker: (List<Int>) -> Int
    ): Int? {
        if (itemCount <= 0) return null
        if (shuffleEnabled) {
            val unplayed = (0 until itemCount).filter { it !in playedIndices }
            if (unplayed.isNotEmpty()) {
                return randomPicker(unplayed)
            }
            if (loopAll) {
                playedIndices.clear()
                playedIndices.add(currentIndex)
                val eligible = (0 until itemCount).filter { it != currentIndex }
                    .ifEmpty { (0 until itemCount).toList() }
                return randomPicker(eligible)
            }
            return null
        }
        val next = currentIndex + 1
        return when {
            next < itemCount -> next
            loopAll -> 0
            else -> null
        }
    }
}
