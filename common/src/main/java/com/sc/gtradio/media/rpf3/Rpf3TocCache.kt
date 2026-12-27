package com.sc.gtradio.media.rpf3

import android.content.Context
import android.net.Uri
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

/**
 * Persistent binary TOC cache (`filesDir/rpf3_index_cache_<id>.bin`) for [Rpf3Archive].
 * Eliminates repeated SAF reads and 16-round AES TOC decryption across cold launches while
 * strictly gating all reads/writes behind [Rpf3KeyManager.isUnlocked] and a source fingerprint.
 */
object Rpf3TocCache {

    internal const val CACHE_MAGIC = 0x52503343 // "RP3C"
    internal const val CACHE_VERSION = 1

    data class CachedSubTrackRecord(
        val mapKey: String,
        val subTrack: Rpf3BankSubTrack
    )

    data class CachePayload(
        val entries: List<Pair<String, Rpf3Entry>>,
        val bankSubTracks: List<CachedSubTrackRecord>
    )

    fun cacheFile(context: Context, cacheId: String): File {
        val safeId = cacheId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(context.applicationContext.filesDir, "rpf3_index_cache_$safeId.bin")
    }

    fun buildCacheId(rpfName: String, sourceUri: Uri): String {
        val raw = "${rpfName.lowercase(Locale.ROOT)}|$sourceUri"
        return String.format(Locale.ROOT, "%08x_%08x", raw.hashCode(), rpfName.lowercase(Locale.ROOT).hashCode())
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

    fun buildFingerprint(context: Context, rpfName: String, sourceUri: Uri): String {
        val size = queryUriSize(context, sourceUri)
        return "${rpfName.lowercase(Locale.ROOT)}|$sourceUri|$size"
    }

    fun read(context: Context, cacheId: String, expectedFingerprint: String): CachePayload? {
        if (!Rpf3KeyManager.isUnlocked(context)) return null
        val file = cacheFile(context, cacheId)
        val t0 = try { SystemClock.uptimeMillis() } catch (_: Throwable) { 0L }
        val payload = readFromFile(file, expectedFingerprint) ?: return null
        if (payload.entries.isEmpty() && payload.bankSubTracks.isEmpty()) return null
        if (t0 > 0L) {
            GTRadioLogger.logVerbose("SCAN") {
                "[RPF3-CACHE] HIT ($cacheId) in ${SystemClock.uptimeMillis() - t0}ms: " +
                    "${payload.entries.size} entries, ${payload.bankSubTracks.size} bank sub-tracks"
            }
        }
        return payload
    }

    fun write(context: Context, cacheId: String, fingerprint: String, payload: CachePayload): Boolean {
        if (!Rpf3KeyManager.isUnlocked(context)) return false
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
                for ((mapKey, e) in payload.entries) {
                    dos.writeUTF(mapKey)
                    dos.writeUTF(e.name)
                    dos.writeLong(e.offset)
                    dos.writeLong(e.size)
                    dos.writeBoolean(e.isWaveBank)
                    dos.writeInt(e.numBlocks)
                }

                dos.writeInt(payload.bankSubTracks.size)
                for (rec in payload.bankSubTracks) {
                    val s = rec.subTrack
                    dos.writeUTF(rec.mapKey)
                    dos.writeUTF(s.parentEntryName)
                    dos.writeUTF(s.subName)
                    dos.writeLong(s.dataOffsetInRpf)
                    dos.writeInt(s.numSamplesInBytes)
                    dos.writeInt(s.numSamples16Bit)
                    dos.writeInt(s.sampleRate)
                    dos.writeBoolean(s.isCompressed)
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Exception) {
            tmp.delete()
            GTRadioLogger.log("[RPF3-CACHE] Failed writing binary TOC cache ${target.name}", e)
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
                val entries = ArrayList<Pair<String, Rpf3Entry>>(entryCount)
                for (i in 0 until entryCount) {
                    val mapKey = dis.readUTF()
                    val name = dis.readUTF()
                    val offset = dis.readLong()
                    val size = dis.readLong()
                    val isWaveBank = dis.readBoolean()
                    val numBlocks = dis.readInt()
                    entries.add(mapKey to Rpf3Entry(name, offset, size, isWaveBank, numBlocks))
                }

                val subCount = dis.readInt()
                if (subCount < 0 || subCount > 200_000) return null
                val subTracks = ArrayList<CachedSubTrackRecord>(subCount)
                for (i in 0 until subCount) {
                    val mapKey = dis.readUTF()
                    val parentEntryName = dis.readUTF()
                    val subName = dis.readUTF()
                    val dataOffsetInRpf = dis.readLong()
                    val numSamplesInBytes = dis.readInt()
                    val numSamples16Bit = dis.readInt()
                    val sampleRate = dis.readInt()
                    val isCompressed = dis.readBoolean()
                    subTracks.add(
                        CachedSubTrackRecord(
                            mapKey = mapKey,
                            subTrack = Rpf3BankSubTrack(
                                parentEntryName = parentEntryName,
                                subName = subName,
                                dataOffsetInRpf = dataOffsetInRpf,
                                numSamplesInBytes = numSamplesInBytes,
                                numSamples16Bit = numSamples16Bit,
                                sampleRate = sampleRate,
                                isCompressed = isCompressed
                            )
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
