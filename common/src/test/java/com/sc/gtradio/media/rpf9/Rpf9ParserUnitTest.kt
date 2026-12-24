package com.sc.gtradio.media.rpf9

import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Random

@UnstableApi
class Rpf9ParserUnitTest {

    @Test
    fun joaatMatchesKnownHashes() {
        assertEquals(0x89290E4E.toInt(), Rpf9TextTableParser.joaat("radio_flash_fm"))
        assertEquals(0x53376414, Rpf9TextTableParser.joaat("1302s"))
        assertEquals(0x9DE6F986.toInt(), Rpf9TextTableParser.joaat("1302a"))
        assertEquals(Rpf9AdatParser.MARKER_TYPE_TRACKID, Rpf9TextTableParser.joaat("trackid"))
        assertEquals(Rpf9AdatParser.MARKER_TYPE_DJ, Rpf9TextTableParser.joaat("dj"))
        assertEquals(Rpf9AdatParser.DJ_VAL_INTRO_START, Rpf9TextTableParser.joaat("intro_start"))
        assertEquals(Rpf9AdatParser.DJ_VAL_INTRO_END, Rpf9TextTableParser.joaat("intro_end"))
        assertEquals(Rpf9AdatParser.DJ_VAL_OUTRO_START, Rpf9TextTableParser.joaat("outro_start"))
        assertEquals(Rpf9AdatParser.DJ_VAL_OUTRO_END, Rpf9TextTableParser.joaat("outro_end"))
    }

    @Test
    fun parseChannelRosterFiltersFeedback() {
        val raw = "RBF0\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000" +
            "radio_flash_fm\u0000radio_menu_feedback\u0000audio_mix_haitian\u0000audio_podcast_fmm\u0000"
        val ids = Rpf9TextTableParser.parseChannelRosterRbf0(raw.toByteArray(StandardCharsets.ISO_8859_1))
        assertEquals(listOf("audio_mix_haitian", "audio_podcast_fmm", "radio_flash_fm"), ids)
    }

    @Test
    fun opusPacketDurationMatchesStandardTocBytes() {
        // 0xFC = CELT FB 20 ms stereo, single frame (960 @ 48 kHz)
        assertEquals(960, Rpf9AdatParser.opusPacketFrames48k(byteArrayOf(0xFC.toByte(), 0x00), 0, 2))
        // 0xF8 = CELT FB 20 ms mono, single frame (960 @ 48 kHz)
        assertEquals(960, Rpf9AdatParser.opusPacketFrames48k(byteArrayOf(0xF8.toByte(), 0x00), 0, 2))
    }

    @Test
    fun oggOpusHeadersAndCrcAreWellFormed() {
        val head = Rpf9StreamingDataSource.buildOpusHead(channels = 2, inputSampleRate = 48_000)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, StandardCharsets.US_ASCII))
        assertEquals(1, head[8].toInt())
        assertEquals(2, head[9].toInt())
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(312, bb.getShort(10).toInt() and 0xFFFF)
        assertEquals(48_000, bb.getInt(12))

        val out = ByteArrayOutputStream()
        Rpf9StreamingDataSource.writeOggPage(
            out = out,
            headerType = 0x02,
            granulePos = 0L,
            serial = 0x52504639,
            pageSeq = 0,
            packets = listOf(head)
        )
        val page = out.toByteArray()
        assertEquals("OggS", String(page, 0, 4, StandardCharsets.US_ASCII))
        assertEquals(1, page[26].toInt() and 0xFF)
        assertEquals(19, page[27].toInt() and 0xFF)
        val storedCrc = ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertNotEquals(0, storedCrc)
        val zeroed = page.copyOf()
        zeroed[22] = 0; zeroed[23] = 0; zeroed[24] = 0; zeroed[25] = 0
        assertEquals(storedCrc, Rpf9StreamingDataSource.computeOggCrc32(zeroed))
    }

    @Test
    fun historyPickerAvoidsImmediateRepeats() {
        val picker = Rpf9HistoryPicker<Int>(maxHistory = 10, rng = Random(42L))
        picker.reset(listOf(1, 2, 3, 4))
        var prev = -1
        repeat(20) {
            val cur = picker.next()
            assertTrue("Expected non-repeat on 4-item pool", cur != prev)
            prev = cur
        }
    }
}
