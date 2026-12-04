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
package com.hchen.superlyric.provider.netease

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import com.hchen.hooktool.log.XposedLog
import com.hchen.superlyric.kernel.catalog.CatalogIds
import com.hchen.superlyric.kernel.catalog.LyricCatalog
import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.kernel.orchestrate.LyricSource
import com.hchen.superlyric.kernel.outcome.LyricOutcome
import com.hchen.superlyric.kernel.pipeline.LyricFormat
import com.hchen.superlyric.kernel.pipeline.LyricRequest
import com.hchen.superlyric.network.HttpClients
import com.hchen.superlyric.network.readTextBounded
import com.hchen.superlyric.provider.base.FetchSlot
import com.hchen.superlyric.provider.base.HostUserIdSource
import com.hchen.superlyric.publisher.AbsPublisher
import com.hchen.superlyric.utils.LyricCacheStore
import com.hchen.superlyric.utils.LyricDiag
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 网易云音乐官方接口取词来源
 *
 * 四路载荷
 * `/api/song/lyric/v1` 一次返回四份歌词，都是明文（无需解密）：
 * - `yrc`：逐字（YRC，绝对毫秒），优先；`lyric` 为 LRC，兜底
 * - `ytlrc` / `tlyric`：译文
 * - `yromalrc` / `romalrc`：罗马音
 */
class NeteaseApiSource @JvmOverloads constructor(
    /** 宿主登录用户 ID 来源，供纯网络云盘接口使用 */
    private val userIdSource: HostUserIdSource? = null,
) : LyricSource {

    override val sourceName: String = "NeteaseApi"

    private val requests = FetchSlot()

    @Volatile
    private var cachedCookie: String? = null

    @Volatile
    private var cookieLoaded = false

    override fun start(identity: TrackIdentity, session: LyricSource.Session) {
        requests.launch(sourceName, session) { resolve(identity) }
    }

    override fun cancel() {
        requests.invalidate()
    }

    private fun resolve(identity: TrackIdentity): LyricOutcome {
        // 检索落空不等于平台确定没有歌词：同名版本、修饰后缀或被改写的字段都会导致
        // 检索失败。判成 NoLyrics 会给有歌词的曲目下发纯音乐占位
        val songId = songIdOf(identity) ?: searchSongId(identity)
        ?: return LyricOutcome.TransientFailure(null)

        val payload = fetchLyricPayload(songId)
            ?: return LyricOutcome.TransientFailure(null)

        // 平台明确标记无歌词
        if (payload.optBoolean("nolyric", false)) {
            return LyricOutcome.NoLyrics("netease: platform reports nolyric")
        }

        // `ifBlank` 而不是 `ifEmpty`：接口在无逐字歌词时会返回空白的 yrc，
        // `ifEmpty` 只认空串，"yrc 空白 + lrc 有效"的组合会丢掉有效的 lrc 并误判无歌词
        val main = lyricText(payload, "yrc").ifBlank { lyricText(payload, "lrc") }

        // 仅云盘未匹配占位曲补词：主通道为空的普通曲目不在云盘范围，交下方 TransientFailure。
        // 不再对每首空主歌词曲多发一次云盘请求（云盘未匹配曲在 v1 必带 uncollected 标记）。
        if (isCloudPlaceholder(payload, main)) {
            // 云盘未匹配曲：走纯网络 /api/cloud/lyric/get，取到后做双语预拆
            // （非中文=主、中文=翻译），再合成带 tlyric 的缓存复用翻译通道。
            val rawCloud = fetchCloudNetwork(songId)?.takeIf { it.isNotBlank() }
            if (!rawCloud.isNullOrBlank()) {
                val split = splitCloudBilingual(rawCloud)
                XposedLog.logI(
                    sourceName,
                    "Cloud-disk lyric via network for id=$songId, bilingual=${split.translation != null}"
                )
                val cached = JSONObject().apply {
                    put("code", 200)
                    put("lrc", JSONObject().put("lyric", split.main))
                    split.translation?.takeIf { it.isNotBlank() }
                        ?.let { put("tlyric", JSONObject().put("lyric", it)) }
                }
                cache(songId, cached)
                return finishWithDoc(songId, identity, split.main, split.translation, null)
            }
        }

        if (main.isBlank()) {
            // 不构成确定结论。平台对确实没有歌词的曲目会带 `nolyric` 标记，该情形已在上方返回；
            // 走到这里只说明两个端点的歌词通道都空，可能是空壳响应（参数、区域或鉴权导致
            // 本模块没取到），而不是平台就该曲目表态。判成 NoLyrics 会把有歌词的曲目
            // 标记为无歌词；此处按可重试失败处理
            XposedLog.logW(sourceName, "No lyric channel in the primary or legacy response; treating as retryable")
            return LyricOutcome.TransientFailure(null)
        }

        val translation = lyricText(payload, "ytlrc").ifBlank { lyricText(payload, "tlyric") }
        val phonetic = lyricText(payload, "yromalrc").ifBlank { lyricText(payload, "romalrc") }
        return finishWithDoc(songId, identity, main, translation, phonetic)
    }

    /** 云盘未匹配曲占位判定：uncollected 标记或整段只有「暂无歌词」占位文本 */
    internal fun isCloudPlaceholder(payload: JSONObject, main: String): Boolean =
        payload.optBoolean("uncollected", false) || main.contains("暂无歌词")

    /**
     * 云盘双语 lrc 预拆：同一时间戳恰两行、且一行含中文、另一行不含中文时，
     * 拆成 非中文=主歌词、中文=翻译（与行序无关）；其余行原样归主歌词。
     * 没有可拆的配对时 translation 为 null，主歌词保持原样。
     */
    internal fun splitCloudBilingual(lrc: String): CloudBilingualSplit {
        val head = Regex("""^\[(\d+):(\d+)(?:[.:](\d+))?](.*)$""")
        val cjk = Regex("[\\u4e00-\\u9fff]")
        val rows = ArrayList<Row>()
        val order = ArrayList<Any>()
        for (line in lrc.split('\n')) {
            val text = line.trim()
            if (text.isEmpty()) continue
            val match = head.matchEntire(text)
            if (match == null) {
                order += text
                continue
            }
            val frac = match.groupValues[3]
            val startMs = match.groupValues[1].toLong() * 60_000L +
                match.groupValues[2].toLong() * 1_000L +
                if (frac.isEmpty()) 0L else frac.padEnd(3, '0').take(3).toLong()
            val row = Row(text, startMs, match.groupValues[4])
            rows += row
            order += row
        }
        if (rows.size < 2) return CloudBilingualSplit(lrc, null)

        val byStart = rows.groupBy { it.startMs }
        val mainLines = ArrayList<String>()
        val tranLines = ArrayList<String>()
        val handled = HashSet<Long>()
        var paired = false
        for (item in order) {
            if (item is String) {
                mainLines += item
                continue
            }
            val row = item as Row
            if (!handled.add(row.startMs)) continue
            val group = byStart.getValue(row.startMs)
            if (group.size == 2 && group[0].body.isNotBlank() && group[1].body.isNotBlank() &&
                cjk.containsMatchIn(group[0].body) != cjk.containsMatchIn(group[1].body)
            ) {
                val cn = if (cjk.containsMatchIn(group[0].body)) group[0] else group[1]
                val nonCn = if (cn === group[0]) group[1] else group[0]
                mainLines += nonCn.raw
                tranLines += cn.raw
                paired = true
            } else {
                for (r in group) mainLines += r.raw
            }
        }
        return if (!paired) {
            CloudBilingualSplit(lrc, null)
        } else {
            CloudBilingualSplit(
                mainLines.joinToString("\n"),
                tranLines.joinToString("\n").ifBlank { null },
            )
        }
    }

    private class Row(val raw: String, val startMs: Long, val body: String)

    internal data class CloudBilingualSplit(val main: String, val translation: String?)

    private fun finishWithDoc(
        songId: Long,
        identity: TrackIdentity,
        main: String,
        translation: String?,
        phonetic: String?,
    ): LyricOutcome {
        val doc = LyricDiag.parse(
            sourceName,
            LyricRequest(
                format = LyricFormat.GENERAL,
                text = main,
                translationText = translation?.ifEmpty { null },
                phoneticText = phonetic?.ifEmpty { null },
                title = identity.title,
                artist = identity.artist,
                durationMs = identity.durationMs,
                lyricId = identity.stableId,
            )
        ) ?: return LyricOutcome.TransientFailure(null)
        // 歌词体非空而没有解析出行，说明本次没有读出来，不是平台没有歌词。
        // 判成 NoLyrics 会下发纯音乐占位，把有歌词的曲目钉死

        XposedLog.logI(
            sourceName,
            "Fetched lyric for id=$songId, lines=${doc.lines.size}, " +
                    "wordTimed=${doc.lines.any { it.hasWords }}, " +
                    "translation=${doc.lines.any { it.hasTranslation }}, " +
                    "phonetic=${doc.lines.any { it.hasPhonetic }}"
        )
        return LyricOutcome.Success(doc)
    }

    private fun fetchLyricPayload(songId: Long): JSONObject? {
        readCached(songId)?.let { return it }

        // 首选 EAPI 端点：字段最全（含 yrc / yromalrc）
        //
        // lv/tv/rv/yv/ytv/yrv 取 0 表示请求该路载荷，不是关闭：0、1、-1 三种取值
        // 的响应逐字节相同，而 0 确实能拿到 yrc / ytlrc / yromalrc 三路逐字载荷，
        // 因此这几个参数保持为 0。某首曲目没有 yrc 是该曲目本身没有逐字歌词，与参数无关。
        val primary = post(
            url = URL_V1,
            body = "id=$songId&cp=false&tv=0&lv=0&rv=0&kv=0&yv=0&ytv=0&yrv=0",
        )
        primary?.let {
            LyricDiag.dumpNeteaseChannels("NeteaseApi/V1", URL_V1, it)
            // nolyric 必须原样回给 resolve 才能形成 NoLyrics；翻译通道单独存在不算
            // 有歌词，缓存它会让该 id 在淘汰前每次都命中并失败。
            if (it.optBoolean("nolyric", false)) return it
            if (hasMainLyricChannel(it)) return cache(songId, it)
        }

        // 退回 legacy 端点
        val legacy = get("$URL_LEGACY?id=$songId&lv=1&kv=1&tv=-1&rv=1")
        legacy?.let {
            LyricDiag.dumpNeteaseChannels("NeteaseApi/Legacy", URL_LEGACY, it)
            if (it.optBoolean("nolyric", false)) return it
            if (hasMainLyricChannel(it)) return cache(songId, it)
        }
        return legacy ?: primary
    }

    /**
     * 读磁盘缓存
     *
     * 只有真正带了歌词通道的响应才会被写盘（见 [cache]），因此命中后仍需复核：
     * 缓存文件损坏或写入的只是空壳时，删掉该条目并回落网络。缓存不可用不构成
     * 平台没有歌词的结论：后者是终态，会把纯音乐占位钉死。
     */
    private fun readCached(songId: Long): JSONObject? {
        val key = songId.toString()
        val bytes = LyricCacheStore.getBytes(null, LyricCacheStore.PROVIDER_NETEASE, key) ?: return null

        val payload = runCatching { JSONObject(String(bytes, StandardCharsets.UTF_8)) }.getOrNull()
        if (payload != null && hasMainLyricChannel(payload)) {
            XposedLog.logD(sourceName, "Lyric disk cache hit for id=$key")
            LyricDiag.dumpNeteaseChannels("NeteaseApi/Disk", key, payload)
            return payload
        }

        XposedLog.logW(sourceName, "Discarding unusable cached payload for id=$key")
        LyricCacheStore.delete(null, LyricCacheStore.PROVIDER_NETEASE, key)
        return null
    }

    /** 写盘并原样返回，便于在取词路径上内联调用 */
    private fun cache(songId: Long, payload: JSONObject): JSONObject {
        LyricCacheStore.putAsync(null, LyricCacheStore.PROVIDER_NETEASE, songId.toString(), payload.toString())
        return payload
    }

    /**
     * 判断响应里是否真的带了任何一路歌词
     *
     * V1 端点若版本参数全为 0，服务端会返回结构完整但内容全空的 JSON。
     * 判据必须是 `isNotBlank` 而非 `isNotEmpty`：接口在无逐字歌词时会返回空白的
     * yrc，用 `isNotEmpty` 会把空白算作带歌词，于是不再回退 legacy 端点，
     * 最终把有歌词的曲目判成无歌词
     */
    private fun hasMainLyricChannel(payload: JSONObject): Boolean =
        lyricText(payload, "yrc").isNotBlank() || lyricText(payload, "lrc").isNotBlank()

    /** 按标题与歌手检索 songId；未命中或读取失败时返回 null，均按可重试失败处理 */
    private fun searchSongId(identity: TrackIdentity): Long? {
        if (identity.title.isBlank()) return null

        val keyword = if (identity.artist.isBlank()) identity.title else "${identity.title} ${identity.artist}"
        val json = get("$URL_SEARCH?s=${URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())}&type=1&limit=5")
            ?: run {
                XposedLog.logD(sourceName, "Search request failed for \"$keyword\"")
                return null
            }

        val songs = json.optJSONObject("result")?.optJSONArray("songs") ?: run {
            XposedLog.logW(sourceName, "Search response has no result.songs for \"$keyword\"")
            return null
        }
        if (songs.length() == 0) {
            XposedLog.logD(sourceName, "No NetEase search candidate for \"$keyword\"")
            return null
        }

        // 网易云接口不返回时长，无法做时长校验；只接受歌名完全一致的候选，
        // 且必须同时比对歌手，避免同名不同曲配上他人的歌词。
        // 目标歌手未知时 artistCompatible 恒真，不会因此收窄
        val normalizedTitle = identity.title.trim()
        for (index in 0 until songs.length()) {
            val song = songs.optJSONObject(index) ?: continue
            if (song.optString("name", "").trim() != normalizedTitle) continue
            if (!TrackIdentity.artistCompatible(identity.artist, songArtists(song))) continue

            val id = song.optLong("id", 0L)
            if (id > 0L) return id
        }
        XposedLog.logD(sourceName, "No credible NetEase candidate for \"$keyword\"")
        return null
    }

    /** 候选的歌手名；接口未给出 artists 数组时返回空串（此时不做歌手约束） */
    private fun songArtists(song: JSONObject): String {
        val artists = song.optJSONArray("artists") ?: return ""
        val names = ArrayList<String>(artists.length())
        for (index in 0 until artists.length()) {
            artists.optJSONObject(index)?.optString("name", "")
                ?.takeIf { it.isNotBlank() }?.let { names += it }
        }
        return names.joinToString("/")
    }

    private fun songIdOf(identity: TrackIdentity): Long? =
        CatalogIds.lyricId(identity, LyricCatalog.NETEASE, CatalogIds::neteaseSongId)

    private fun lyricText(payload: JSONObject, key: String): String =
        payload.optJSONObject(key)?.optString("lyric", "").orEmpty()

    private fun post(url: String, body: String): JSONObject? = try {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(FORM_MEDIA_TYPE))
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com")
            .apply { hostCookie()?.let { header("Cookie", it) } }
            .build()

        val call = HttpClients.standard.newCall(request)
        requests.withCall(call) { call.execute() }.use { response ->
            if (!response.isSuccessful) {
                XposedLog.logD(sourceName, "HTTP ${response.code} from ${request.url.host}")
                null
            } else {
                response.body.readTextBounded().let(::JSONObject)
            }
        }
    } catch (t: Throwable) {
        XposedLog.logD(sourceName, "POST failed: ${t.message}")
        null
    }

    private fun get(url: String): JSONObject? = try {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com")
            .apply { hostCookie()?.let { header("Cookie", it) } }
            .build()

        val call = HttpClients.standard.newCall(request)
        requests.withCall(call) { call.execute() }.use { response ->
            if (!response.isSuccessful) {
                XposedLog.logD(sourceName, "HTTP ${response.code} from ${request.url.host}")
                null
            } else {
                response.body.readTextBounded().let(::JSONObject)
            }
        }
    } catch (t: Throwable) {
        XposedLog.logD(sourceName, "GET failed: ${t.message}")
        null
    }

    /**
     * 从宿主 WebView 取登录凭证以解锁 VIP 曲目的完整逐字，取不到不影响主流程
     */
    private fun hostCookie(): String? {
        cachedCookie?.let { return it }
        if (cookieLoaded) return null

        // CookieManager 首次初始化可能触发 WebView 副作用，不能在 FetchSlot 池线程直接触碰。
        val read = {
            runCatching {
                CookieManager.getInstance().getCookie("https://music.163.com")
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        val value = if (Looper.myLooper() == Looper.getMainLooper()) {
            read()
        } else {
            val context = AbsPublisher.getAppContext()
            if (context == null) {
                XposedLog.logD(sourceName, "No app context; skipping host cookie")
                return null
            }
            val latch = CountDownLatch(1)
            var result: String? = null
            Handler(Looper.getMainLooper()).post {
                result = read()
                latch.countDown()
            }
            if (!latch.await(1, TimeUnit.SECONDS)) {
                XposedLog.logD(sourceName, "Host cookie lookup timed out; continuing without it")
                return null
            }
            result
        }
        cookieLoaded = true
        cachedCookie = value
        return value
    }

    /** 纯网络云盘取词：GET /api/cloud/lyric/get，依赖宿主 userId。返回行级 lrc，失败返回 null。 */
    private fun fetchCloudNetwork(songId: Long): String? {
        val userId = userIdSource?.userId() ?: 0L
        if (userId <= 0L) {
            cloudDiag("netapi skip id=$songId userId=0")
            return null
        }
        val payload = get("$URL_CLOUD?songId=$songId&userId=$userId&kv=0&lv=0")
        if (payload == null) {
            cloudDiag("netapi error id=$songId request failed")
            return null
        }
        val code = payload.optInt("code", 0)
        val lrc = payload.optString("lrc", "")
        val hasLrc = lrc.isNotBlank()
        cloudDiag("netapi id=$songId code=$code userId=$userId hasLrc=$hasLrc")
        if (code != 200 || !hasLrc) return null
        return lrc
    }

    private fun cloudDiag(message: String) {
        // 跟随项目诊断总开关：发布版默认关闭（LyricDiag.enabled = DEBUG || LOG_D），
        // 避免正式包持续写盘；并限制单文件大小，防止无限增长。
        if (!LyricDiag.enabled) return
        try {
            val context = AbsPublisher.getAppContext() ?: return
            val dir = java.io.File(context.cacheDir, "superlyric/diag")
            if (!dir.isDirectory && !dir.mkdirs()) return
            val file = java.io.File(dir, "netease_cloud.log")
            if (file.length() > MAX_CLOUD_DIAG_BYTES) file.delete()
            file.appendText(System.currentTimeMillis().toString() + " " + message + "\n")
        } catch (_: Throwable) {
            // 诊断不影响主流程
        }
    }

    private companion object {
        const val URL_V1 = "https://interface3.music.163.com/api/song/lyric/v1"
        const val URL_LEGACY = "https://music.163.com/api/song/lyric"
        const val URL_CLOUD = "https://music.163.com/api/cloud/lyric/get"
        const val URL_SEARCH = "https://music.163.com/api/search/get"

        const val MAX_CLOUD_DIAG_BYTES = 256 * 1024

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()

    }
}
