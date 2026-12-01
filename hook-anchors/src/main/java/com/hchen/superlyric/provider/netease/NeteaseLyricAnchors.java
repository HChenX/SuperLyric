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
import androidx.annotation.Nullable;

import com.hchen.dexkitcache.DexkitCache;
import com.hchen.dexkitcache.IDexkit;
import com.hchen.hooktool.core.CoreTool;
import com.hchen.hooktool.hook.AbsHook;
import com.hchen.hooktool.log.XposedLog;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.result.ClassData;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * 网易云 LrcLoaderManager（{@code com.netease.cloudmusic.module.lyric.e}）锚点。
 *
 * <p>宿主 9.5.70 实测（云盘歌词调查，2026-12）：
 * <ul>
 * <li>所有歌词装载（缓存命中、网络、本地 .lrc）都汇聚在一个转换漏斗上：实例方法，
 *     参数 {@code (LyricData, 内部类 e$*)}，返回 {@code LyricInfo}。云盘未匹配曲的
 *     私有云歌词（eapi {@code cloud/lyric/get}）也从这里经过。</li>
 * <li>网络装载前有一个分派点：静态方法 {@code (LyricData, boolean) → LyricData}，
 *     第二参即 {@code MusicInfo.isPrivateCloudNotMatchMusic()}——true 走云盘私有接口，
 *     false 走 song/lyric/v1。同名 synthetic bridge 需排除。</li>
 * </ul>
 *
 * <p>类名与成员名随版本混淆，因此先用字符串锚点（k0 日志「load lyric from local cache.」）
 * 定位类，再按方法签名筛成员。锚点失配只降级为无 Hook，不碰宿主。
 */
public final class NeteaseLyricAnchors {
    private static final String TAG = "NeteaseLyricAnchors";

    private static final String CACHE_KEY = "netease_lrc_loader_manager_class_v2";

    /**
     * 锚点字符串组：宿主里同一套歌词装载代码有三份拷贝（module.lyric.e、
     * live.icreator.lyric.b、vh3.b），「load lyric from local cache.」三处都有，
     * 单锚点会命中直播歌词的拷贝。这三个字符串（LrcLoaderManager 的 r、
     * LruCache 更新日志、k0 日志）只有目标类 module.lyric.e 同时具备，
     * DexKit 多字符串为 AND 关系。
     */
    private static final String[] ANCHORS = {
        "LrcLoaderManager",
        "load lyric from local cache.",
        "update Lru Cache.",
    };

    private static final String LYRIC_DATA = "com.netease.cloudmusic.meta.LyricData";
    private static final String LYRIC_INFO = "com.netease.cloudmusic.meta.LyricInfo";

    private static volatile boolean sInstalled;

    /** 已安装锚点的类加载器（按 toString 去重）：网易云 Tinker 补丁会用独立 ClassLoader 加载执行副本 */
    private static final java.util.Set<String> INSTALLED_LOADERS =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Nullable
    private static volatile Listener sListener;

    private NeteaseLyricAnchors() {
    }

    /** 一次宿主歌词装载携带的原始文本（均允许为 null，由上层校验） */
    public record LyricCapture(
        long musicId,
        @Nullable String yrc,
        @Nullable String karaokeLyric,
        @Nullable String lrc,
        @Nullable String yrcTranslate,
        @Nullable String lrcTranslate,
        @Nullable String yrcRome,
        @Nullable String lrcRome,
        @NonNull String type
    ) {
    }

    /** 网络装载分派信号：musicId + 是否云盘未匹配曲目 */
    public record LoadSignal(long musicId, boolean privateCloudNotMatched) {
    }

    public interface Listener {
        void onLyricCapture(@NonNull LyricCapture capture);

        void onLoadSignal(@NonNull LoadSignal signal);
    }

    /**
     * 定位并挂载两个钩子。幂等；失败只记录日志。
     *
     * @return 转换漏斗是否挂载成功（分派钩子缺失不判定整体失败）
     */
    public static boolean install(@NonNull ClassLoader loader, @NonNull Listener listener) {
        sListener = listener;
        // 按类加载器幂等：网易云 Tinker 补丁类的执行副本在独立 ClassLoader 里，
        // 首次安装（Application 类加载器）后仍需在捕获到补丁副本时重装
        if (!INSTALLED_LOADERS.add(String.valueOf(loader))) return true;
        if (INSTALLED_LOADERS.size() > 1) {
            XposedLog.logI(TAG, "Reinstalling anchors on newly detected classloader: " + loader);
        }
        try {
            Class<?> manager = locateManager(loader);
            if (manager == null) {
                XposedLog.logW(TAG, "DexKit could not locate LrcLoaderManager; lyric capture unavailable");
                return false;
            }

            List<Method> captureTargets = new ArrayList<>();
            List<Method> signalTargets = new ArrayList<>();
            List<Method> deliveryTargets = new ArrayList<>();
            for (Method method : manager.getDeclaredMethods()) {
                if (method.isSynthetic()) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 2 && LYRIC_DATA.equals(params[0].getName())) {
                    if (LYRIC_INFO.equals(method.getReturnType().getName())
                            && !Modifier.isStatic(method.getModifiers())
                            && params[1].getName().startsWith(manager.getName() + "$")) {
                        method.setAccessible(true);
                        captureTargets.add(method);
                    } else if (LYRIC_DATA.equals(method.getReturnType().getName())
                            && Modifier.isStatic(method.getModifiers())
                            && params[1] == boolean.class) {
                        method.setAccessible(true);
                        signalTargets.add(method);
                    }
                } else if (params.length == 2 && LYRIC_INFO.equals(params[0].getName())
                        && params[1] == boolean.class
                        && method.getReturnType() == void.class
                        && !Modifier.isStatic(method.getModifiers())) {
                    // 交付漏斗 o0(LyricInfo, boolean)：j bridge 的唯一目标，所有装载路径
                    // （网络、磁盘缓存、LruCache 命中直达）的必经出口。LruCache 命中会
                    // 绕过 v0/S，只有这里能稳定截获每次交付
                    method.setAccessible(true);
                    deliveryTargets.add(method);
                }
            }
            if (deliveryTargets.isEmpty()) {
                XposedLog.logW(TAG, "No lyric delivery funnel found on " + manager.getName());
                return false;
            }

            CoreTool.hookAll(deliveryTargets.toArray(new Method[0]), new AbsHook() {
                @Override
                public void after() {
                    dispatchDelivery(getArg(0), listener);
                }
            });
            for (Method method : deliveryTargets) {
                XposedLog.logD(TAG, "Hooked lyric delivery funnel: " + method.toGenericString());
            }

            if (!captureTargets.isEmpty()) {
                CoreTool.hookAll(captureTargets.toArray(new Method[0]), new AbsHook() {
                    @Override
                    public void after() {
                        dispatchCapture(getArg(0), listener);
                    }
                });
                for (Method method : captureTargets) {
                    XposedLog.logD(TAG, "Hooked lyric converter funnel: " + method.toGenericString());
                }
            } else {
                XposedLog.logW(TAG, "No lyric converter funnel found; delivery funnel only");
            }

            if (!signalTargets.isEmpty()) {
                CoreTool.hookAll(signalTargets.toArray(new Method[0]), new AbsHook() {
                    @Override
                    public void before() {
                        Object arg1 = getArg(1);
                        dispatchSignal(getArg(0), Boolean.TRUE.equals(arg1), listener);
                    }
                });
                for (Method method : signalTargets) {
                    XposedLog.logD(TAG, "Hooked load dispatch signal: " + method.toGenericString());
                }
            } else {
                // 分派钩子缺失只影响“在线曲目提前放行”优化，捕获钩子仍可工作
                XposedLog.logW(TAG, "No load dispatch signal found; captures still active");
            }

            sInstalled = true;

            installOverlayReloaderHook();
            return true;
        } catch (Throwable t) {
            INSTALLED_LOADERS.remove(String.valueOf(loader));
            XposedLog.logE(TAG, "Failed to install Netease lyric anchors", t);
            return false;
        }
    }

    /** 只观察装载入口的参数，不等待返回：分派点在宿主发请求前就会给出标志 */
    private static void dispatchSignal(@Nullable Object data, boolean privateCloudNotMatched,
                                       @NonNull Listener listener) {
        try {
            long musicId = musicIdOf(data);
            if (musicId == 0L) return;
            listener.onLoadSignal(new LoadSignal(musicId, privateCloudNotMatched));
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to read load signal", t);
        }
    }

    private static void dispatchCapture(@Nullable Object data, @NonNull Listener listener) {
        try {
            if (data == null) return;
            long musicId = musicIdOf(data);
            if (musicId == 0L) return;
            listener.onLyricCapture(new LyricCapture(
                musicId,
                text(data, "getYrc"),
                text(data, "getKaraokeLyric"),
                text(data, "getLrc"),
                text(data, "getYrcTranslateLyric"),
                text(data, "getLrcTranslateLyric"),
                text(data, "getYrcRomeLyric"),
                text(data, "getLrcRomeLyric"),
                typeOf(data)
            ));
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to read lyric capture", t);
        }
    }

    /**
     * 交付漏斗 o0(LyricInfo, boolean)：参数是 LyricInfo，歌词原文在其 rawData
     * （LyricData）里。这是所有装载路径（网络、磁盘缓存、LruCache 命中直达）的
     * 总出口——云盘曲反复播放走缓存命中时只有这里能截获
     */
    private static void dispatchDelivery(@Nullable Object info, @NonNull Listener listener) {
        try {
            if (info == null) return;
            long infoMusicId = musicIdOf(info);
            if (infoMusicId == 0L) return;
            Object rawData = CoreTool.callMethodIfExists(info, "getRawData");
            if (rawData == null) return;
            long rawMusicId = musicIdOf(rawData);
            listener.onLyricCapture(new LyricCapture(
                rawMusicId != 0L ? rawMusicId : infoMusicId,
                text(rawData, "getYrc"),
                text(rawData, "getKaraokeLyric"),
                text(rawData, "getLrc"),
                text(rawData, "getYrcTranslateLyric"),
                text(rawData, "getLrcTranslateLyric"),
                text(rawData, "getYrcRomeLyric"),
                text(rawData, "getLrcRomeLyric"),
                typeOf(rawData)
            ));
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to read lyric delivery", t);
        }
    }

    private static long musicIdOf(@Nullable Object data) {
        if (data == null) return 0L;
        Object value = CoreTool.callMethodIfExists(data, "getMusicId");
        if (value instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }

    @Nullable
    private static String text(@NonNull Object data, @NonNull String getter) {
        Object value = CoreTool.callMethodIfExists(data, getter);
        if (value instanceof String string) {
            return string;
        }
        return null;
    }

    @NonNull
    private static String typeOf(@NonNull Object data) {
        Object value = CoreTool.callMethodIfExists(data, "getLyricInfoType");
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 网易云 Tinker 热补丁感知：执行副本可能由独立 ClassLoader（tinker_classN.apk）
     * 加载，基础类加载器上的同名 Hook 永不命中。捕获网易云自家 View 被添加到
     * 悬浮窗时，按该 View 的真实类加载器重装锚点（按 loader 去重）。
     */
    private static void installOverlayReloaderHook() {
        try {
            final java.util.concurrent.atomic.AtomicInteger count =
                new java.util.concurrent.atomic.AtomicInteger();
            CoreTool.hookMethod("android.view.WindowManagerImpl", "addView",
                android.view.View.class, android.view.ViewGroup.LayoutParams.class,
                new AbsHook() {
                    @Override
                    public void after() {
                        if (count.get() >= 3) return;
                        try {
                            Object view = getArg(0);
                            Object params = getArg(1);
                            if (!(view instanceof android.view.View)
                                    || !(params instanceof android.view.WindowManager.LayoutParams)) {
                                return;
                            }
                            android.view.WindowManager.LayoutParams lp =
                                (android.view.WindowManager.LayoutParams) params;
                            if (lp.type != android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) {
                                return;
                            }
                            android.view.View v = (android.view.View) view;
                            count.incrementAndGet();
                            Listener listener = sListener;
                            if (listener != null
                                    && v.getClass().getName().startsWith("com.netease.cloudmusic.")) {
                                install(v.getClass().getClassLoader(), listener);
                            }
                        } catch (Throwable t) {
                            XposedLog.logW(TAG, "Overlay reloader hook read failed: " + t.getMessage());
                        }
                    }
                });
        } catch (Throwable t) {
            XposedLog.logW(TAG, "Overlay reloader hook install failed: " + t.getMessage());
        }
    }

    @Nullable
    private static Class<?> locateManager(@NonNull ClassLoader loader) {
        // findMember 是双泛型：<T, D> T findMember(key, loader, IDexkit<D>)。
        // 回调返回的 D 是 DexKit 结果类型（ClassData），findMember 会把它落盘缓存并
        // 解析为宿主类加载器里的 java.lang.Class（T）返回——不要再自己反射取类。
        return DexkitCache.findMember(CACHE_KEY, loader, new IDexkit<ClassData>() {
            @Override
            public ClassData dexkit(DexKitBridge bridge) {
                return bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                            .usingEqStrings(ANCHORS)
                        )
                    )
                    .firstOrNull();
            }
        });
    }
}
