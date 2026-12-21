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

import android.content.Context
import android.provider.MediaStore
import com.hchen.hooktool.log.AndroidLog
import com.hchen.superlyric.kernel.identity.TrackIdentity
import kotlin.math.abs

/**
 * 通过系统 `MediaStore` 将外部播放器上报的曲目元数据匹配到本地音频文件。
 */
object LocalAudioMatcher {
    private const val TAG = "LocalAudioMatcher"
    private const val MAX_QUERY_ROWS = 40

    data class AudioTrack(
        val id: Long,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val displayName: String,
        val relativePath: String?,
        val volumeName: String?,
    )

    fun findTrack(
        context: Context,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): AudioTrack? {
        if (!LocalLyricPrefs.hasAudioPermission(context)) return null
        val trimmedTitle = title.trim()
        if (trimmedTitle.isEmpty()) return null

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.VOLUME_NAME,
        )

        val candidates = ArrayList<AudioTrack>()
        queryTracks(
            context, projection,
            "${MediaStore.Audio.Media.TITLE} = ? COLLATE NOCASE",
            arrayOf(trimmedTitle),
            candidates,
        )
        selectBest(candidates, trimmedTitle, artist, album, durationMs)?.let { return it }

        // 无标题标签的音频常被播放器回退为文件名（不含扩展名）。
        queryTracks(
            context, projection,
            "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?",
            arrayOf("$trimmedTitle.%"),
            candidates,
        )
        return selectBest(candidates.distinctBy { it.id }, trimmedTitle, artist, album, durationMs)
    }

    internal fun selectBest(
        candidates: List<AudioTrack>,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): AudioTrack? {
        val targetTitle = TrackIdentity.normalizeTitle(title)
        if (targetTitle.isEmpty()) return null
        val targetAlbum = TrackIdentity.normalizeTitle(album)

        var best: AudioTrack? = null
        var bestScore = Int.MIN_VALUE
        for (track in candidates) {
            val titleMatch = TrackIdentity.normalizeTitle(track.title) == targetTitle
            val stemMatch = TrackIdentity.normalizeTitle(fileStem(track.displayName)) == targetTitle
            if (!titleMatch && !stemMatch) continue
            if (!TrackIdentity.artistCompatible(artist, track.artist)) continue
            if (!TrackIdentity.durationCompatible(durationMs, track.durationMs)) continue

            var score = if (titleMatch) 100 else 60
            if (artist.isNotBlank() && track.artist.isNotBlank()) score += 30
            if (targetAlbum.isNotEmpty() && TrackIdentity.normalizeTitle(track.album) == targetAlbum) {
                score += 15
            }
            if (durationMs > 0L && track.durationMs > 0L) {
                val diff = abs(durationMs - track.durationMs).coerceAtMost(TrackIdentity.DURATION_TOLERANCE_MS)
                score += ((TrackIdentity.DURATION_TOLERANCE_MS - diff) / 100L).toInt()
            }
            if (score > bestScore) {
                bestScore = score
                best = track
            }
        }
        return best
    }

    internal fun fileStem(displayName: String): String {
        val dot = displayName.lastIndexOf('.')
        return if (dot > 0) displayName.substring(0, dot) else displayName
    }

    private fun queryTracks(
        context: Context,
        projection: Array<String>,
        selection: String,
        args: Array<String>,
        out: MutableList<AudioTrack>,
    ) {
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durationIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val relIdx = cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                val volIdx = cursor.getColumnIndex(MediaStore.Audio.Media.VOLUME_NAME)

                var count = 0
                while (cursor.moveToNext() && count < MAX_QUERY_ROWS) {
                    out += AudioTrack(
                        id = cursor.getLong(idIdx),
                        title = cursor.getString(titleIdx).orEmpty(),
                        artist = cursor.getString(artistIdx).orEmpty(),
                        album = cursor.getString(albumIdx).orEmpty(),
                        durationMs = cursor.getLong(durationIdx),
                        displayName = cursor.getString(nameIdx).orEmpty(),
                        relativePath = if (relIdx >= 0) cursor.getString(relIdx) else null,
                        volumeName = if (volIdx >= 0) cursor.getString(volIdx) else null,
                    )
                    count++
                }
            }
        } catch (t: Throwable) {
            AndroidLog.logW(TAG, "MediaStore query failed: ${t.message}")
        }
    }
}
