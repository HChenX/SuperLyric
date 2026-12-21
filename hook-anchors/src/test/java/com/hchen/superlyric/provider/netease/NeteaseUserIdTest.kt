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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NeteaseUserIdTest {
    @Test
    fun `parseUid accepts valid positive id`() {
        assertEquals(6390123052L, NeteaseUserId.parseUid(" 6390123052 "))
    }

    @Test
    fun `parseUid rejects invalid input`() {
        assertEquals(0L, NeteaseUserId.parseUid(null))
        assertEquals(0L, NeteaseUserId.parseUid(""))
        assertEquals(0L, NeteaseUserId.parseUid("abc"))
        assertEquals(0L, NeteaseUserId.parseUid("-5"))
    }
}
