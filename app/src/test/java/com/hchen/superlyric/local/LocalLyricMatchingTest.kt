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
package com.hchen.superlyric.local

import com.hchen.superlyric.kernel.decode.PowerampTextDecoder
import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricPipeline
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class LocalLyricMatchingTest {

    @Test
    fun `extractTrackStableId parses musicolet ids and rejects placeholders`() {
        val pkg = "in.krosbits.musicolet"
        assertEquals("musicolet:12345", LocalLyricResolver.extractTrackStableId(pkg, "musicolet.media.r.7.s_12345"))
        assertEquals("musicolet:42", LocalLyricResolver.extractTrackStableId(pkg, "musicolet.media.r.3.s_42"))
        assertEquals("musicolet:99", LocalLyricResolver.extractTrackStableId(pkg, "99"))

        assertNull(LocalLyricResolver.extractTrackStableId(pkg, "0"))
        assertNull(LocalLyricResolver.extractTrackStableId(pkg, "-1"))
        assertNull(LocalLyricResolver.extractTrackStableId(pkg, "unknown"))
        assertNull(LocalLyricResolver.extractTrackStableId(pkg, "musicolet.media.r.7"))
        assertNull(LocalLyricResolver.extractTrackStableId(pkg, "musicolet.media.r.7.s_0"))
    }

    @Test
    fun `selectBest prefers exact title, artist, album, and closest duration`() {
        val tracks = listOf(
            LocalAudioMatcher.AudioTrack(1L, "Night", "Artist A", "Album 1", 180_000L, "night1.flac", "Music/", "external_primary"),
            LocalAudioMatcher.AudioTrack(2L, "Night", "Artist A", "Album 2", 180_200L, "night2.flac", "Music/", "external_primary"),
            LocalAudioMatcher.AudioTrack(3L, "Night", "Artist B", "Album 2", 180_000L, "night3.flac", "Music/", "external_primary"),
            LocalAudioMatcher.AudioTrack(4L, "", "Artist C", "Album 3", 200_000L, "Starlight.mp3", "Music/", "external_primary"),
        )

        val matched = LocalAudioMatcher.selectBest(tracks, "Night", "Artist A", "Album 2", 180_100L)
        assertEquals(2L, matched?.id)

        val stemMatched = LocalAudioMatcher.selectBest(tracks, "Starlight", "Artist C", "", 200_000L)
        assertEquals(4L, stemMatched?.id)

        assertNull(LocalAudioMatcher.selectBest(tracks, "Night", "Artist A", "Album 1", 250_000L))
    }

    @Test
    fun `candidateDocIds handles primary root, subfolders, sd volumes, and ordering`() {
        assertEquals(
            listOf(
                "primary:Music/Rock/Song.lrc",
                "primary:Music/Rock/Song.flac.lrc",
                "primary:Music/Rock/Song.txt",
            ),
            SafLrcLocator.candidateDocIds("primary:", "external_primary", "Music/Rock/", "Song.flac"),
        )

        assertEquals(
            listOf(
                "primary:Music/Rock/Song.lrc",
                "primary:Music/Rock/Song.flac.lrc",
                "primary:Music/Rock/Song.txt",
            ),
            SafLrcLocator.candidateDocIds("primary:Music", "external_primary", "Music/Rock/", "Song.flac"),
        )

        assertTrue(SafLrcLocator.candidateDocIds("primary:Podcasts", "external_primary", "Music/Rock/", "Song.flac").isEmpty())
        assertTrue(SafLrcLocator.candidateDocIds("1234-5678:Music", "external_primary", "Music/", "Song.flac").isEmpty())
        assertEquals(
            listOf(
                "1234-5678:Music/Track.lrc",
                "1234-5678:Music/Track.mp3.lrc",
                "1234-5678:Music/Track.txt",
            ),
            SafLrcLocator.candidateDocIds("1234-5678:Music", "1234-5678", "Music/", "Track.mp3"),
        )
    }

    @Test
    fun `decodes utf8, bom, utf16, and gbk sidecar lrc files cleanly`() {
        val sample = "[00:01.00]你好世界\n[00:03.50]Hello World\n"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            sample.toByteArray(StandardCharsets.UTF_8)
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            sample.toByteArray(StandardCharsets.UTF_16LE)
        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            sample.toByteArray(StandardCharsets.UTF_16BE)
        val gbk = sample.toByteArray(Charset.forName("GBK"))

        for (bytes in listOf(sample.toByteArray(StandardCharsets.UTF_8), utf8Bom, utf16Le, utf16Be, gbk)) {
            val decoded = PowerampTextDecoder.decode(bytes)
            val doc = LyricPipeline.parse(LyricRequest(format = LyricFormat.AUTO, text = decoded))
            assertNotNull(doc)
            assertEquals(2, doc!!.lines.size)
            assertEquals("你好世界", doc.lines[0].text)
            assertEquals("Hello World", doc.lines[1].text)
        }
    }
}
