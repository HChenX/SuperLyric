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

import android.content.Context;
import android.content.SharedPreferences;

import com.hchen.superlyric.publisher.AbsPublisher;

/**
 * 宿主登录用户 ID：直接读宿主 prefs 的 currentUserId（退 userId / URS_USER_ID_KEY）。
 * 无 hook、无网络；同一进程内 SharedPreferences 共享，切换账号即时反映。
 */
public final class NeteaseUserId {
    private static final String PREFS = "com.netease.cloudmusic.preferences";
    private static final String KEY_CURRENT_UID = "currentUserId";
    private static final String KEY_UID = "userId";
    private static final String PREFS_LOGIN = "core_login_sp";
    private static final String KEY_URS_UID = "URS_USER_ID_KEY";

    private NeteaseUserId() {
    }

    /** 当前登录用户 ID；0 表示未知或未登录 */
    public static long current() {
        Context context = AbsPublisher.getAppContext();
        if (context == null) return 0L;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long uid = prefs.getLong(KEY_CURRENT_UID, 0L);
            if (uid > 0L) return uid;
            long uidByString = parseUid(prefs.getString(KEY_UID, null));
            if (uidByString > 0L) return uidByString;
            SharedPreferences login = context.getSharedPreferences(PREFS_LOGIN, Context.MODE_PRIVATE);
            return parseUid(login.getString(KEY_URS_UID, null));
        } catch (Throwable t) {
            return 0L;
        }
    }

    // package-private：供 NeteaseUserIdTest 直接调用
    static long parseUid(String raw) {
        if (raw == null || raw.isEmpty()) return 0L;
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0L ? value : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
