package com.sc.gtradio.media.rpf7

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.common.SimpleFileInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

/**
 * Persistent binary TOC cache (`filesDir/rpf7_index_cache_<id>.bin`) for [Rpf7Archive].
 * Eliminates repeated SAF reads and NG decryption across cold launches while strictly
 * gating all reads/writes behind [Rpf7KeyManager.isUnlocked] and a source-file fingerprint.
 */
object Rpf7TocCache {

    internal const val CACHE_MAGIC = 0x52503743 // "RP7C"
    internal const val CACHE_VERSION = 1

    data class CachedEntryRecord(
        val entry: Rpf7Entry,
        val backingUriStr: String,
        val dirFilter: String?
    )

    data class CachedSubTrackRecord(
        val mapKey: String,
        val subTrack: Rpf7BankSubTrack,
        val backingUriStr: String,
        val dirFilter: String?
    )

    data class CachePayload(
        val entries: List<CachedEntryRecord>,
        val bankSubTracks: List<CachedSubTrackRecord>
    )

    fun cacheFile(context: Context, cacheId: String): File {
        val safeId = cacheId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(context.applicationContext.filesDir, "rpf7_index_cache_$safeId.bin")
    }

    fun buildCacheId(
        rpfName: String,
        sourceUri: Uri,
        innerDirFilter: String?,
        allowedEntryNames: Set<String>?,
        looseAwcFiles: List<SimpleFileInfo>?,
        extraSources: List<Rpf7ArchiveSource>
    ): String {
        val sb = StringBuilder(256)
        sb.append(rpfName.lowercase(Locale.ROOT)).append('|')
        sb.append(sourceUri.toString()).append('|')
        sb.append(innerDirFilter.orEmpty().lowercase(Locale.ROOT)).append('|')
        if (!allowedEntryNames.isNullOrEmpty()) {
            sb.append(allowedEntryNames.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(","))
        }
        sb.append('|')
        if (!looseAwcFiles.isNullOrEmpty()) {
            sb.append("loose:").append(looseAwcFiles.size).append(':')
            sb.append(looseAwcFiles.firstOrNull()?.uri?.toString().orEmpty())
        }
        for (src in extraSources) {
            sb.append(';').append(src.rpfUri.toString())
                .append('|').append(src.innerDirFilter.orEmpty().lowercase(Locale.ROOT))
                .append('|').append(src.entryNamePrefixOnCollision.orEmpty())
                .append('|').append(src.looseAwcFiles?.size ?: 0)
        }
        return String.format(Locale.ROOT, "%08x_%08x", sb.toString().hashCode(), rpfName.lowercase(Locale.ROOT).hashCode())
    }

    private fun queryUriSize(context: Context, uri: Uri): Long {
        return try {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val f = File(uri.path ?: return -1L)
                if (f.isFile) f.length() else -1L
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val sz = pfd.statSize
                    if (sz >= 0L) sz else runCatching {
                        FileInputStream(pfd.fileDescriptor).channel.size()
                    }.getOrDefault(-1L)
                } ?: -1L
            }
        } catch (_: Exception) {
            -1L
        }
    }

    fun buildFingerprint(
        context: Context,
        rpfName: String,
        sourceUri: Uri,
        innerDirFilter: String?,
        allowedEntryNames: Set<String>?,
        looseAwcFiles: List<SimpleFileInfo>?,
        extraSources: List<Rpf7ArchiveSource>
    ): String {
        val tokens = ArrayList<String>(4 + (looseAwcFiles?.size ?: 0) + extraSources.size * 2)
        if (!looseAwcFiles.isNullOrEmpty()) {
            val sortedLoose = looseAwcFiles.sortedBy { it.name.lowercase(Locale.ROOT) }
            tokens.add("L0:count=${sortedLoose.size}")
            for (f in sortedLoose) {
                tokens.add("L0:${f.name.lowercase(Locale.ROOT)}:${queryUriSize(context, f.uri)}")
            }
        } else {
            tokens.add("R0:${rpfName.lowercase(Locale.ROOT)}:${queryUriSize(context, sourceUri)}:${innerDirFilter.orEmpty().lowercase(Locale.ROOT)}")
        }
        if (!allowedEntryNames.isNullOrEmpty()) {
            tokens.add("A0:${allowedEntryNames.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(",")}")
        }
        extraSources.forEachIndexed { idx, src ->
            if (!src.looseAwcFiles.isNullOrEmpty()) {
                val sortedLoose = src.looseAwcFiles.sortedBy { it.name.lowercase(Locale.ROOT) }
                tokens.add("L${idx + 1}:count=${sortedLoose.size}:${src.entryNamePrefixOnCollision.orEmpty()}")
                for (f in sortedLoose) {
                    tokens.add("L${idx + 1}:${f.name.lowercase(Locale.ROOT)}:${queryUriSize(context, f.uri)}")
                }
            } else {
                tokens.add(
                    "R${idx + 1}:${src.rpfUri}:${queryUriSize(context, src.rpfUri)}:" +
                        "${src.innerDirFilter.orEmpty().lowercase(Locale.ROOT)}:${src.entryNamePrefixOnCollision.orEmpty()}"
                )
            }
        }
        return tokens.joinToString("|")
    }

    fun read(context: Context, cacheId: String, expectedFingerprint: String): CachePayload? {
        if (!Rpf7KeyManager.isUnlocked(context)) return null
        val file = cacheFile(context, cacheId)
        val t0 = try { SystemClock.uptimeMillis() } catch (_: Throwable) { 0L }
        val payload = readFromFile(file, expectedFingerprint) ?: return null
        if (payload.entries.isEmpty() && payload.bankSubTracks.isEmpty()) return null
        if (t0 > 0L) {
            GTRadioLogger.logVerbose("SCAN") {
                "[RPF7-CACHE] HIT ($cacheId) in ${SystemClock.uptimeMillis() - t0}ms: " +
                    "${payload.entries.size} entries, ${payload.bankSubTracks.size} bank sub-tracks"
            }
        }
        return payload
    }

    fun write(context: Context, cacheId: String, fingerprint: String, payload: CachePayload): Boolean {
        if (!Rpf7KeyManager.isUnlocked(context)) return false
        if (payload.entries.isEmpty() && payload.bankSubTracks.isEmpty()) return false
        return writeToFile(cacheFile(context, cacheId), fingerprint, payload)
    }

    internal fun writeToFile(target: File, fingerprint: String, payload: CachePayload): Boolean {
        if (payload.entries.isEmpty() && payload.bankSubTracks.isEmpty()) return false
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        return try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 32_768)).use { dos ->
                dos.writeInt(CACHE_MAGIC)
                dos.writeInt(CACHE_VERSION)
                dos.writeUTF(fingerprint)

                dos.writeInt(payload.entries.size)
                for (rec in payload.entries) {
                    val e = rec.entry
                    dos.writeUTF(e.name)
                    dos.writeLong(e.offset)
                    dos.writeLong(e.size)
                    dos.writeBoolean(e.isEncrypted)
                    dos.writeBoolean(e.isCompressed)
                    dos.writeBoolean(e.isMultiChannel)
                    dos.writeInt(e.numBlocks)
                    dos.writeInt(e.sampleRate)
                    dos.writeInt(e.channels)
                    dos.writeInt(e.totalSamples)
                    dos.writeLong(e.dataChunkOffset)
                    dos.writeLong(e.dataChunkSize)
                    dos.writeInt(e.blockSize)
                    dos.writeBoolean(e.isMultiChannelEncrypt)
                    dos.writeBoolean(e.isWholeFileEncrypted)
                    dos.writeInt(e.codec)
                    dos.writeUTF(rec.backingUriStr)
                    dos.writeUTF(rec.dirFilter.orEmpty())
                }

                dos.writeInt(payload.bankSubTracks.size)
                for (rec in payload.bankSubTracks) {
                    val s = rec.subTrack
                    dos.writeUTF(rec.mapKey)
                    dos.writeUTF(s.parentEntryName)
                    dos.writeInt(s.subIndex)
                    dos.writeInt(s.streamId)
                    dos.writeUTF(s.subKey)
                    dos.writeLong(s.dataOffsetInRpf)
                    dos.writeInt(s.dataSize)
                    dos.writeInt(s.numSamples)
                    dos.writeInt(s.sampleRate)
                    dos.writeInt(s.codec)
                    dos.writeBoolean(s.isEncrypted)
                    dos.writeUTF(rec.backingUriStr)
                    dos.writeUTF(rec.dirFilter.orEmpty())
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Exception) {
            tmp.delete()
            GTRadioLogger.log("[RPF7-CACHE] Failed writing binary TOC cache ${target.name}", e)
            false
        }
    }

    internal fun readFromFile(file: File, expectedFingerprint: String): CachePayload? {
        if (!file.isFile || file.length() < 16L) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 32_768)).use { dis ->
                if (dis.readInt() != CACHE_MAGIC) return null
                if (dis.readInt() != CACHE_VERSION) return null
                val storedFingerprint = dis.readUTF()
                if (storedFingerprint != expectedFingerprint) return null

                val entryCount = dis.readInt()
                if (entryCount < 0 || entryCount > 200_000) return null
                val entries = ArrayList<CachedEntryRecord>(entryCount)
                for (i in 0 until entryCount) {
                    val name = dis.readUTF()
                    val offset = dis.readLong()
                    val size = dis.readLong()
                    val isEncrypted = dis.readBoolean()
                    val isCompressed = dis.readBoolean()
                    val isMultiChannel = dis.readBoolean()
                    val numBlocks = dis.readInt()
                    val sampleRate = dis.readInt()
                    val channels = dis.readInt()
                    val totalSamples = dis.readInt()
                    val dataChunkOffset = dis.readLong()
                    val dataChunkSize = dis.readLong()
                    val blockSize = dis.readInt()
                    val isMultiChannelEncrypt = dis.readBoolean()
                    val isWholeFileEncrypted = dis.readBoolean()
                    val codec = dis.readInt()
                    val backingUriStr = dis.readUTF()
                    val dirFilter = dis.readUTF().ifEmpty { null }
                    entries.add(
                        CachedEntryRecord(
                            entry = Rpf7Entry(
                                name = name,
                                offset = offset,
                                size = size,
                                isEncrypted = isEncrypted,
                                isCompressed = isCompressed,
                                isMultiChannel = isMultiChannel,
                                numBlocks = numBlocks,
                                sampleRate = sampleRate,
                                channels = channels,
                                totalSamples = totalSamples,
                                dataChunkOffset = dataChunkOffset,
                                dataChunkSize = dataChunkSize,
                                blockSize = blockSize,
                                isMultiChannelEncrypt = isMultiChannelEncrypt,
                                isWholeFileEncrypted = isWholeFileEncrypted,
                                codec = codec
                            ),
                            backingUriStr = backingUriStr,
                            dirFilter = dirFilter
                        )
                    )
                }

                val subCount = dis.readInt()
                if (subCount < 0 || subCount > 200_000) return null
                val subTracks = ArrayList<CachedSubTrackRecord>(subCount)
                for (i in 0 until subCount) {
                    val mapKey = dis.readUTF()
                    val parentEntryName = dis.readUTF()
                    val subIndex = dis.readInt()
                    val streamId = dis.readInt()
                    val subKey = dis.readUTF()
                    val dataOffsetInRpf = dis.readLong()
                    val dataSize = dis.readInt()
                    val numSamples = dis.readInt()
                    val sampleRate = dis.readInt()
                    val codec = dis.readInt()
                    val isEncrypted = dis.readBoolean()
                    val backingUriStr = dis.readUTF()
                    val dirFilter = dis.readUTF().ifEmpty { null }
                    subTracks.add(
                        CachedSubTrackRecord(
                            mapKey = mapKey,
                            subTrack = Rpf7BankSubTrack(
                                parentEntryName = parentEntryName,
                                subIndex = subIndex,
                                streamId = streamId,
                                subKey = subKey,
                                dataOffsetInRpf = dataOffsetInRpf,
                                dataSize = dataSize,
                                numSamples = numSamples,
                                sampleRate = sampleRate,
                                codec = codec,
                                isEncrypted = isEncrypted
                            ),
                            backingUriStr = backingUriStr,
                            dirFilter = dirFilter
                        )
                    )
                }

                if (entries.isEmpty() && subTracks.isEmpty()) return null
                CachePayload(entries = entries, bankSubTracks = subTracks)
            }
        } catch (_: Exception) {
            null
        }
    }
}
