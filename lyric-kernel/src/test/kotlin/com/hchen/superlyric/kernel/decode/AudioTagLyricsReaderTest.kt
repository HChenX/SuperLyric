/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2025-2026 HChenX
 */
package com.hchen.superlyric.kernel.decode

import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricPipeline
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class AudioTagLyricsReaderTest {

    @Test
    fun `reads id3v23 uslt utf8 and utf16le with bom`() {
        val utf8Payload = byteArrayOf(3) + "eng".toByteArray(StandardCharsets.ISO_8859_1) +
            byteArrayOf(0) + "[00:01.00]你好\n[00:03.00]World".toByteArray(StandardCharsets.UTF_8)
        val mp3Utf8 = id3v2(3, listOf(id3Frame(3, "USLT", utf8Payload)))
        assertEquals("[00:01.00]你好\n[00:03.00]World", AudioTagLyricsReader.read(ByteArrayInputStream(mp3Utf8)))

        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val utf16Payload = byteArrayOf(1) + "chi".toByteArray(StandardCharsets.ISO_8859_1) +
            byteArrayOf(0, 0) + bom + "[00:02.00]测试歌词".toByteArray(StandardCharsets.UTF_16LE)
        val mp3Utf16 = id3v2(3, listOf(id3Frame(3, "USLT", utf16Payload)))
        assertEquals("[00:02.00]测试歌词", AudioTagLyricsReader.read(ByteArrayInputStream(mp3Utf16)))
    }

    @Test
    fun `reads id3v24 sylt and parses through lyric pipeline`() {
        val payload = ByteArrayOutputStream().apply {
            write(3) // UTF-8
            write("eng".toByteArray(StandardCharsets.ISO_8859_1))
            write(2) // ms timestamp
            write(1) // lyrics
            write(0) // empty description
            write("First line".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(intBE(1500))
            write("Second line".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(intBE(4250))
        }.toByteArray()
        val mp3 = id3v2(4, listOf(id3Frame(4, "SYLT", payload)))
        val lrc = AudioTagLyricsReader.read(ByteArrayInputStream(mp3))
        assertEquals("[00:01.500]First line\n[00:04.250]Second line", lrc)

        val doc = LyricPipeline.parse(LyricRequest(format = LyricFormat.AUTO, text = lrc!!))
        assertNotNull(doc)
        assertEquals(2, doc!!.lines.size)
        assertEquals("First line", doc.lines[0].text)
        assertEquals(1500L, doc.lines[0].startMs)
        assertEquals("Second line", doc.lines[1].text)
        assertEquals(4250L, doc.lines[1].startMs)
    }

    @Test
    fun `reads flac vorbis comment lyrics after skipped picture block`() {
        val pictureBlock = ByteArray(1024) { 0x5A }
        val comments = vorbisCommentBlock(listOf("TITLE=Demo", "LYRICS=[00:05.00]FLAC Lyric"))
        val flac = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(StandardCharsets.ISO_8859_1))
            write(6) // PICTURE, not last
            write(u24BE(pictureBlock.size))
            write(pictureBlock)
            write(0x84) // VORBIS_COMMENT, last
            write(u24BE(comments.size))
            write(comments)
        }.toByteArray()

        assertEquals("[00:05.00]FLAC Lyric", AudioTagLyricsReader.read(ByteArrayInputStream(flac)))
    }

    @Test
    fun `reads ogg opus tags lyrics`() {
        val headPacket = "OpusHead".toByteArray(StandardCharsets.US_ASCII) + ByteArray(11)
        val tagsPacket = "OpusTags".toByteArray(StandardCharsets.US_ASCII) +
            vorbisCommentBlock(listOf("ARTIST=Tester", "LYRICS=[00:09.00]Opus Line"))
        val ogg = ByteArrayOutputStream().apply {
            write(oggPage(headPacket))
            write(oggPage(tagsPacket))
        }.toByteArray()

        assertEquals("[00:09.00]Opus Line", AudioTagLyricsReader.read(ByteArrayInputStream(ogg)))
    }

    @Test
    fun `reads mp4 copyright lyr atom after skipped mdat box`() {
        val dataPayload = ByteArray(8) + "[00:03.00]M4A 歌词".toByteArray(StandardCharsets.UTF_8)
        val dataBox = mp4Box("data".toByteArray(StandardCharsets.ISO_8859_1), dataPayload)
        val lyrBox = mp4Box(byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte()), dataBox)
        val ilstBox = mp4Box("ilst".toByteArray(StandardCharsets.ISO_8859_1), lyrBox)
        val metaBox = mp4Box("meta".toByteArray(StandardCharsets.ISO_8859_1), ByteArray(4) + ilstBox)
        val udtaBox = mp4Box("udta".toByteArray(StandardCharsets.ISO_8859_1), metaBox)
        val moovBox = mp4Box("moov".toByteArray(StandardCharsets.ISO_8859_1), udtaBox)
        val ftypBox = mp4Box("ftyp".toByteArray(StandardCharsets.ISO_8859_1), "M4A ".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(4))
        val mdatBox = mp4Box("mdat".toByteArray(StandardCharsets.ISO_8859_1), ByteArray(2048) { 0x11 })

        val m4a = ftypBox + mdatBox + moovBox
        assertEquals("[00:03.00]M4A 歌词", AudioTagLyricsReader.read(ByteArrayInputStream(m4a)))
    }

    @Test
    fun `returns null when audio has no lyric tags`() {
        val titlePayload = byteArrayOf(3) + "No Lyrics Here".toByteArray(StandardCharsets.UTF_8)
        val mp3 = id3v2(3, listOf(id3Frame(3, "TIT2", titlePayload)))
        assertNull(AudioTagLyricsReader.read(ByteArrayInputStream(mp3)))
    }

    private fun id3v2(major: Int, frames: List<ByteArray>): ByteArray {
        val body = frames.fold(ByteArrayOutputStream()) { acc, frame -> acc.apply { write(frame) } }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray(StandardCharsets.ISO_8859_1))
            write(major)
            write(0)
            write(0)
            write(synchsafe(body.size))
            write(body)
        }.toByteArray()
    }

    private fun id3Frame(major: Int, id: String, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(id.toByteArray(StandardCharsets.ISO_8859_1))
            write(if (major == 4) synchsafe(payload.size) else intBE(payload.size))
            write(0)
            write(0)
            write(payload)
        }.toByteArray()

    private fun vorbisCommentBlock(entries: List<String>): ByteArray {
        val vendor = "test".toByteArray(StandardCharsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(intLE(vendor.size))
            write(vendor)
            write(intLE(entries.size))
            for (entry in entries) {
                val bytes = entry.toByteArray(StandardCharsets.UTF_8)
                write(intLE(bytes.size))
                write(bytes)
            }
        }.toByteArray()
    }

    private fun oggPage(packet: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write("OggS".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(22))
            write(1) // 1 segment
            write(packet.size)
            write(packet)
        }.toByteArray()

    private fun mp4Box(type: ByteArray, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(intBE(payload.size + 8))
            write(type)
            write(payload)
        }.toByteArray()

    private fun synchsafe(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte(),
    )

    private fun u24BE(value: Int): ByteArray = byteArrayOf(
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun intBE(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun intLE(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )
}
