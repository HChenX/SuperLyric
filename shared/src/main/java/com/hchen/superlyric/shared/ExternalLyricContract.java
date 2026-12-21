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
package com.hchen.superlyric.shared;

/**
 * {@code system_server} 与模块自身进程之间的本地歌词解析 IPC 契约。
 */
public final class ExternalLyricContract {
    public static final String AUTHORITY = "com.hchen.superlyric.local_lyric";
    public static final String AUTHORITY_URI = "content://" + AUTHORITY;
    public static final String METHOD_RESOLVE = "resolve";

    public static final String EXTRA_PACKAGE = "package";
    public static final String EXTRA_MEDIA_ID = "media_id";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ALBUM = "album";
    public static final String EXTRA_DURATION_MS = "duration_ms";

    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_FRAME = "frame";

    public static final String STATUS_OK = "OK";
    public static final String STATUS_NO_LYRICS = "NO_LYRICS";
    public static final String STATUS_UNAVAILABLE = "UNAVAILABLE";

    private ExternalLyricContract() {
    }
}
