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

import com.hchen.hooktool.core.CoreTool;
import com.hchen.hooktool.hook.AbsHook;
import com.hchen.hooktool.log.XposedLog;

import java.lang.reflect.Method;

/**
 * 宿主登录用户 ID 捕获：hook Profile.getUserId()，供纯网络云盘取词使用。
 */
public final class NeteaseUserId {
    private static final String TAG = "NeteaseUserId";

    /** 宿主登录用户 ID；0 表示未知 */
    private static volatile long sUserId;

    private NeteaseUserId() {
    }

    public static void install(@NonNull ClassLoader loader) {
        try {
            Class<?> profile = CoreTool.findClassIfExists("com.netease.cloudmusic.meta.Profile", loader);
            if (profile == null) {
                XposedLog.logW(TAG, "Profile class not found; userId unavailable");
                return;
            }
            Method getUserId = null;
            for (Method method : profile.getDeclaredMethods()) {
                if ("getUserId".equals(method.getName()) && method.getParameterCount() == 0
                        && method.getReturnType() == long.class) {
                    getUserId = method;
                    break;
                }
            }
            if (getUserId == null) {
                XposedLog.logW(TAG, "Profile.getUserId not found");
                return;
            }
            getUserId.setAccessible(true);
            CoreTool.hookAll(new Method[]{getUserId}, new AbsHook() {
                @Override
                public void after() {
                    if (sUserId > 0) {
                        unhookSelf();
                        return;
                    }
                    Object result = getResult();
                    if (result instanceof Number && ((Number) result).longValue() > 0) {
                        sUserId = ((Number) result).longValue();
                        unhookSelf();
                        XposedLog.logD(TAG, "Captured host userId=" + sUserId);
                    }
                }
            });
        } catch (Throwable t) {
            XposedLog.logW(TAG, "userId capture failed: " + t.getMessage());
        }
    }

    /** 当前捕获的宿主登录用户 ID；0 表示未知 */
    public static long current() {
        return sUserId;
    }
}
