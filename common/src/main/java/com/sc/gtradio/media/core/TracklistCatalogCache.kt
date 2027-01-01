package com.sc.gtradio.media.core

import android.content.Context
import android.os.SystemClock
import com.sc.gtradio.common.GTRadioLogger
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent binary Tracklist Catalog Cache (`filesDir/tracklist_catalog_<groupHash>.bin`).
 *
 * Stores each series group's complete Tracklist Mode station list, clean song entries,
 * Talk Radio shows/episodes, Podcasts, and virtual collections so opening Tracklist Mode
 * renders in < 30 ms with ZERO SAF calls and ZERO archive/AWC opens.
 * Actual archive hydration is deferred lazily until the user taps Play on a track.
 */
object TracklistCatalogCache {

    internal const val CACHE_MAGIC = 0x544C4343 // "TLCC"
    internal const val CACHE_VERSION = 2

    const val VIRTUAL_KIND_MIX = "MIX"
    const val VIRTUAL_KIND_AMBIENT = "AMBIENT"

    data class CachedCatalogStation(
        val mediaId: String,
        val stationName: String,
        val iconUri: String?,
        val tracks: List<TracklistTrack>
    )

    data class CachedCatalogTalkEpisode(
        val audioKey: String,
        val episodeTitle: String,
        val guests: String,
        val durationSec: Int,
        val description: String
    )

    data class CachedCatalogTalkShow(
        val stationMediaId: String,
        val showId: String,
        val showTitle: String,
        val host: String,
        val stationLabel: String,
        val description: String,
        val iconUri: String?,
        val totalDurationSec: Int,
        val episodes: List<CachedCatalogTalkEpisode>
    )

    data class CachedCatalogPodcastEpisode(
        val episodeKey: String,
        val title: String,
        val effectiveArtist: String,
        val guests: String,
        val durationSec: Int,
        val description: String
    )

    data class CachedCatalogPodcastShow(
        val channelId: String,
        val displayName: String,
        val host: String,
        val description: String,
        val iconUri: String?,
        val totalDurationSec: Int,
        val episodes: List<CachedCatalogPodcastEpisode>
    )

    data class CachedCatalogVirtualCollection(
        val virtualMediaId: String,
        val sectionKind: String,
        val displayName: String,
        val subtitle: String,
        val iconUri: String?,
        val tracks: List<TracklistTrack>
    )

    data class CatalogSnapshot(
        val groupId: String,
        val groupName: String,
        val fingerprint: String,
        val stations: List<CachedCatalogStation>,
        val talkShows: List<CachedCatalogTalkShow> = emptyList(),
        val podcastShows: List<CachedCatalogPodcastShow> = emptyList(),
        val virtualCollections: List<CachedCatalogVirtualCollection> = emptyList()
    )

    private val memoryByGroupId = ConcurrentHashMap<String, CatalogSnapshot>()
    private val memoryTracksByStationId = ConcurrentHashMap<String, List<TracklistTrack>>()

    fun cacheFile(context: Context, groupId: String): File {
        val safeHash = String.format(Locale.ROOT, "%08x_%08x", groupId.hashCode(), groupId.lowercase(Locale.ROOT).hashCode())
        return File((context.applicationContext ?: context).filesDir, "tracklist_catalog_$safeHash.bin")
    }

    fun buildGroupFingerprint(context: Context, group: StationGroup): String {
        val keyFp = LibraryIndexCache.computeKeyFingerprint(context)
        val stationIds = group.stationList
            .map { "${it.mediaId.trim().lowercase(Locale.ROOT)}:${it.mediaMetadata.title?.toString().orEmpty().trim().lowercase(Locale.ROOT)}" }
            .sorted()
            .joinToString(",")
        val extrasSig = buildString {
            if (group.isRpf3Group) {
                append("|r3v=")
                append(if (group.rpf3AmbientStreamsArchive != null) "a" else "-")
                append(if (group.rpf3LoadingArchive != null) "l" else "-")
                append(if (group.rpf3Ep1SfxArchive != null) "1" else "-")
                append(if (group.rpf3Ep2SfxArchive != null) "2" else "-")
            } else if (group.isRpf7Group) {
                append("|r7v=").append(group.rpf7VenueSources.size)
            }
        }
        return "v=$CACHE_VERSION|id=${group.mediaItem.mediaId}|gen=${group.generation}|name=${group.groupName}|" +
            "fp=${group.cachedFolderFingerprint}|keys=$keyFp|n=${group.stationList.size}|st=$stationIds$extrasSig"
    }

    fun getMemorySnapshot(groupId: String, expectedFingerprint: String): CatalogSnapshot? {
        return memoryByGroupId[groupId]?.takeIf { it.fingerprint == expectedFingerprint }
    }

    fun getCachedStationTracks(stationMediaId: String): List<TracklistTrack>? {
        return memoryTracksByStationId[stationMediaId]
    }

    fun read(context: Context, groupId: String, expectedFingerprint: String): CatalogSnapshot? {
        memoryByGroupId[groupId]?.let { mem ->
            if (mem.fingerprint == expectedFingerprint) return mem
        }
        val file = cacheFile(context, groupId)
        val t0 = try { SystemClock.uptimeMillis() } catch (_: Throwable) { 0L }
        val snap = readFromFile(file, expectedFingerprint) ?: return null
        indexInMemory(snap)
        if (t0 > 0L) {
            GTRadioLogger.log(
                "[TRACKLIST-CACHE] HIT for '${snap.groupName}' in ${SystemClock.uptimeMillis() - t0}ms " +
                    "(${snap.stations.size} stations, ${snap.talkShows.size} talk, ${snap.podcastShows.size} podcasts, ${snap.virtualCollections.size} collections)"
            )
        }
        return snap
    }

    fun write(context: Context, snapshot: CatalogSnapshot): Boolean {
        indexInMemory(snapshot)
        return writeToFile(cacheFile(context, snapshot.groupId), snapshot)
    }

    fun invalidateGroup(context: Context, groupId: String) {
        val prev = memoryByGroupId.remove(groupId)
        if (prev != null) {
            for (st in prev.stations) memoryTracksByStationId.remove(st.mediaId)
            for (vc in prev.virtualCollections) memoryTracksByStationId.remove(vc.virtualMediaId)
        }
        runCatching {
            val f = cacheFile(context, groupId)
            if (f.exists()) f.delete()
        }
    }

    fun invalidateAll(context: Context) {
        memoryByGroupId.clear()
        memoryTracksByStationId.clear()
        runCatching {
            val dir = (context.applicationContext ?: context).filesDir
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("tracklist_catalog_") && f.name.endsWith(".bin")) {
                    f.delete()
                }
            }
        }
        GTRadioLogger.log("[TRACKLIST-CACHE] Invalidated all tracklist catalog caches")
    }

    fun clearMemory() {
        memoryByGroupId.clear()
        memoryTracksByStationId.clear()
    }

    private fun indexInMemory(snapshot: CatalogSnapshot) {
        memoryByGroupId[snapshot.groupId] = snapshot
        for (st in snapshot.stations) {
            memoryTracksByStationId[st.mediaId] = st.tracks
        }
        for (vc in snapshot.virtualCollections) {
            memoryTracksByStationId[vc.virtualMediaId] = vc.tracks
        }
    }

    internal fun writeToFile(target: File, snapshot: CatalogSnapshot): Boolean {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        return try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 65_536)).use { dos ->
                dos.writeInt(CACHE_MAGIC)
                dos.writeInt(CACHE_VERSION)
                dos.writeUTF(snapshot.groupId)
                dos.writeUTF(snapshot.groupName)
                dos.writeUTF(snapshot.fingerprint)

                // 1. Music stations + clean track lists
                dos.writeInt(snapshot.stations.size)
                for (st in snapshot.stations) {
                    dos.writeUTF(st.mediaId)
                    dos.writeUTF(st.stationName)
                    dos.writeUTF(st.iconUri.orEmpty())
                    writeTracks(dos, st.tracks)
                }

                // 2. Talk shows + episodes
                dos.writeInt(snapshot.talkShows.size)
                for (show in snapshot.talkShows) {
                    dos.writeUTF(show.stationMediaId)
                    dos.writeUTF(show.showId)
                    dos.writeUTF(show.showTitle)
                    dos.writeUTF(show.host)
                    dos.writeUTF(show.stationLabel)
                    dos.writeUTF(show.description)
                    dos.writeUTF(show.iconUri.orEmpty())
                    dos.writeInt(show.totalDurationSec)
                    dos.writeInt(show.episodes.size)
                    for (ep in show.episodes) {
                        dos.writeUTF(ep.audioKey)
                        dos.writeUTF(ep.episodeTitle)
                        dos.writeUTF(ep.guests)
                        dos.writeInt(ep.durationSec)
                        dos.writeUTF(ep.description)
                    }
                }

                // 3. Podcast shows + episodes
                dos.writeInt(snapshot.podcastShows.size)
                for (pod in snapshot.podcastShows) {
                    dos.writeUTF(pod.channelId)
                    dos.writeUTF(pod.displayName)
                    dos.writeUTF(pod.host)
                    dos.writeUTF(pod.description)
                    dos.writeUTF(pod.iconUri.orEmpty())
                    dos.writeInt(pod.totalDurationSec)
                    dos.writeInt(pod.episodes.size)
                    for (ep in pod.episodes) {
                        dos.writeUTF(ep.episodeKey)
                        dos.writeUTF(ep.title)
                        dos.writeUTF(ep.effectiveArtist)
                        dos.writeUTF(ep.guests)
                        dos.writeInt(ep.durationSec)
                        dos.writeUTF(ep.description)
                    }
                }

                // 4. Virtual collections (club mixes / ambient venues)
                dos.writeInt(snapshot.virtualCollections.size)
                for (vc in snapshot.virtualCollections) {
                    dos.writeUTF(vc.virtualMediaId)
                    dos.writeUTF(vc.sectionKind)
                    dos.writeUTF(vc.displayName)
                    dos.writeUTF(vc.subtitle)
                    dos.writeUTF(vc.iconUri.orEmpty())
                    writeTracks(dos, vc.tracks)
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            GTRadioLogger.log("[TRACKLIST-CACHE] Failed writing ${target.name}", e as? Exception)
            false
        }
    }

    internal fun readFromFile(file: File, expectedFingerprint: String): CatalogSnapshot? {
        if (!file.isFile || file.length() < 20L) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 65_536)).use { dis ->
                if (dis.readInt() != CACHE_MAGIC) return null
                if (dis.readInt() != CACHE_VERSION) return null
                val groupId = dis.readUTF()
                val groupName = dis.readUTF()
                val storedFp = dis.readUTF()
                if (storedFp != expectedFingerprint) return null

                val stationCount = dis.readInt()
                if (stationCount < 0 || stationCount > 5_000) return null
                val stations = ArrayList<CachedCatalogStation>(stationCount)
                for (i in 0 until stationCount) {
                    val mediaId = dis.readUTF()
                    val stName = dis.readUTF()
                    val iconUri = dis.readUTF().ifEmpty { null }
                    val tracks = readTracks(dis) ?: return null
                    stations.add(CachedCatalogStation(mediaId, stName, iconUri, tracks))
                }

                val talkCount = dis.readInt()
                if (talkCount < 0 || talkCount > 2_000) return null
                val talkShows = ArrayList<CachedCatalogTalkShow>(talkCount)
                for (i in 0 until talkCount) {
                    val stMediaId = dis.readUTF()
                    val showId = dis.readUTF()
                    val showTitle = dis.readUTF()
                    val host = dis.readUTF()
                    val stationLabel = dis.readUTF()
                    val description = dis.readUTF()
                    val iconUri = dis.readUTF().ifEmpty { null }
                    val totalDurSec = dis.readInt()
                    val epCount = dis.readInt()
                    if (epCount < 0 || epCount > 2_000) return null
                    val eps = ArrayList<CachedCatalogTalkEpisode>(epCount)
                    for (j in 0 until epCount) {
                        eps.add(
                            CachedCatalogTalkEpisode(
                                audioKey = dis.readUTF(),
                                episodeTitle = dis.readUTF(),
                                guests = dis.readUTF(),
                                durationSec = dis.readInt(),
                                description = dis.readUTF()
                            )
                        )
                    }
                    talkShows.add(
                        CachedCatalogTalkShow(
                            stationMediaId = stMediaId,
                            showId = showId,
                            showTitle = showTitle,
                            host = host,
                            stationLabel = stationLabel,
                            description = description,
                            iconUri = iconUri,
                            totalDurationSec = totalDurSec,
                            episodes = eps
                        )
                    )
                }

                val podCount = dis.readInt()
                if (podCount < 0 || podCount > 2_000) return null
                val podcastShows = ArrayList<CachedCatalogPodcastShow>(podCount)
                for (i in 0 until podCount) {
                    val channelId = dis.readUTF()
                    val displayName = dis.readUTF()
                    val host = dis.readUTF()
                    val description = dis.readUTF()
                    val iconUri = dis.readUTF().ifEmpty { null }
                    val totalDurSec = dis.readInt()
                    val epCount = dis.readInt()
                    if (epCount < 0 || epCount > 2_000) return null
                    val eps = ArrayList<CachedCatalogPodcastEpisode>(epCount)
                    for (j in 0 until epCount) {
                        eps.add(
                            CachedCatalogPodcastEpisode(
                                episodeKey = dis.readUTF(),
                                title = dis.readUTF(),
                                effectiveArtist = dis.readUTF(),
                                guests = dis.readUTF(),
                                durationSec = dis.readInt(),
                                description = dis.readUTF()
                            )
                        )
                    }
                    podcastShows.add(
                        CachedCatalogPodcastShow(
                            channelId = channelId,
                            displayName = displayName,
                            host = host,
                            description = description,
                            iconUri = iconUri,
                            totalDurationSec = totalDurSec,
                            episodes = eps
                        )
                    )
                }

                val vcCount = dis.readInt()
                if (vcCount < 0 || vcCount > 2_000) return null
                val virtualCollections = ArrayList<CachedCatalogVirtualCollection>(vcCount)
                for (i in 0 until vcCount) {
                    val vId = dis.readUTF()
                    val kind = dis.readUTF()
                    val name = dis.readUTF()
                    val sub = dis.readUTF()
                    val iconUri = dis.readUTF().ifEmpty { null }
                    val tracks = readTracks(dis) ?: return null
                    virtualCollections.add(
                        CachedCatalogVirtualCollection(vId, kind, name, sub, iconUri, tracks)
                    )
                }

                CatalogSnapshot(
                    groupId = groupId,
                    groupName = groupName,
                    fingerprint = storedFp,
                    stations = stations,
                    talkShows = talkShows,
                    podcastShows = podcastShows,
                    virtualCollections = virtualCollections
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeTracks(dos: DataOutputStream, tracks: List<TracklistTrack>) {
        dos.writeInt(tracks.size)
        for (t in tracks) {
            dos.writeUTF(t.id)
            dos.writeUTF(t.title)
            dos.writeUTF(t.artist)
            dos.writeUTF(t.stationName)
            dos.writeInt(t.maxYear)
            dos.writeBoolean(t.skipAlbumArt)
        }
    }

    private fun readTracks(dis: DataInputStream): List<TracklistTrack>? {
        val count = dis.readInt()
        if (count < 0 || count > 50_000) return null
        val out = ArrayList<TracklistTrack>(count)
        for (i in 0 until count) {
            out.add(
                TracklistTrack(
                    id = dis.readUTF(),
                    title = dis.readUTF(),
                    artist = dis.readUTF(),
                    stationName = dis.readUTF(),
                    maxYear = dis.readInt(),
                    skipAlbumArt = dis.readBoolean()
                )
            )
        }
        return out
    }
}
