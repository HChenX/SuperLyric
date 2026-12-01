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
import com.hchen.superlyric.kernel.orchestrate.LyricOrchestrator;
import com.hchen.superlyric.provider.base.LyricPlan;
import com.hchen.superlyric.provider.base.MusicProvider;
import com.hchen.superlyric.shared.HostIdentitySource;

/**
 * 网易云音乐歌词提供者
 *
 * <p>Hook 与官方接口双路径。Hook 锚点位于宿主 LrcLoaderManager 的歌词装载漏斗，
 * 捕获宿主已解析的歌词模型：云盘未匹配曲目（{@code isPrivateCloudNotMatchMusic}）
 * 只有私有云盘接口 {@code cloud/lyric/get} 的歌词，{@code song/lyric/v1} 对这类曲
 * 只回「暂无歌词」占位，因此云盘曲坚持等 Hook 捕获；在线曲由装载分派信号提前放行，
 * 走 {@code NeteaseApiSource} 的官方接口（YRC/LRC 与翻译），其后到达的 Hook 捕获
 * 若内容等价仍可按迟到成功抢占。
 */
@HookThis(targetPackage = "com.netease.cloudmusic")
public class NeteaseProvider extends MusicProvider {
    private static final String TAG = "NeteaseProvider";

    /**
     * Hook 等待窗口：云盘曲的私有云歌词往返实测约 300~600ms，默认 800ms 偏紧；
     * 放宽到 1200ms 只影响已知云盘曲的等待。在线曲与未知曲由 Hook 来源自行提前
     * 放行（装载分派信号 / 300ms 未知宽限），不受此窗口拖累。
     */
    private static final long HOOK_TIMEOUT_MS = 1_200L;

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
        return new LyricPlan(new NeteaseHookSource(), new NeteaseApiSource(new NeteaseCloudLyricBridge()));
    }

    @NonNull
    @Override
    protected LyricOrchestrator.Config orchestratorConfig() {
        // @JvmOverloads 生成的单参重载；其余参数取类内默认值
        return new LyricOrchestrator.Config(HOOK_TIMEOUT_MS);
    }
}
