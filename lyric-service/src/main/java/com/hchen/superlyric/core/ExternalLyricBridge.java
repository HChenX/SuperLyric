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
package com.hchen.superlyric.core;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.hooktool.log.XposedLog;
import com.hchen.superlyric.kernel.identity.TrackIdentity;
import com.hchen.superlyric.shared.ExternalLyricContract;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 零 Hook 外部音乐应用的取词桥接：监听系统 MediaSession 变更并异步请求模块进程解析本地歌词。
 */
final class ExternalLyricBridge {
    private static final String TAG = "ExternalLyricBridge";
    private static final Uri PROVIDER_URI = Uri.parse(ExternalLyricContract.AUTHORITY_URI);

    private final Context mContext;
    private final LyricRuntime mRuntime;
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "SuperLyric-ExternalLyric");
        thread.setDaemon(true);
        return thread;
    });

    private final ConcurrentHashMap<String, AtomicLong> mEpochs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TrackSnapshot> mSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> mInFlightKeys = new ConcurrentHashMap<>();

    ExternalLyricBridge(@NonNull Context context, @NonNull LyricRuntime runtime) {
        Context appContext = context.getApplicationContext();
        mContext = appContext != null ? appContext : context;
        mRuntime = runtime;
    }

    void onMetadataChanged(@NonNull String packageName, @Nullable MediaMetadata metadata) {
        if (metadata == null) return;
        String mediaId = safeString(metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID));
        String title = safeString(metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
        if (title.isEmpty() && mediaId.isEmpty()) return;

        String artist = safeString(metadata.getString(MediaMetadata.METADATA_KEY_ARTIST));
        String album = safeString(metadata.getString(MediaMetadata.METADATA_KEY_ALBUM));
        long durationMs = Math.max(0L, metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
        String usableMediaId = TrackIdentity.usableId(mediaId);
        String trackKey = usableMediaId != null ? usableMediaId : (title + "|" + artist + "|" + durationMs);

        TrackSnapshot snapshot = new TrackSnapshot(trackKey, mediaId, title, artist, album, durationMs);
        TrackSnapshot previous = mSnapshots.put(packageName, snapshot);
        if (previous != null && TextUtils.equals(previous.trackKey(), trackKey)) {
            return;
        }

        // 切歌立刻清除上一首内容，避免空窗期残留旧歌词。
        mRuntime.clearExternalFrame(packageName);
        scheduleResolve(packageName, snapshot);
    }

    void onPlaybackStateChanged(@NonNull String packageName, @NonNull PlaybackState state) {
        if (state.getState() != PlaybackState.STATE_PLAYING) return;
        if (!mRuntime.needsExternalLyric(packageName)) return;
        TrackSnapshot snapshot = mSnapshots.get(packageName);
        if (snapshot == null) return;
        if (TextUtils.equals(mInFlightKeys.get(packageName), snapshot.trackKey())) return;
        scheduleResolve(packageName, snapshot);
    }

    void onSessionDestroyed(@NonNull String packageName) {
        epochOf(packageName).incrementAndGet();
        mSnapshots.remove(packageName);
        mInFlightKeys.remove(packageName);
    }

    private void scheduleResolve(@NonNull String packageName, @NonNull TrackSnapshot snapshot) {
        long epoch = epochOf(packageName).incrementAndGet();
        mInFlightKeys.put(packageName, snapshot.trackKey());
        mExecutor.execute(() -> resolveAsync(packageName, epoch, snapshot));
    }

    private void resolveAsync(@NonNull String packageName, long epoch, @NonNull TrackSnapshot snapshot) {
        if (epochOf(packageName).get() != epoch) return;

        Bundle args = new Bundle();
        args.putString(ExternalLyricContract.EXTRA_PACKAGE, packageName);
        args.putString(ExternalLyricContract.EXTRA_MEDIA_ID, snapshot.mediaId());
        args.putString(ExternalLyricContract.EXTRA_TITLE, snapshot.title());
        args.putString(ExternalLyricContract.EXTRA_ARTIST, snapshot.artist());
        args.putString(ExternalLyricContract.EXTRA_ALBUM, snapshot.album());
        args.putLong(ExternalLyricContract.EXTRA_DURATION_MS, snapshot.durationMs());

        Bundle reply = null;
        long token = Binder.clearCallingIdentity();
        try {
            reply = mContext.getContentResolver().call(
                PROVIDER_URI, ExternalLyricContract.METHOD_RESOLVE, null, args);
        } catch (Throwable t) {
            XposedLog.logW(TAG, "External lyric call failed for " + packageName + ": " + t.getMessage());
        } finally {
            Binder.restoreCallingIdentity(token);
            mInFlightKeys.remove(packageName, snapshot.trackKey());
        }

        if (reply == null || epochOf(packageName).get() != epoch) return;

        String status = reply.getString(ExternalLyricContract.EXTRA_STATUS);
        byte[] frame = reply.getByteArray(ExternalLyricContract.EXTRA_FRAME);
        boolean publishable = ExternalLyricContract.STATUS_OK.equals(status)
            || ExternalLyricContract.STATUS_NO_LYRICS.equals(status);
        if (!publishable || frame == null || frame.length == 0) {
            XposedLog.logD(TAG, "External lyric status=" + status + " for " + packageName
                + " (\"" + snapshot.title() + "\")");
            return;
        }
        mRuntime.publishExternalFrame(packageName, frame);
    }

    @NonNull
    private AtomicLong epochOf(@NonNull String packageName) {
        return mEpochs.computeIfAbsent(packageName, ignored -> new AtomicLong());
    }

    @NonNull
    private static String safeString(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    private record TrackSnapshot(
        @NonNull String trackKey,
        @NonNull String mediaId,
        @NonNull String title,
        @NonNull String artist,
        @NonNull String album,
        long durationMs
    ) {
    }
}
