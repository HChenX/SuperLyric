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
package com.hchen.superlyric.provider.netease

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NeteaseApiSourceTest {
    private val source = NeteaseApiSource()

    @Test
    fun `uncollected marks cloud placeholder`() {
        val payload = JSONObject().put("uncollected", true)
        assertTrue(source.isCloudPlaceholder(payload, "[00:00.00]x"))
    }

    @Test
    fun `placeholder text marks cloud placeholder`() {
        assertTrue(source.isCloudPlaceholder(JSONObject(), "[00:00.00]暂无歌词"))
    }

    @Test
    fun `normal lyric is not placeholder`() {
        assertFalse(source.isCloudPlaceholder(JSONObject(), "[00:00.00]你好"))
    }

    @Test
    fun `bilingual pair splits to non-Chinese main and Chinese translation`() {
        val lrc = buildString {
            appendLine("[00:12.250]俱乐部不是找另一半的绝佳场所")
            appendLine("[00:12.250]The club isn't the best place")
            appendLine("[00:14.420]所以酒吧很适合我")
            append("[00:14.420]So the bar is where I go")
        }
        val split = source.splitCloudBilingual(lrc)
        assertTrue(split.main.contains("The club"))
        assertFalse(split.main.contains("俱乐部"))
        val translation = split.translation
        assertNotNull(translation)
        assertTrue(translation!!.contains("俱乐部"))
    }

    @Test
    fun `same language lines are not split`() {
        val lrc = "[00:01.00]你好\n[00:01.00]世界"
        val split = source.splitCloudBilingual(lrc)
        assertNull(split.translation)
        assertTrue(split.main.contains("你好"))
        assertTrue(split.main.contains("世界"))
    }

    @Test
    fun `lines without pair keep translation null`() {
        val lrc = "[00:01.00]hello\n[00:02.00]world"
        assertNull(source.splitCloudBilingual(lrc).translation)
    }
}
