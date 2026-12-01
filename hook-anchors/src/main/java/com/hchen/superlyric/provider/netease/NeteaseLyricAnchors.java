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

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网易云歌词锚点（宿主 9.5.70 实测结论）：
 *
 * <ul>
 * <li><b>Tinker 全量副本</b>：宿主 tinker_classN.apk 是全量类拷贝（24 dex），所有类
 *     的执行副本都在进程内的 DelegateLastClassLoader 里——基础 PathClassLoader 上的
 *     同名 Hook 永不命中。通过 DelegateLastClassLoader 构造器陷阱捕获 Tinker loader，
 *     在其上安装全套钩子；未被补丁覆盖的类则由基础 loader 钩子覆盖（delegate 语义）。</li>
 * <li><b>交付漏斗</b>：module.lyric.e 的 o0(LyricInfo, boolean)（j bridge 目标）是所有
 *     装载路径（网络 / 磁盘缓存 / LruCache 命中直达）的唯一出口，云盘曲缓存命中只有
 *     这里能截获；v0(LyricData, e$d) 与 S(LyricData, boolean) 作为辅助捕获与云盘判定。</li>
 * <li><b>主动取词</b>：云盘未匹配曲的有效歌词只在私有接口 cloud/lyric/get
 *     （song/lyric/v1 仅回「暂无歌词」占位）。经宿主 DI 注册表（bd.a.b(m8.c.class)）
 *     取活的 NeteaseMusicApiImpl 实例后反射调 F0 主动请求。</li>
 * </ul>
 */
public final class NeteaseLyricAnchors {
    private static final String TAG = "NeteaseLyricAnchors";

    private static final String CACHE_KEY = "netease_lrc_loader_manager_class_v2";

    /**
     * 锚点字符串组：宿主里同一套歌词装载代码有三份拷贝（module.lyric.e、
     * live.icreator.lyric.b、vh3.b），单锚点会命中直播歌词的拷贝。这三个字符串
     * 只有目标类 module.lyric.e 同时具备，DexKit 多字符串为 AND 关系。
     */
    private static final String[] ANCHORS = {
        "LrcLoaderManager",
        "load lyric from local cache.",
        "update Lru Cache.",
    };

    private static final String LYRIC_DATA = "com.netease.cloudmusic.meta.LyricData";
    private static final String LYRIC_INFO = "com.netease.cloudmusic.meta.LyricInfo";
    private static final String API_IMPL_CLASS = "com.netease.cloudmusic.api.impl.NeteaseMusicApiImpl";
    private static final String DI_REGISTRY_CLASS = "bd.a";
    private static final String CLOUD_INTERFACE = "m8.c";

    /** 已安装漏斗钩子的类加载器（按 toString 去重；Tinker 副本独立计） */
    private static final Set<String> FUNNEL_LOADERS = ConcurrentHashMap.newKeySet();

    /** 已安装 invoker 钩子的类加载器（与漏斗钩子独立幂等） */
    private static final Set<String> INVOKER_LOADERS = ConcurrentHashMap.newKeySet();

    /** addView 重装钩子只装一次 */
    private static volatile boolean sOverlayHookInstalled;

    @Nullable
    private static volatile Listener sListener;

    /** 宿主 NeteaseMusicApiImpl 活实例（DI 注册表或 F0 钩子捕获），用于主动请求 */
    @Nullable
    private static volatile Object sApiInstance;

    /** 宿主登录用户 ID：F0 参数或 Profile.getUserId 捕获 */
    private static volatile long sUserId;

    /** 最近一次安装所用宿主类加载器；宿主类反射必须用它 */
    @Nullable
    private static volatile ClassLoader sHostLoader;

    /** 宿主 Tinker 补丁类加载器（全量执行副本所在），由 DelegateLastClassLoader 陷阱捕获 */
    @Nullable
    private static volatile ClassLoader sTinkerLoader;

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
     * 进程最早阶段调用：安装 Tinker 类加载器陷阱（框架类钩子，注入即可生效）。
     * DelegateLastClassLoader 创建于 Application attachBaseContext 阶段，
     * onApplicationCreated 时已错过，必须在这里布点。
     */
    public static void installTinkerLoaderTrap() {
        try {
            for (Constructor<?> ctor : dalvik.system.DelegateLastClassLoader.class.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                CoreTool.hookAll(new Constructor<?>[]{ctor}, new AbsHook() {
                    @Override
                    public void after() {
                        handleClassLoaderCreated(getThisObject());
                    }
                });
            }
        } catch (Throwable t) {
            XposedLog.logW(TAG, "Tinker loader trap install failed: " + t.getMessage());
        }
    }

    /** onPackageReady 最早阶段：impl 在基础 APK（未被补丁覆盖），ctor 捕获须赶在宿主 DI 创建之前 */
    public static void installApiInvokerEarly(@NonNull ClassLoader baseLoader) {
        installApiInvoker(baseLoader);
    }

    /** 安装漏斗 + invoker 钩子（按类加载器幂等；Tinker 重装走这里） */
    public static boolean install(@NonNull ClassLoader loader, @NonNull Listener listener) {
        sListener = listener;
        sHostLoader = loader;
        if (!FUNNEL_LOADERS.add(String.valueOf(loader))) {
            installOverlayReloaderHook();
            return true;
        }
        if (FUNNEL_LOADERS.size() > 1) {
            XposedLog.logI(TAG, "Installing anchors on newly detected classloader: " + loader);
        }
        try {
            installFunnel(loader);
            installOverlayReloaderHook();
            installApiInvoker(loader);
            return true;
        } catch (Throwable t) {
            FUNNEL_LOADERS.remove(String.valueOf(loader));
            INVOKER_LOADERS.remove(String.valueOf(loader));
            XposedLog.logE(TAG, "Failed to install Netease lyric anchors on " + loader, t);
            return false;
        }
    }

    /** 在指定类加载器上安装交付/捕获/分派钩子 */
    private static void installFunnel(@NonNull ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = locateManager(loader);
        if (manager == null) {
            XposedLog.logW(TAG, "DexKit could not locate LrcLoaderManager; lyric capture unavailable");
            return;
        }

        List<Method> deliveryTargets = new ArrayList<>();
        List<Method> captureTargets = new ArrayList<>();
        List<Method> signalTargets = new ArrayList<>();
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
                //（网络、磁盘缓存、LruCache 命中直达）的必经出口
                method.setAccessible(true);
                deliveryTargets.add(method);
            }
        }
        if (deliveryTargets.isEmpty()) {
            XposedLog.logW(TAG, "No lyric delivery funnel found on " + manager.getName());
            return;
        }

        CoreTool.hookAll(deliveryTargets.toArray(new Method[0]), new AbsHook() {
            @Override
            public void after() {
                dispatchDelivery(getArg(0), sListener);
            }
        });
        for (Method method : deliveryTargets) {
            XposedLog.logD(TAG, "Hooked lyric delivery funnel: " + method.toGenericString());
        }

        if (!captureTargets.isEmpty()) {
            CoreTool.hookAll(captureTargets.toArray(new Method[0]), new AbsHook() {
                @Override
                public void after() {
                    dispatchCapture(getArg(0), sListener);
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
                    dispatchSignal(getArg(0), Boolean.TRUE.equals(arg1), sListener);
                }
            });
            for (Method method : signalTargets) {
                XposedLog.logD(TAG, "Hooked load dispatch signal: " + method.toGenericString());
            }
        } else {
            // 分派钩子缺失只影响"在线曲目提前放行"优化，捕获钩子仍可工作
            XposedLog.logW(TAG, "No load dispatch signal found; captures still active");
        }
    }

    private static void dispatchSignal(@Nullable Object data, boolean privateCloudNotMatched,
                                       @Nullable Listener listener) {
        try {
            long musicId = musicIdOf(data);
            if (musicId == 0L || listener == null) return;
            listener.onLoadSignal(new LoadSignal(musicId, privateCloudNotMatched));
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to read load signal", t);
        }
    }

    private static void dispatchCapture(@Nullable Object data, @Nullable Listener listener) {
        try {
            if (data == null || listener == null) return;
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
     * （LyricData）里。所有装载路径（网络、磁盘缓存、LruCache 命中直达）的总出口。
     */
    private static void dispatchDelivery(@Nullable Object info, @Nullable Listener listener) {
        try {
            if (info == null || listener == null) return;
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
     * Tinker 感知兜底：宿主自家 View 被加为悬浮窗时，按其真实类加载器补装锚点。
     * 主要触发路径是 DelegateLastClassLoader 陷阱；这里覆盖陷阱错过的场景。
     */
    private static void installOverlayReloaderHook() {
        if (sOverlayHookInstalled) return;
        sOverlayHookInstalled = true;
        try {
            CoreTool.hookMethod("android.view.WindowManagerImpl", "addView",
                android.view.View.class, android.view.ViewGroup.LayoutParams.class,
                new AbsHook() {
                    @Override
                    public void after() {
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
                            Listener listener = sListener;
                            if (listener != null
                                    && v.getClass().getName().startsWith("com.netease.cloudmusic.")) {
                                install(v.getClass().getClassLoader(), listener);
                            }
                        } catch (Throwable t) {
                            XposedLog.logW(TAG, "Overlay reloader failed: " + t.getMessage());
                        }
                    }
                });
        } catch (Throwable t) {
            XposedLog.logW(TAG, "Overlay reloader hook install failed: " + t.getMessage());
        }
    }

    private static void handleClassLoaderCreated(@Nullable Object loader) {
        try {
            if (!(loader instanceof ClassLoader cl)) return;
            String tag = String.valueOf(cl);
            if (!tag.contains("tinker")) return;
            if (cl == sTinkerLoader) return;
            sTinkerLoader = cl;
            XposedLog.logI(TAG, "Tinker classloader captured: " + tag);
            Listener listener = sListener;
            if (listener != null && FUNNEL_LOADERS.add(tag)) {
                installFunnel(cl);
                installApiInvoker(cl);
            }
        } catch (Throwable t) {
            XposedLog.logW(TAG, "Tinker trap handling failed: " + t.getMessage());
        }
    }

    /**
     * 宿主 API 调用器捕获：NeteaseMusicApiImpl 单例与登录 userId。
     *
     * <p>impl 实测位于基础 APK（未被补丁覆盖），ctor 钩子须在宿主 DI 创建单例之前
     * 安装（installApiInvokerEarly 在 onPackageReady 调用）；Tinker loader 上也会
     * 装一份，覆盖 impl 被补丁覆盖的情况。F0 是宿主云盘歌词请求唯一入口，
     * 每次云盘装载都会给出 userId；Profile.getUserId 作为兜底（拿到即自卸载）。
     */
    private static void installApiInvoker(@NonNull ClassLoader loader) {
        if (!INVOKER_LOADERS.add(String.valueOf(loader))) return;
        try {
            Class<?> impl = CoreTool.findClassIfExists(API_IMPL_CLASS, loader);
            if (impl == null) {
                XposedLog.logW(TAG, "NeteaseMusicApiImpl not found; active cloud fetch unavailable");
                return;
            }
            for (Constructor<?> ctor : impl.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                CoreTool.hookAll(new Constructor<?>[]{ctor}, new AbsHook() {
                    @Override
                    public void after() {
                        sApiInstance = getThisObject();
                    }
                });
            }
            boolean f0Hooked = false;
            for (Method method : impl.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                // 云盘歌词请求方法按签名定位（9.5.70=F0，9.6.35=I0，混淆名随版本变，
                // 签名 (LyricData, long)→LyricData 的实例方法实测唯一；URL 模板
                // cloud/lyric/get?songId=%d&userId=%d&kv=0&lv=0 为协议字符串不混淆）
                if (params.length == 2 && LYRIC_DATA.equals(params[0].getName())
                        && params[1] == long.class
                        && LYRIC_DATA.equals(method.getReturnType().getName())
                        && !Modifier.isStatic(method.getModifiers())) {
                    method.setAccessible(true);
                    CoreTool.hookAll(new Method[]{method}, new AbsHook() {
                        @Override
                        public void after() {
                            sApiInstance = getThisObject();
                            Object uid = getArg(1);
                            if (uid instanceof Number && ((Number) uid).longValue() > 0) {
                                sUserId = ((Number) uid).longValue();
                            }
                        }
                    });
                    f0Hooked = true;
                    XposedLog.logI(TAG, "Cloud fetch method hooked by signature: " + method.getName());
                    break;
                }
            }
            captureUserIdFromProfile(loader);
            XposedLog.logI(TAG, "Api invoker hooks installed (F0=" + f0Hooked + ")");
        } catch (Throwable t) {
            INVOKER_LOADERS.remove(String.valueOf(loader));
            XposedLog.logE(TAG, "Api invoker install failed", t);
        }
    }

    private static void captureUserIdFromProfile(@NonNull ClassLoader loader) {
        try {
            Class<?> profile = CoreTool.findClassIfExists("com.netease.cloudmusic.meta.Profile", loader);
            if (profile == null) return;
            for (Method method : profile.getDeclaredMethods()) {
                if ("getUserId".equals(method.getName()) && method.getParameterCount() == 0
                        && method.getReturnType() == long.class) {
                    method.setAccessible(true);
                    CoreTool.hookAll(new Method[]{method}, new AbsHook() {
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
                    return;
                }
            }
        } catch (Throwable t) {
            XposedLog.logW(TAG, "Profile userId capture failed: " + t.getMessage());
        }
    }

    /**
     * 方案一：经宿主 F0 主动请求 cloud/lyric/get。必须在工作线程调用
     * （F0 内部同步走宿主网络栈）。
     *
     * @return null 表示宿主通道不可用、未登录或未取到歌词
     */
    @Nullable
    public static LyricCapture fetchCloudLyric(long songId) {
        try {
            Object api = sApiInstance;
            if (api == null) {
                api = resolveApiViaHostRegistry();
            }
            if (api == null) {
                // 自建实例兜底在 Tinker 补丁环境不可行：基础副本的 e0 上下文 holder
                // 未被宿主初始化（宿主初始化的是补丁副本的静态区），构造即 NPE。
                // 实例必须来自宿主 DI 的活单例（ctor/F0 钩子捕获或注册表读取）
                XposedLog.logW(TAG, "Cloud fetch skipped: no live api instance for id=" + songId);
                return null;
            }
            if (sUserId <= 0) {
                // userId 未知时以 0 尝试：请求经宿主网络栈，服务端以登录态（cookie）为准
                XposedLog.logW(TAG, "Cloud fetch with unknown userId for id=" + songId);
            }
            long userId = sUserId;
            ClassLoader loader = api.getClass().getClassLoader();
            Class<?> lyricDataClass = CoreTool.findClassIfExists(LYRIC_DATA, loader);
            if (lyricDataClass == null) return null;

            Object request = lyricDataClass.getDeclaredConstructor().newInstance();
            Method setMusicId = lyricDataClass.getDeclaredMethod("setMusicId", long.class);
            setMusicId.setAccessible(true);
            setMusicId.invoke(request, songId);

            // 云盘歌词请求方法按签名定位（见 installApiInvoker 同款筛选）；
            // 9.5.70=F0，9.6.35=I0，混淆名随版本变
            Method cloudFetch = null;
            for (Method method : api.getClass().getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 2 && LYRIC_DATA.equals(params[0].getName())
                        && params[1] == long.class
                        && LYRIC_DATA.equals(method.getReturnType().getName())
                        && !Modifier.isStatic(method.getModifiers())) {
                    method.setAccessible(true);
                    cloudFetch = method;
                    break;
                }
            }
            if (cloudFetch == null) {
                XposedLog.logW(TAG, "Cloud fetch method not found by signature for id=" + songId);
                return null;
            }
            Object result = cloudFetch.invoke(api, request, userId);
            if (result == null) return null;

            LyricCapture capture = new LyricCapture(
                songId,
                null,
                text(result, "getKaraokeLyric"),
                text(result, "getLrc"),
                null,
                null,
                null,
                null,
                typeOf(result)
            );
            boolean hasText = (capture.lrc() != null && !capture.lrc().isBlank())
                || (capture.karaokeLyric() != null && !capture.karaokeLyric().isBlank());
            return hasText ? capture : null;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            XposedLog.logE(TAG, "Active cloud fetch failed for id=" + songId
                + ": " + cause.getClass().getName() + ": " + cause.getMessage(), t);
            return null;
        }
    }

    /**
     * 经宿主 DI 注册表取活的 API 实例：bd.a.b(m8.c.class)。
     *
     * <p>宿主 DI（混淆类 bd.a）维护 接口→实例 注册表，实例缓存落空时依次走工厂、
     * ServiceFacade.get。bd.a/m8.c 为 9.5.70 混淆名，其他版本失配时静默降级。
     */
    @Nullable
    private static Object resolveApiViaHostRegistry() {
        try {
            ClassLoader loader = sHostLoader;
            if (loader == null) {
                XposedLog.logW(TAG, "Registry resolve: no host loader recorded");
                return null;
            }
            Class<?> impl = CoreTool.findClassIfExists(API_IMPL_CLASS, loader);
            if (impl == null) {
                XposedLog.logW(TAG, "Registry resolve: impl class missing");
                return null;
            }
            Class<?> apiInterface = findInterfaceByChain(impl, CLOUD_INTERFACE);
            if (apiInterface == null) {
                XposedLog.logW(TAG, "Registry resolve: cloud interface not found in chain of " + impl.getName());
                return null;
            }
            Object instance = invokeRegistryGet(loader, apiInterface);
            if (instance == null) {
                // bd.a 的实例/工厂层落空时还有 ServiceFacade 层
                instance = invokeFacadeGet(loader, apiInterface);
            }
            if (instance != null) {
                sApiInstance = instance;
                XposedLog.logI(TAG, "Api impl resolved via host registry: "
                    + instance.getClass().getName()
                    + "@loader=" + instance.getClass().getClassLoader());
            } else {
                XposedLog.logW(TAG, "Registry resolve: host returned null for " + apiInterface.getName()
                    + "（宿主本进程未创建歌词服务）");
            }
            return instance;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            XposedLog.logW(TAG, "Host registry resolve failed: " + cause);
            return null;
        }
    }

    /** 反射调用 bd.a.b(Class)：实例缓存 → 工厂 → ServiceFacade */
    @Nullable
    private static Object invokeRegistryGet(@NonNull ClassLoader loader, @NonNull Class<?> apiInterface) {
        try {
            Class<?> di = CoreTool.findClassIfExists(DI_REGISTRY_CLASS, loader);
            if (di == null) {
                XposedLog.logW(TAG, "Registry resolve: " + DI_REGISTRY_CLASS + " missing");
                return null;
            }
            Method get = di.getDeclaredMethod("b", Class.class);
            get.setAccessible(true);
            return get.invoke(null, apiInterface);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            XposedLog.logW(TAG, "Registry get failed: " + cause);
            return null;
        }
    }

    /** 反射调用 ServiceFacade.get(Class)：bd.a 的最终兜底层 */
    @Nullable
    private static Object invokeFacadeGet(@NonNull ClassLoader loader, @NonNull Class<?> apiInterface) {
        try {
            Class<?> facade = CoreTool.findClassIfExists(
                "com.netease.cloudmusic.common.ServiceFacade", loader);
            if (facade == null) {
                XposedLog.logW(TAG, "Registry resolve: ServiceFacade missing");
                return null;
            }
            Method get = facade.getDeclaredMethod("get", Class.class);
            get.setAccessible(true);
            return get.invoke(null, apiInterface);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            XposedLog.logW(TAG, "ServiceFacade.get failed: " + cause);
            return null;
        }
    }

    /** 在接口继承链上按名查找接口（含父接口） */
    @Nullable
    private static Class<?> findInterfaceByChain(@NonNull Class<?> clazz, @NonNull String name) {
        for (Class<?> iface : clazz.getInterfaces()) {
            if (name.equals(iface.getName())) return iface;
            Class<?> nested = findInterfaceByChain(iface, name);
            if (nested != null) return nested;
        }
        return null;
    }

    @Nullable
    private static Class<?> locateManager(@NonNull ClassLoader loader) {
        // findMember 是双泛型：<T, D> T findMember(key, loader, IDexkit<D>)。
        // 回调返回的 D 是 DexKit 结果类型（ClassData），findMember 会把它落盘缓存并
        // 解析为传入类加载器里的 java.lang.Class（T）返回——不要再自己反射取类。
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
