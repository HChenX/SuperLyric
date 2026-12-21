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

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.hchen.hooktool.log.AndroidLog
import com.hchen.superlyric.data.PrefsKey

/**
 * 本地音频权限与用户授权的 SAF 歌词目录持久化管理。
 */
object LocalLyricPrefs {
    private const val TAG = "LocalLyricPrefs"

    fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun hasAudioPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, requiredAudioPermission()) ==
            PackageManager.PERMISSION_GRANTED

    fun getTreeUris(context: Context): List<Uri> {
        val prefs = context.getSharedPreferences(PrefsKey.PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getStringSet(PrefsKey.LOCAL_LYRIC_TREE_URIS, null).orEmpty()
        if (stored.isEmpty()) return emptyList()

        val persisted = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()

        val valid = stored.filter { it in persisted }
        if (valid.size != stored.size) {
            prefs.edit { putStringSet(PrefsKey.LOCAL_LYRIC_TREE_URIS, valid.toSet()) }
        }
        return valid.map(Uri::parse)
    }

    fun addTreeUri(context: Context, uri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        return try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
            val prefs = context.getSharedPreferences(PrefsKey.PREFS_NAME, Context.MODE_PRIVATE)
            val updated = LinkedHashSet(prefs.getStringSet(PrefsKey.LOCAL_LYRIC_TREE_URIS, null).orEmpty())
            updated += uri.toString()
            prefs.edit { putStringSet(PrefsKey.LOCAL_LYRIC_TREE_URIS, updated) }
            true
        } catch (t: Throwable) {
            AndroidLog.logW(TAG, "Failed to persist SAF tree URI: $uri", t)
            false
        }
    }

    fun clearTreeUris(context: Context) {
        val prefs = context.getSharedPreferences(PrefsKey.PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getStringSet(PrefsKey.LOCAL_LYRIC_TREE_URIS, null).orEmpty()
        for (raw in stored) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(raw),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (ignored: Throwable) {
            }
        }
        prefs.edit { remove(PrefsKey.LOCAL_LYRIC_TREE_URIS) }
    }
}
