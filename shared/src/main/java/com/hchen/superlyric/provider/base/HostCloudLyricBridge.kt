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
package com.hchen.superlyric.provider.base

/**
 * 宿主云盘歌词桥：由 hook 层实现，供网络来源在 `song/lyric/v1` 返回占位时
 * 主动经宿主私有云盘歌词接口（`cloud/lyric/get`）取上传文件提取的嵌入歌词。
 *
 * 实测（网易云 9.5.70）：云盘未匹配曲的 `song/lyric/v1` 只回
 * `{"uncollected":true,"lrc":"[00:00.00]暂无歌词"}`；有效歌词仅在
 * `cloud/lyric/get?songId=<id>&userId=<uid>&kv=0&lv=0`。
 */
interface HostCloudLyricBridge {

    /**
     * 经宿主请求云盘歌词。实现必须自行切换到工作线程，禁止在编排线程做网络 IO。
     *
     * @return null 表示宿主通道不可用或未取到歌词；调用方据此回落既有失败语义
     */
    fun fetchCloudLyric(songId: Long): CloudLyricText?

    /**
     * @param lrc          普通 LRC（云盘场景为上传文件嵌入歌词，服务端提取）
     * @param karaokeLyric 云盘卡拉 OK 载荷（可能为 null）
     */
    data class CloudLyricText(
        val lrc: String?,
        val karaokeLyric: String?,
    )
}
