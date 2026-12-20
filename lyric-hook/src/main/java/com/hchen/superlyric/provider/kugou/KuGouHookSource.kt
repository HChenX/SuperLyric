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
package com.hchen.superlyric.provider.kugou

import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.kernel.orchestrate.LyricSource
import com.hchen.superlyric.kernel.outcome.LyricOutcome
import com.hchen.superlyric.kernel.parse.LyricPayloadHeuristics
import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import com.hchen.superlyric.provider.base.FetchSlot
import com.hchen.superlyric.provider.base.InstallableLyricSource
import com.hchen.superlyric.provider.base.KeyedStash
import com.hchen.superlyric.provider.base.SourceRequestGate
import com.hchen.superlyric.provider.base.withMetadata
import com.hchen.superlyric.utils.LyricCacheStore
import com.hchen.superlyric.utils.LyricDiag
import java.io.File

class KuGouHookSource : InstallableLyricSource {
    override val sourceName = "KuGouHook"
    private val requests = SourceRequestGate()
    private val pending = KeyedStash<KuGouAnchors.LyricEvent>()
    private val fetch = FetchSlot()

    override fun install() {
        KuGouAnchors.subscribe { event ->
            val hash = TrackIdentity.usableId(event.hash) ?: return@subscribe
            synchronized(this) {
                pending.put(hash, event)
                resolvePending()
            }
        }
    }

    @Synchronized
    override fun start(identity: TrackIdentity, session: LyricSource.Session) {
        fetch.invalidate()
        requests.open(identity, session)
        resolvePending()
    }

    @Synchronized
    override fun cancel() {
        requests.invalidate()
        pending.clear()
        fetch.invalidate()
    }

    private fun resolvePending() {
        val request = requests.current() ?: return
        val identity = request.identity
        val event = pending.takeIf(identity.stableId) ?: return
        fetch.launch(sourceName, request.session) {
            if (event.noLyrics) return@launch LyricOutcome.NoLyrics("kugou: host reported empty lyrics")
            val payload = if (!event.krc.isNullOrBlank()) {
                LyricRequest(LyricFormat.KRC, text = event.krc, durationMs = identity.durationMs)
            } else {
                val file = event.path?.let(::File)
                if (file == null || !file.isAbsolute || !file.isFile ||
                    file.length() > LyricCacheStore.MAX_PAYLOAD_BYTES
                ) {
                    return@launch LyricOutcome.Unsupported("kugou: no readable lyric file")
                }
                val format = when (file.extension.lowercase()) {
                    "krc" -> LyricFormat.KRC
                    "lrc" -> LyricFormat.GENERAL
                    else -> return@launch LyricOutcome.Unsupported("kugou: not a timed lyric file")
                }
                LyricRequest(format, bytes = file.readBytes(), durationMs = identity.durationMs)
            }
            val doc = LyricDiag.parse(sourceName, payload)
            if (doc == null || !LyricPayloadHeuristics.hasUsableTiming(doc)) {
                return@launch LyricOutcome.Unsupported(sourceName)
            }
            LyricOutcome.Success(doc.withMetadata(identity))
        }
    }
}
