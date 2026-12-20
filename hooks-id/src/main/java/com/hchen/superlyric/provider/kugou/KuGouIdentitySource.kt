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

import android.media.MediaMetadata
import com.hchen.superlyric.identity.BaseIdentitySource
import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.shared.HostTrackFacts
import com.hchen.superlyric.shared.toTrackIdentity

/** 普通播放不一定有 MEDIA_ID，使用与歌词回调同源的播放哈希。 */
class KuGouIdentitySource(private val providerTag: String) : BaseIdentitySource() {
    override fun install() = KuGouAnchors.install()

    override fun current(metadata: MediaMetadata): TrackIdentity? {
        val hash = TrackIdentity.usableId(KuGouAnchors.playingHash()) ?: return null
        val identity = metadata.toTrackIdentity(providerTag, hash)
        update(HostTrackFacts(identity))
        return identity
    }
}
