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
package com.hchen.superlyric.provider.salt;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.dexkitcache.DexkitCache;
import com.hchen.dexkitcache.IDexkit;
import com.hchen.hooktool.core.CoreTool;
import com.hchen.hooktool.hook.AbsHook;
import com.hchen.hooktool.log.XposedLog;
import com.hchen.superlyric.anchors.AnchorBus;
import com.hchen.superlyric.utils.LyricDiag;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.ClassDataList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 椒盐音乐 Hook 锚点：从 {@code MusicController} 的歌词设置入口取回原始歌词文本
 *
 * <p>只读取 {@code LyricsDocument} 上的原始歌词文本字段 {@code sourceText}，宿主用它渲染，
 * 也用它导出。该文本尚未经过宿主内部 {@code VerbatimLyricsParserImpl.e()} 对相邻词元的
 * 重叠裁切，因此逐字时戳不会出现 0ms 坍缩。拿到 {@code sourceText} 后无需再反射
 * {@code LyricsLine} / {@code LyricsCell} 行/词模型，本实现只读取一个 String 字段。
 */
public final class SaltAnchors {
    private static final String TAG = "SaltAnchors";

    private static final String DOCUMENT_CACHE_KEY = "salt_lyrics_document_class_v1";

    private static final String DOCUMENT_ANCHOR = "LyricsDocument(sourceText=";

    private static final String SONG_CLASS = "com.salt.music.data.entry.Song";

    private static final String CONTROLLER_CLASS = "com.salt.music.service.MusicController";

    private static volatile boolean sInstalled;
    private static final AnchorBus<LyricEvent> LYRICS_BUS = new AnchorBus<>();
    private static final AnchorBus<SongEvent> SONG_BUS = new AnchorBus<>();

    private SaltAnchors() {
    }

    /**
     * 宿主设置歌词时的回调
     */
    public interface LyricsListener {
        /**
         * @param songId 宿主显式给出的曲目标识；可能为空
         */
        void onLyrics(@NonNull String sourceText, @NonNull String songId);

        /**
         * 宿主的真实曲目信息
         *
         * <p>椒盐在开启蓝牙歌词后会把 {@code METADATA_KEY_TITLE} 写成当前歌词行或制作人名单、
         * 把 {@code ARTIST} 拼成 {@code "歌手 - 曲名"}，元数据完全不可信。这个回调给出的是
         * 宿主自己的 {@code Song} 对象里的原始字段，且其 {@code id} 与 {@link #onLyrics} 的
         * {@code songId} 完全一致，可精确关联。
         */
        default void onSong(
            @NonNull String songId,
            @NonNull String title,
            @NonNull String artist,
            long durationMs
        ) {
        }
    }

    public record LyricEvent(@NonNull String sourceText, @NonNull String songId) {
    }

    public record SongEvent(@NonNull String songId, @NonNull String title,
                            @NonNull String artist, long durationMs) {
    }

    public static AutoCloseable subscribe(@NonNull LyricsListener subscriber) {
        AutoCloseable lyrics = LYRICS_BUS.subscribe(event ->
            subscriber.onLyrics(event.sourceText(), event.songId()));
        AutoCloseable songs = SONG_BUS.subscribe(event ->
            subscriber.onSong(event.songId(), event.title(), event.artist(), event.durationMs()));
        return () -> {
            lyrics.close();
            songs.close();
        };
    }

    /**
     * 定位并挂载 Hook。幂等；失败只记录日志
     */
    public static void install(@NonNull LyricsListener subscriber) {
        subscribe(subscriber);
        if (sInstalled) return;
        sInstalled = true;
        LyricsListener listener = new LyricsListener() {
            @Override
            public void onLyrics(@NonNull String sourceText, @NonNull String songId) {
                LYRICS_BUS.emit(new LyricEvent(sourceText, songId));
            }

            @Override
            public void onSong(@NonNull String songId, @NonNull String title,
                               @NonNull String artist, long durationMs) {
                SONG_BUS.emit(new SongEvent(songId, title, artist, durationMs));
            }
        };

        try {
            Class<?> documentClass = locateDocumentClass();
            if (documentClass == null) {
                XposedLog.logW(TAG, "DexKit could not locate LyricsDocument");
                return;
            }
            Field sourceField = findSourceTextField(documentClass);
            if (sourceField == null) {
                XposedLog.logW(TAG, "No String field found on LyricsDocument");
                return;
            }
            XposedLog.logI(TAG, "LyricsDocument sourceText field: " + sourceField.getName()
                + ", String fields=" + countStringFields(documentClass));

            Class<?> controllerClass = CoreTool.findClassIfExists(CONTROLLER_CLASS);
            if (controllerClass == null) {
                XposedLog.logW(TAG, "MusicController not found");
                return;
            }

            // 探针：独立挂载，失败不影响主取词路径
            installSongProbe(controllerClass, listener);

            Method target = null;
            for (Method method : controllerClass.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                // 歌词设置入口：(LyricsDocument, String)V
                if (params.length != 2
                    || params[0] != documentClass
                    || params[1] != String.class
                    || method.getReturnType() != void.class) {
                    continue;
                }
                target = method;
                break;
            }
            if (target == null) {
                XposedLog.logW(TAG, "No matching lyric entry method on MusicController");
                return;
            }

            target.setAccessible(true);
            CoreTool.hook(target, new AbsHook() {
                @Override
                public void after() {
                    Object document = getArg(0);
                    Object source = document == null ? null : CoreTool.getField(sourceField, document);
                    String sourceText = source instanceof String text ? text.trim() : "";
                    if (sourceText.isEmpty()) return;
                    listener.onLyrics(sourceText, getArg(1) instanceof String songId ? songId.trim() : "");
                }
            });
            XposedLog.logI(TAG, "Hooked MusicController lyric entry");
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to install Salt anchors", t);
        }
    }

    @Nullable
    private static Class<?> locateDocumentClass() {
        return DexkitCache.findMember(DOCUMENT_CACHE_KEY, new IDexkit<ClassData>() {
            @Override
            public ClassData dexkit(DexKitBridge bridge) throws ReflectiveOperationException {
                ClassDataList classes = bridge.findClass(FindClass.create()
                    .matcher(ClassMatcher.create()
                        .usingEqStrings(DOCUMENT_ANCHOR)
                    )
                );
                return classes.singleOrNull();
            }
        });
    }

    /**
     * 挂载宿主那一个"曲目已切换"回调，取回 {@code com.salt.music.data.entry.Song}
     *
     * <p>取数点不能是 {@code LyriconSongSnapshot} 的构造器：它是歌词渲染器的快照，只在
     * 歌词页面订阅时生成，切歌时零触发。{@code MusicController} 内部以 {@code Song} 为
     * 参数的回调稳定触发，且 {@code Song} 带 {@code @Keep}、{@code Song.getId()} 与
     * {@link LyricsListener#onLyrics} 的 songId 完全一致，可精确关联。
     *
     * <p>先按旧的精确签名匹配，未命中再退化为静态且首参为 {@code Song}；
     * 宿主换签名时探针仍能挂上，两个版本共用这一条路径。
     */
    private static void installSongProbe(
        @NonNull Class<?> controllerClass,
        @NonNull LyricsListener listener
    ) {
        try {
            Class<?> songClass = CoreTool.findClassIfExists(SONG_CLASS);
            if (songClass == null) {
                XposedLog.logW(TAG, SONG_CLASS + " not found");
                return;
            }

            int hooked = hookSongCallback(
                controllerClass, listener,
                new Class<?>[]{songClass, long.class, long.class, Long.class}
            );
            if (hooked == 0) {
                // 精确签名未命中时退化为静态且首参为 Song，避免宿主编译期改参表后探针失效
                hooked = hookSongCallbackByFirstArg(controllerClass, listener, songClass);
            }
            if (hooked == 0) {
                XposedLog.logW(TAG, "Song callback signature not found; real track info unavailable");
                return;
            }

            XposedLog.logD(TAG, "Hooked " + hooked + " Song callback(s)");
        } catch (Throwable t) {
            XposedLog.logE(TAG, "Failed to install song probe", t);
        }
    }

    private static int hookSongCallback(
        @NonNull Class<?> controllerClass,
        @NonNull LyricsListener listener,
        @NonNull Class<?>[] expected
    ) {
        List<Method> targets = new ArrayList<>();
        for (Method method : controllerClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (method.getReturnType() != void.class) continue;
            if (!Arrays.equals(method.getParameterTypes(), expected)) continue;
            method.setAccessible(true);
            targets.add(method);
        }
        if (targets.isEmpty()) return 0;

        CoreTool.hookAll(targets.toArray(new Method[0]), new AbsHook() {
            @Override
            public void after() {
                reportSong(getArg(0), listener);
            }
        });
        return targets.size();
    }

    /**
     * Fallback probe match: static methods whose first parameter is {@code Song}.
     *
     * <p>These are pure Song accessors on MusicController; hooking only observes the
     * first argument, so an extra parameter or a non-void return cannot corrupt the host.
     */
    private static int hookSongCallbackByFirstArg(
        @NonNull Class<?> controllerClass,
        @NonNull LyricsListener listener,
        @NonNull Class<?> songClass
    ) {
        List<Method> targets = new ArrayList<>();
        for (Method method : controllerClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length < 1 || params[0] != songClass) continue;
            method.setAccessible(true);
            targets.add(method);
        }
        if (targets.isEmpty()) return 0;

        CoreTool.hookAll(targets.toArray(new Method[0]), new AbsHook() {
            @Override
            public void after() {
                reportSong(getArg(0), listener);
            }
        });
        return targets.size();
    }

    /**
     * 已转储过的曲目标识，避免热路径刷屏
     */
    private static volatile String sLastDumpedSongId;

    private static void reportSong(@Nullable Object song, @NonNull LyricsListener listener) {
        if (song == null) return;

        Object rawSongId = CoreTool.callMethodIfExists(song, "getId");
        String songId = rawSongId == null ? null : String.valueOf(rawSongId);
        if (songId == null || songId.isEmpty()) {
            // 取不到宿主标识就无法把歌词与曲目关联。不得把异常类型标记串当作真实值传下去：
            // songStore 以标记为键永远查不中，真曲名丢失后只能退回被歌词污染的 MediaMetadata。
            XposedLog.logW(TAG, "Song.getId() unavailable; skipping track info for this callback");
            return;
        }

        Object rawTitle = CoreTool.callMethodIfExists(song, "getTitle");
        Object rawArtist = CoreTool.callMethodIfExists(song, "getArtist");
        String title = rawTitle == null ? "" : String.valueOf(rawTitle);
        String artist = rawArtist == null ? "" : String.valueOf(rawArtist);

        long durationMs = 0L;
        Object rawDuration = CoreTool.callMethodIfExists(song, "getDuration");
        if (rawDuration != null) {
            try {
                durationMs = Long.parseLong(String.valueOf(rawDuration).trim());
            } catch (NumberFormatException ignored) {
            }
        }

        listener.onSong(songId, title, artist, durationMs);

        if (songId.equals(sLastDumpedSongId)) return;
        sLastDumpedSongId = songId;

        StringBuilder builder = new StringBuilder(256);
        builder.append("id=").append(songId);
        builder.append(" title=\"").append(title).append('"');
        builder.append(" artist=\"").append(artist).append('"');
        builder.append(" album=\"").append(CoreTool.callMethodIfExists(song, "getAlbum")).append('"');
        builder.append(" duration=").append(CoreTool.callMethodIfExists(song, "getDuration"));
        builder.append(" path=").append(CoreTool.callMethodIfExists(song, "getPath"));

        LyricDiag.dumpPayload(TAG, "SONG", builder.toString());
    }

    /**
     * Locate the sourceText field on LyricsDocument.
     *
     * <p>sourceText is the first declared instance String field. Other instance String
     * fields may exist next to it, so pick by declaration order rather than requiring a
     * unique String type. A wrong pick would hand the parser a non-lyric string.
     */
    @Nullable
    private static Field findSourceTextField(@NonNull Class<?> documentClass) {
        Field candidate = null;
        for (Field field : documentClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() != String.class) continue;
            if (candidate == null) {
                field.setAccessible(true);
                candidate = field;
                continue;
            }
            XposedLog.logW(TAG, "LyricsDocument has more than one String field; using "
                + candidate.getName());
            return candidate;
        }
        return candidate;
    }

    /** Instance String field count, logged next to the chosen sourceText field. */
    private static int countStringFields(@NonNull Class<?> documentClass) {
        int count = 0;
        for (Field field : documentClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() == String.class) count++;
        }
        return count;
    }
}
