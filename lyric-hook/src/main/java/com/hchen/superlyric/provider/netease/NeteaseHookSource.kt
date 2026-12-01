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

import android.content.Context
import com.hchen.hooktool.ModuleData
import com.hchen.hooktool.log.XposedLog
import com.hchen.superlyric.kernel.catalog.CatalogIds
import com.hchen.superlyric.kernel.catalog.LyricCatalog
import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.kernel.model.LyricDoc
import com.hchen.superlyric.kernel.orchestrate.LyricSource
import com.hchen.superlyric.kernel.outcome.LyricOutcome
import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import com.hchen.superlyric.provider.base.InstallableLyricSource
import com.hchen.superlyric.provider.base.KeyedStash
import com.hchen.superlyric.provider.base.SourceRequestGate
import com.hchen.superlyric.provider.base.withMetadata
import com.hchen.superlyric.utils.LyricDiag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 网易云 Hook 取词：捕获宿主 LrcLoaderManager 装载的歌词模型。
 *
 * 宿主 9.5.70 实测（云盘歌词调查，2026-12）：云盘未匹配曲（MusicInfo.isPrivateCloudNotMatchMusic）
 * 走私有云盘接口 `cloud/lyric/get`，返回上传文件提取的嵌入歌词；而 `song/lyric/v1` 对这类曲
 * 只回「暂无歌词」占位。API 来源查不到云盘歌词，因此云盘曲目必须等 Hook 捕获宿主已装载的模型。
 *
 * 策略：
 * - 已知云盘曲：坚持等 Hook 捕获（编排器超时兜底转网络源）。
 * - 已知在线曲：装载分派信号一到立即放行给网络源，不拖慢既有路径；
 *   其后到达的捕获仍可按迟到成功抢占（内容与 API 等价，含逐字/翻译/罗马音）。
 * - 未知曲目：短暂等待分派信号（宿主歌词界面活跃时 50~150ms 内到达），
 *   超时说明宿主本轮不装载歌词，放行给网络源。
 */
class NeteaseHookSource : InstallableLyricSource {

    override val sourceName: String = "NeteaseHook"

    /** 宿主歌词界面未打开时宿主不装载歌词；等这么久仍无信号就放行网络源。
     *  覆盖 LruCache/磁盘缓存命中（即时）与在线曲装载分派信号（约 50~150ms）的到达窗口 */
    private val unknownGraceMs = 600L

    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "SuperLyric-NeteaseHook").apply { isDaemon = true }
        }

    private val requests = SourceRequestGate()
    private val docStash = KeyedStash<ParsedStash>()

    /** 进程级事实：musicId 是否云盘未匹配曲；来自装载分派信号 */
    private val cloudSongs: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** 进程级事实：musicId 确定走 song/lyric/v1 的在线曲 */
    private val onlineSongs: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    private val abortLock = Any()

    @Volatile
    private var pendingAbort: ScheduledFuture<*>? = null

    private data class ParsedStash(val doc: LyricDoc)

    private val listener = object : NeteaseLyricAnchors.Listener {
        override fun onLyricCapture(capture: NeteaseLyricAnchors.LyricCapture) {
            this@NeteaseHookSource.onLyricCapture(capture)
        }

        override fun onLoadSignal(signal: NeteaseLyricAnchors.LoadSignal) {
            this@NeteaseHookSource.onLoadSignal(signal.musicId, signal.privateCloudNotMatched)
        }
    }

    override fun install() {
        // Tinker 陷阱必须最早同步安装：网易云全量执行副本在 DelegateLastClassLoader 里，
        // 其创建发生在 Application attachBaseContext 阶段，onApplicationCreated 时已错过。
        // 框架类钩子在 onPackageReady（最早注入点）挂上即可捕获创建瞬间
        NeteaseLyricAnchors.installTinkerLoaderTrap()
        // impl 位于基础 APK（未被 Tinker 覆盖），ctor 捕获必须赶在宿主 DI 创建单例之前：
        // onPackageReady 是进程内最早的注入点，用基础类加载器立即安装 invoker 钩子
        executor.execute {
            NeteaseLyricAnchors.installApiInvokerEarly(ModuleData.getClassLoader())
        }
        // 真实业务类（歌词漏斗）由壳/Tinker 的独立 ClassLoader 加载，等 Application
    }

    override fun onApplicationCreated(context: Context) {
        executor.execute { install(context.classLoader, 0) }
    }

    private fun install(loader: ClassLoader, attempt: Int) {
        if (NeteaseLyricAnchors.install(loader, listener)) return
        if (attempt + 1 < MAX_INSTALL_ATTEMPTS) {
            executor.schedule({ install(loader, attempt + 1) }, INSTALL_RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
        } else {
            XposedLog.logW(sourceName, "Netease lyric anchors unavailable; lyric capture disabled")
        }
    }

    override fun start(identity: TrackIdentity, session: LyricSource.Session) {
        requests.open(identity, session)
        cancelPendingAbort()

        val songId = songIdOf(identity)
        for (key in stashKeys(identity, songId)) {
            docStash.takeIf(key)?.let { stashed ->
                XposedLog.logD(sourceName, "Replaying stashed lyric for id=${identity.stableId}")
                session.deliver(LyricOutcome.Success(stashed.doc.withMetadata(identity)))
                return
            }
        }

        if (songId == null) {
            // 没有平台 ID 就无法把宿主模型对到当前曲目，直接交给网络源
            session.deliver(LyricOutcome.TransientFailure(null))
            return
        }

        when {
            cloudSongs.contains(songId) -> Unit // 云盘曲：等 Hook 捕获，编排器超时兜底

            onlineSongs.contains(songId) -> {
                XposedLog.logD(sourceName, "Known online track id=$songId; deferring to API source")
                session.deliver(LyricOutcome.TransientFailure(null))
            }

            else -> scheduleUnknownAbort(identity)
        }
    }

    /** 未知曲目：短时间内既无装载信号也无捕获，说明宿主本轮不装载歌词 */
    private fun scheduleUnknownAbort(identity: TrackIdentity) {
        synchronized(abortLock) {
            pendingAbort = executor.schedule({
                val active = requests.current() ?: return@schedule
                if (active.identity != identity) return@schedule
                XposedLog.logD(
                    sourceName,
                    "No host lyric load observed for id=${identity.stableId}; deferring to API source",
                )
                active.session.deliver(LyricOutcome.TransientFailure(null))
            }, unknownGraceMs, TimeUnit.MILLISECONDS)
        }
    }

    override fun cancel() {
        requests.invalidate()
        cancelPendingAbort()
        docStash.clear()
    }

    private fun onLoadSignal(musicId: Long, privateCloudNotMatched: Boolean) {
        if (privateCloudNotMatched) {
            cloudSongs.add(musicId)
            XposedLog.logD(sourceName, "Track id=$musicId is private-cloud unmatched; holding for hook capture")
            return
        }

        onlineSongs.add(musicId)
        // 在线曲：立即放行当前会话，避免整窗等待
        val active = requests.current() ?: return
        val songId = songIdOf(active.identity) ?: return
        if (songId != musicId) return
        cancelPendingAbort()
        XposedLog.logD(sourceName, "Known online track id=$musicId; releasing session to API source")
        active.session.deliver(LyricOutcome.TransientFailure(null))
    }

    /** 宿主装载漏斗回调发生在宿主线程上，解析与投递统一挪到本来源的后台线程 */
    private fun onLyricCapture(capture: NeteaseLyricAnchors.LyricCapture) {
        executor.execute { handleCapture(capture) }
    }

    private fun handleCapture(capture: NeteaseLyricAnchors.LyricCapture) {
        val active = requests.current()
        val identity = active?.identity
        val matched = songIdOf(identity) == capture.musicId

        val doc = parseCapture(capture, identity)
        if (doc == null) {
            // 捕获体解析不出行不投否定结论：宿主模型的清洗问题不代表平台没有歌词
            XposedLog.logD(
                sourceName,
                "Capture for id=${capture.musicId} (type=${capture.type}) yielded no lines; dropping",
            )
            return
        }

        docStash.put(stashKeys(identity, capture.musicId), ParsedStash(doc))

        if (active != null && matched) {
            cancelPendingAbort()
            XposedLog.logD(
                sourceName,
                "Captured host lyric for id=${capture.musicId}, lines=${doc.lines.size}",
            )
            active.session.deliver(LyricOutcome.Success(doc.withMetadata(identity)))
        }
    }

    /** 主文本候选链：逐字 yrc → 云盘 karaoke → 普通 lrc；翻译/罗马音 sidecar 跟随对应通道 */
    private fun parseCapture(
        capture: NeteaseLyricAnchors.LyricCapture,
        identity: TrackIdentity?,
    ): LyricDoc? {
        val candidates = listOf(
            Triple(capture.yrc, capture.yrcTranslate, capture.yrcRome),
            Triple(capture.karaokeLyric, null, null),
            Triple(capture.lrc, capture.lrcTranslate, capture.lrcRome),
        )
        for ((main, translation, phonetic) in candidates) {
            if (main.isNullOrBlank()) continue
            val doc = LyricDiag.parse(
                sourceName,
                LyricRequest(
                    format = LyricFormat.GENERAL,
                    text = main,
                    translationText = translation?.takeIf { it.isNotBlank() },
                    phoneticText = phonetic?.takeIf { it.isNotBlank() },
                    title = identity?.title.orEmpty(),
                    artist = identity?.artist.orEmpty(),
                    durationMs = identity?.durationMs ?: 0L,
                    lyricId = identity?.stableId,
                ),
            ) ?: continue
            if (doc.lines.isEmpty()) continue
            return doc.withMetadata(identity)
        }
        return null
    }

    private fun cancelPendingAbort() {
        synchronized(abortLock) {
            pendingAbort?.cancel(false)
            pendingAbort = null
        }
    }

    private fun songIdOf(identity: TrackIdentity?): Long? =
        identity?.let { CatalogIds.lyricId(it, LyricCatalog.NETEASE, CatalogIds::neteaseSongId) }

    /** 暂存键：会话稳定标识与平台 ID 双键，两者任一命中即可复放 */
    private fun stashKeys(identity: TrackIdentity?, songId: Long?): List<String?> =
        listOfNotNull(
            identity?.stableId,
            songId?.let { "netease:$it" },
        )

    private companion object {
        const val MAX_INSTALL_ATTEMPTS = 5
        const val INSTALL_RETRY_DELAY_MS = 1_000L
    }
}
