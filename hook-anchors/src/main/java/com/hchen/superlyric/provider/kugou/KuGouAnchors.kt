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
package com.hchen.superlyric.provider.kugou

import android.app.Application
import com.hchen.dexkitcache.DexkitCache
import com.hchen.hooktool.core.CoreTool.Companion.callStaticMethod
import com.hchen.hooktool.core.CoreTool.Companion.getField
import com.hchen.hooktool.core.CoreTool.Companion.hook
import com.hchen.hooktool.hook.AbsHook
import com.hchen.hooktool.log.XposedLog
import com.hchen.superlyric.anchors.AnchorBus
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 播放服务在文件和内存两种加载路径汇合后通知歌词结果。 */
object KuGouAnchors {
    private const val TAG = "KuGouAnchors"
    private const val SUCCESS = "com.kugou.android.music.lyrloadsuccess"
    private const val EMPTY = "com.kugou.android.music.lyrloadempty"
    private val bus = AnchorBus<LyricEvent>()
    private var installed = false

    @Volatile
    private var hashGetter: Method? = null

    data class LyricEvent(val hash: String, val krc: String?, val path: String?, val noLyrics: Boolean)

    fun subscribe(listener: (LyricEvent) -> Unit) {
        bus.subscribe(listener)
    }

    fun playingHash(): String? = hashGetter?.callStaticMethod() as? String

    @Synchronized
    fun install() {
        if (installed) return
        val process = Application.getProcessName()
        if (!process.endsWith(":support") && !process.endsWith(".support")) return
        val show = DexkitCache.findMember<Method?, MethodData?>("kugou_show_lyric_v1") { bridge ->
            bridge.findClass { matcher { usingEqStrings(SUCCESS, EMPTY) } }
                .flatMap { it.methods }
                .singleOrNull { method ->
                    method.paramTypeNames.drop(2).take(6) == listOf(
                        "boolean", "boolean", "int", "java.lang.String", "boolean", "java.lang.String",
                    ) && SUCCESS in method.usingStrings && EMPTY in method.usingStrings
                }
        } ?: return XposedLog.logW(TAG, "Lyric callback not found")

        hashGetter = DexkitCache.findMember<Method?, MethodData?>("kugou_playing_hash_v1") { bridge ->
            val candidates = bridge.getMethodData(show)?.invokes?.distinct()?.filter {
                Modifier.isStatic(it.modifiers) && it.paramCount == 0 && it.returnTypeName == "java.lang.String"
            } ?: return@findMember null
            candidates.singleOrNull()?.let { return@findMember it }

            // 概念版回调还读取歌曲哈希，只有播放哈希由加载端读取并传给回调。
            val load = "pushLyric-loadLyric:%s"
            val controller = bridge.findClass { matcher { usingEqStrings(load) } }.singleOrNull()
            val finish = controller?.methods?.singleOrNull { load in it.usingStrings } ?: return@findMember null
            candidates.singleOrNull { it in finish.invokes }
        } ?: return XposedLog.logW(TAG, "Playing hash getter not found")
        val info = show.parameterTypes.first()
        val krc = DexkitCache.findMember<Field?, FieldData?>("kugou_krc_text_v1") { bridge ->
            bridge.getClassData(info)?.fields?.singleOrNull { field ->
                field.typeName == "java.lang.String" && field.writers.any {
                    it.returnTypeName == "java.lang.String" && it.paramTypeNames == listOf(info.name, "byte[]")
                }
            }
        }
        val path = DexkitCache.findMember<Field?, FieldData?>("kugou_lyric_path_v1") { bridge ->
            bridge.getClassData(info)?.fields?.singleOrNull { field ->
                field.typeName == "java.lang.String" && field.writers.any { writer ->
                    writer.paramTypeNames == listOf("java.io.File") && writer.invokes.any {
                        it.className == "java.io.File" && it.name == "getAbsolutePath"
                    }
                } && field.readers.none { it.className == info.name && it.name == "toString" }
            }
        }
        if (krc == null && path == null) return XposedLog.logW(TAG, "Lyric payload fields not found")
        val error = info.declaredFields.singleOrNull { it.type == Boolean::class.javaPrimitiveType }
            ?: return XposedLog.logW(TAG, "Lyric error flag not found")
        show.hook(object : AbsHook() {
            override fun before() {
                if (getArg(6) == true) return
                val hash = getArg(7) as? String ?: return
                val result = getArg(0)
                if (result == null || error.getField(result) == true) {
                    if (getArg(2) == true && getArg(3) != true) bus.emit(LyricEvent(hash, null, null, true))
                    return
                }
                val text = krc?.getField(result) as? String
                val file = path?.getField(result) as? String
                bus.emit(LyricEvent(hash, text, file, false))
            }
        })
        installed = true
        XposedLog.logI(TAG, "Hooked $show, hash=$hashGetter, krc=$krc, path=$path")
    }
}
