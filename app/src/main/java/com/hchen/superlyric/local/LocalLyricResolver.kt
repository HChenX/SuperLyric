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

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.hchen.hooktool.log.AndroidLog
import com.hchen.superlyric.kernel.decode.AudioTagLyricsReader
import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.kernel.model.LyricDoc
import com.hchen.superlyric.kernel.model.PureMusicDoc
import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricPipeline
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import com.hchen.superlyric.provider.base.withMetadata

/**
 * 在模块自身进程内完成外部播放器的本地歌词解析（SAF 同目录 `.lrc`/`.txt` 优先，其次内嵌标签）。
 */
object LocalLyricResolver {
    private const val TAG = "LocalLyricResolver"
    private const val MUSICOLET_PKG = "in.krosbits.musicolet"
    private val MUSICOLET_MEDIA_ID = Regex("""^musicolet\.media\.r\.\d+\.s_(\d+)$""")
    private val NUMERIC_ID = Regex("""^(\d+)$""")

    sealed interface Result {
        data class Found(val doc: LyricDoc) : Result
        data class NoLyrics(val doc: LyricDoc) : Result
        data object Unavailable : Result
    }

    fun resolve(
        context: Context,
        packageName: String,
        mediaId: String?,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): Result {
        if (title.isBlank() || !LocalLyricPrefs.hasAudioPermission(context)) {
            return Result.Unavailable
        }

        val stableId = extractTrackStableId(packageName, mediaId)
        val identity = TrackIdentity(packageName, stableId, title, artist, durationMs)
        val track = LocalAudioMatcher.findTrack(context, title, artist, album, durationMs)
            ?: return Result.Unavailable

        var sawAnyRawText = false

        val sidecar = SafLrcLocator.readSidecarLrc(
            context, track.volumeName, track.relativePath, track.displayName,
        )
        if (!sidecar.text.isNullOrBlank()) {
            sawAnyRawText = true
            parseText(sidecar.text, identity)?.let { doc ->
                AndroidLog.logD(TAG, "Resolved SAF LRC for \"${identity.title}\" (${doc.lines.size} lines)")
                return Result.Found(doc.withMetadata(identity))
            }
        }

        val (embeddedText, embeddedChecked) = readEmbeddedLyrics(context, track.id)
        if (!embeddedText.isNullOrBlank()) {
            sawAnyRawText = true
            parseText(embeddedText, identity)?.let { doc ->
                AndroidLog.logD(TAG, "Resolved embedded lyrics for \"${identity.title}\" (${doc.lines.size} lines)")
                return Result.Found(doc.withMetadata(identity))
            }
        }

        // 未打轴纯文本或音频流读取失败不得误判为纯音乐占位。
        if (!sawAnyRawText && embeddedChecked) {
            AndroidLog.logD(TAG, "No local lyrics for \"${identity.title}\"")
            return Result.NoLyrics(
                PureMusicDoc.create(
                    title = identity.title,
                    artist = identity.artist,
                    durationMs = identity.durationMs,
                    lyricId = identity.stableId,
                ),
            )
        }
        return Result.Unavailable
    }

    internal fun extractTrackStableId(packageName: String, mediaId: String?): String? {
        val trimmed = mediaId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (packageName == MUSICOLET_PKG) {
            val raw = MUSICOLET_MEDIA_ID.matchEntire(trimmed)?.groupValues?.get(1)
                ?: NUMERIC_ID.matchEntire(trimmed)?.groupValues?.get(1)
                ?: return null
            val usable = TrackIdentity.usableId(raw) ?: return null
            val parsed = usable.toIntOrNull() ?: return null
            return if (parsed > 0) TrackIdentity.stableId("musicolet", usable) else null
        }
        return TrackIdentity.usableId(trimmed)
    }

    private fun parseText(text: String, identity: TrackIdentity): LyricDoc? =
        try {
            LyricPipeline.parse(
                LyricRequest(
                    format = LyricFormat.AUTO,
                    text = text,
                    lyricId = identity.stableId,
                ),
            )?.takeUnless { it.isEmpty }
        } catch (t: Throwable) {
            AndroidLog.logW(TAG, "Failed to parse lyrics for \"${identity.title}\": ${t.message}")
            null
        }

    private fun readEmbeddedLyrics(context: Context, trackId: Long): Pair<String?, Boolean> {
        val audioUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, trackId)
        return try {
            val stream = context.contentResolver.openInputStream(audioUri) ?: return null to false
            stream.use { AudioTagLyricsReader.read(it) } to true
        } catch (t: Throwable) {
            AndroidLog.logD(TAG, "Failed to read embedded tags for $audioUri: ${t.message}")
            null to false
        }
    }
}
