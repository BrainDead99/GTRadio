package com.sc.gtradio.media.core

import com.sc.gtradio.media.GTRadioPlayer

data class TracklistTrack(
    val id: String,
    val title: String,
    val artist: String,
    val stationName: String,
    val maxYear: Int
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
}
