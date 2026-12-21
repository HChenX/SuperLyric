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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.hchen.hooktool.log.AndroidLog
import com.hchen.superlyric.bridge.LyricDocAdapter
import com.hchen.superlyric.kernel.model.LyricDoc
import com.hchen.superlyric.shared.ExternalLyricContract
import com.hchen.superlyric.utils.LyricSanitizer
import com.hchen.superlyricapi.model.PlaybackState
import com.hchen.superlyricapi.model.State
import com.hchen.superlyricapi.wire.Frame

/**
 * 供 `system_server` 调用的本地歌词解析入口，仅接受 `SYSTEM_UID`。
 */
class LocalLyricProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Process.SYSTEM_UID) {
            throw SecurityException("Unauthorized caller")
        }
        if (method != ExternalLyricContract.METHOD_RESOLVE || extras == null) return null

        val ctx = context ?: return unavailableBundle()
        val packageName = extras.getString(ExternalLyricContract.EXTRA_PACKAGE).orEmpty()
        val mediaId = extras.getString(ExternalLyricContract.EXTRA_MEDIA_ID)
        val title = extras.getString(ExternalLyricContract.EXTRA_TITLE).orEmpty()
        val artist = extras.getString(ExternalLyricContract.EXTRA_ARTIST).orEmpty()
        val album = extras.getString(ExternalLyricContract.EXTRA_ALBUM).orEmpty()
        val durationMs = extras.getLong(ExternalLyricContract.EXTRA_DURATION_MS, 0L)
        if (packageName.isEmpty() || title.isBlank()) return unavailableBundle()

        return when (val result = LocalLyricResolver.resolve(ctx, packageName, mediaId, title, artist, album, durationMs)) {
            is LocalLyricResolver.Result.Found -> encodeResponse(
                ExternalLyricContract.STATUS_OK, packageName, result.doc,
            )

            is LocalLyricResolver.Result.NoLyrics -> encodeResponse(
                ExternalLyricContract.STATUS_NO_LYRICS, packageName, result.doc,
            )

            LocalLyricResolver.Result.Unavailable -> unavailableBundle()
        }
    }

    private fun encodeResponse(status: String, packageName: String, doc: LyricDoc): Bundle {
        val lyric = LyricDocAdapter.toLyric(doc)?.let(LyricSanitizer::sanitizeLyric)
            ?: return unavailableBundle()
        if (lyric.title.trim().isEmpty()) return unavailableBundle()
        val frameBytes = try {
            val state = State(lyric.id, -1, 0L, 1f, PlaybackState.PLAYING)
            Frame.full(lyric, state, packageName).encode()
        } catch (t: Throwable) {
            AndroidLog.logW(TAG, "Failed to encode lyric frame for $packageName", t)
            return unavailableBundle()
        }
        return Bundle().apply {
            putString(ExternalLyricContract.EXTRA_STATUS, status)
            putByteArray(ExternalLyricContract.EXTRA_FRAME, frameBytes)
        }
    }

    private fun unavailableBundle(): Bundle = Bundle().apply {
        putString(ExternalLyricContract.EXTRA_STATUS, ExternalLyricContract.STATUS_UNAVAILABLE)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private companion object {
        const val TAG = "LocalLyricProvider"
    }
}
