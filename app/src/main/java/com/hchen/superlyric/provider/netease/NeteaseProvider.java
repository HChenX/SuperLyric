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

import com.hchen.processor.HookThis;
import com.hchen.superlyric.provider.base.LyricPlan;
import com.hchen.superlyric.provider.base.MusicProvider;
import com.hchen.superlyric.shared.HostIdentitySource;

/**
 * 网易云音乐歌词提供者
 *
 * <p>只走官方接口：在线曲使用 {@code song/lyric/v1} 的 YRC/LRC 与翻译；云盘未匹配曲
 * （{@code isPrivateCloudNotMatchMusic}）由 {@code NeteaseApiSource} 直接请求
 * {@code api/cloud/lyric/get} 取上传文件嵌入的歌词，取不到时按占位文本处理。
 */
@HookThis(targetPackage = "com.netease.cloudmusic")
public class NeteaseProvider extends MusicProvider {
    private static final String TAG = "NeteaseProvider";

    private final NeteaseIdentitySource neteaseIdentity = new NeteaseIdentitySource(TAG);

    @NonNull
    @Override
    protected String getProviderTag() {
        return TAG;
    }

    @NonNull
    @Override
    protected HostIdentitySource createIdentitySource() {
        return neteaseIdentity;
    }

    @NonNull
    @Override
    protected LyricPlan createLyricPlan() {
        return new LyricPlan(null, new NeteaseApiSource(new NeteaseUserIdBridge()));
    }
}
