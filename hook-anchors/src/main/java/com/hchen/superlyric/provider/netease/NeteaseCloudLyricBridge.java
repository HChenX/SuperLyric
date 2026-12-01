/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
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
package com.hchen.superlyric.provider.netease;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.superlyric.provider.base.HostCloudLyricBridge;

/**
 * 宿主云盘歌词桥实现：委托 {@link NeteaseLyricAnchors#fetchCloudLyric(long)}
 * 经宿主 NeteaseMusicApiImpl.F0 请求 cloud/lyric/get。
 */
public final class NeteaseCloudLyricBridge implements HostCloudLyricBridge {

    @Nullable
    @Override
    public CloudLyricText fetchCloudLyric(long songId) {
        NeteaseLyricAnchors.LyricCapture capture = NeteaseLyricAnchors.fetchCloudLyric(songId);
        if (capture == null) return null;
        boolean hasLrc = capture.lrc() != null && !capture.lrc().isBlank();
        boolean hasKaraoke = capture.karaokeLyric() != null && !capture.karaokeLyric().isBlank();
        if (!hasLrc && !hasKaraoke) return null;
        return new CloudLyricText(capture.lrc(), capture.karaokeLyric());
    }
}
