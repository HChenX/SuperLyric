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
import android.net.Uri
import android.provider.DocumentsContract
import com.hchen.hooktool.log.AndroidLog
import com.hchen.superlyric.kernel.decode.PowerampTextDecoder
import com.hchen.superlyric.utils.LyricCacheStore
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * 在用户通过 SAF 授权的音乐目录中按同目录 `.lrc`/`.txt` 规则定位并解码歌词文件。
 */
object SafLrcLocator {
    private const val TAG = "SafLrcLocator"

    data class SidecarResult(val text: String?, val searched: Boolean)

    fun readSidecarLrc(
        context: Context,
        volumeName: String?,
        relativePath: String?,
        displayName: String?,
    ): SidecarResult {
        val trees = LocalLyricPrefs.getTreeUris(context)
        if (trees.isEmpty()) return SidecarResult(null, searched = false)

        var searchedAny = false
        for (treeUri in trees) {
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (t: Throwable) {
                AndroidLog.logD(TAG, "Invalid tree URI $treeUri: ${t.message}")
                continue
            }
            val candidates = candidateDocIds(treeDocId, volumeName, relativePath, displayName)
            if (candidates.isEmpty()) continue
            searchedAny = true
            for (docId in candidates) {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val bytes = readBytesIfExists(context, docUri) ?: continue
                if (bytes.isEmpty()) continue
                val text = PowerampTextDecoder.decode(bytes)
                    .trim()
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                if (text.isNotEmpty()) {
                    return SidecarResult(text, searched = true)
                }
            }
        }
        return SidecarResult(null, searched = searchedAny)
    }

    internal fun candidateDocIds(
        treeDocId: String,
        volumeName: String?,
        relativePath: String?,
        displayName: String?,
    ): List<String> {
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val colon = treeDocId.indexOf(':')
        if (colon <= 0) return emptyList()

        val treeVolume = treeDocId.substring(0, colon)
        val treeDir = treeDocId.substring(colon + 1).trim('/')
        val trackVolume = normalizeVolume(volumeName)
        if (!treeVolume.equals(trackVolume, ignoreCase = true)) return emptyList()

        val trackDir = relativePath.orEmpty().replace('\\', '/').trim('/')
        if (treeDir.isNotEmpty()) {
            val covers = trackDir.equals(treeDir, ignoreCase = true) ||
                trackDir.startsWith("$treeDir/", ignoreCase = true)
            if (!covers) return emptyList()
        }

        val stem = LocalAudioMatcher.fileStem(name)
        val dirPrefix = if (trackDir.isEmpty()) "" else "$trackDir/"
        return listOf(
            "$treeVolume:$dirPrefix$stem.lrc",
            "$treeVolume:$dirPrefix$name.lrc",
            "$treeVolume:$dirPrefix$stem.txt",
        ).distinct()
    }

    private fun normalizeVolume(volumeName: String?): String {
        val raw = volumeName?.trim().orEmpty()
        return if (raw.isEmpty() || raw.equals("external_primary", ignoreCase = true)) {
            "primary"
        } else {
            raw
        }
    }

    private fun readBytesIfExists(context: Context, uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            readBounded(stream, LyricCacheStore.MAX_PAYLOAD_BYTES)
        }
    } catch (_: FileNotFoundException) {
        null
    } catch (t: Throwable) {
        AndroidLog.logD(TAG, "Cannot read SAF doc $uri: ${t.message}")
        null
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray? {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val output = ByteArrayOutputStream(buffer.size)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                AndroidLog.logW(TAG, "LRC file exceeds $limit bytes")
                return null
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}
