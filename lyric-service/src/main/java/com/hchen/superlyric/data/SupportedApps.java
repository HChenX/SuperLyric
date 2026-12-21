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
package com.hchen.superlyric.data;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 受支持的音乐应用包名集合；UI 标签表仍留在 :app。
 *
 * <p>{@link #PACKAGES} 仅包含需要注入 Hook 的宿主，须与 {@code scope.list} 一致；
 * {@link #EXTERNAL_PACKAGES} 表示零 Hook、由模块进程通过系统 MediaSession 读取本地歌词的应用。
 */
public final class SupportedApps {
    public static final Set<String> PACKAGES = Set.of(
        "com.apple.android.music",
        "cn.wenyu.bodian",
        "com.kugou.android",
        "com.kugou.android.lite",
        "cn.kuwo.player",
        "cn.kuwo.kwmusiccar",
        "com.miui.player",
        "cmccwm.mobilemusic",
        "com.netease.cloudmusic",
        "com.maxmpz.audioplayer",
        "com.luna.music",
        "com.tencent.qqmusic",
        "com.salt.music",
        "com.spotify.music"
    );

    public static final Set<String> EXTERNAL_PACKAGES = Set.of(
        "in.krosbits.musicolet"
    );

    public static final Set<String> ALL_PACKAGES = buildAllPackages();

    public static boolean isExternal(@Nullable String packageName) {
        return packageName != null && EXTERNAL_PACKAGES.contains(packageName);
    }

    private static Set<String> buildAllPackages() {
        Set<String> all = new LinkedHashSet<>(PACKAGES);
        all.addAll(EXTERNAL_PACKAGES);
        return Collections.unmodifiableSet(all);
    }

    private SupportedApps() {
    }
}
