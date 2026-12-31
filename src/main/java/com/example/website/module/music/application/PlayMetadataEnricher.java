package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.config.OkHttpConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class PlayMetadataEnricher {
    private final QqMusicClient qq;
    private final NeteaseMusicClient netease;
    private final KuwoMusicClient kuwo;
    private final QishuiMusicClient qishui;
    private final Executor musicResolverExecutor;

    public PlayMetadataEnricher(QqMusicClient qq, NeteaseMusicClient netease, KuwoMusicClient kuwo,
            QishuiMusicClient qishui, @Qualifier(OkHttpConfig.EXECUTOR_MUSIC_RESOLVER) Executor musicResolverExecutor) {
        this.qq = qq;
        this.netease = netease;
        this.kuwo = kuwo;
        this.qishui = qishui;
        this.musicResolverExecutor = musicResolverExecutor;
    }

    SongMetaLookup lookup(MusicSource source, String id) {
        return new SongMetaLookup(source, id);
    }

    final class SongMetaLookup {
        private final MusicSource source;
        private final String id;
        private Future<SongSearchItem> future;
        private MusicRequestBudget.CallGroup calls;

        private SongMetaLookup(MusicSource source, String id) {
            this.source = source;
            this.id = id;
        }

        void start(long deadlineNanos) {
            calls = new MusicRequestBudget.CallGroup();
            try {
                java.util.concurrent.FutureTask<SongSearchItem> task = new java.util.concurrent.FutureTask<>(() -> {
                    try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(deadlineNanos, calls)) {
                        return fetchSongInfoOn(source, id);
                    }
                });
                future = task;
                musicResolverExecutor.execute(task);
            } catch (RejectedExecutionException ex) {
                future = null;
                calls.cancel();
            }
        }

        SongSearchItem getIfReady() {
            return future != null && future.isDone() ? get() : null;
        }

        SongSearchItem get(long timeoutMillis) {
            if (future == null) return null;
            try {
                long wait = Math.min(TimeUnit.MILLISECONDS.toNanos(timeoutMillis),
                        MusicRequestBudget.remainingNanos());
                if (wait <= 0) return getIfReady();
                return future.get(wait, TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | CancellationException
                    | java.util.concurrent.TimeoutException ex) {
                return null;
            }
        }

        SongSearchItem get() {
            if (future == null) return null;
            try {
                return future.get(MusicRequestBudget.remainingNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | CancellationException | java.util.concurrent.TimeoutException ex) {
                return null; // Metadata is optional; playback and fallback retain their own errors.
            }
        }

        void cancel() {
            if (calls != null) calls.cancel();
            if (future != null) future.cancel(true);
        }
    }

    private SongSearchItem fetchSongInfoOn(MusicSource source, String id) {
        switch (source) {
            case QISHUI:
                return qishui.fetchSongInfo(id);
            case QQ:
                return qq.fetchSongInfo(id);
            case NETEASE:
                return netease.fetchSongInfo(id);
            case KUWO:
                return kuwo.fetchSongInfo(id);
            default:
                return null;
        }
    }

    List<SongSearchItem> searchOn(MusicSource source, String keyword, int page, int pageSize) {
        switch (source) {
            case QISHUI:
                return qishui.search(keyword, page, pageSize);
            case QQ:
                return qq.search(keyword, page, pageSize);
            case NETEASE:
                return netease.search(keyword, page, pageSize);
            case KUWO:
                return kuwo.search(keyword, page, pageSize);
            default:
                return Collections.emptyList();
        }
    }

    static void identifyRecording(PlayInfo info, MusicSource source, String id) {
        if (info.getActualSource() == null) info.setActualSource(source);
        if (info.getActualSource() == source) {
            info.setActualId(id);
            info.setLyricMatch("exact");
        } else {
            // A provider may itself switch sources without returning its selected ID.
            info.setActualId(null);
            info.setLyricMatch("unverified");
        }
    }

    private static String normalise(String s) {
        if (s == null) return "";
        return s.toLowerCase().replaceAll("\\s*[\\(\\[].*?[\\)\\]]", "").trim();
    }

    SongSearchItem ensureMeta(MusicSource source, String id, SongSearchItem current) {
        return current != null ? current : fetchSongInfoOn(source, id);
    }

    static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    static boolean metaMissing(PlayInfo info) {
        if (info == null) return false;
        return isEmpty(info.getName()) || isEmpty(info.getArtist())
                || isEmpty(info.getCoverUrl()) || info.getDurationSec() == null
                || isEmpty(info.getAlbum());
    }

    /** Catalog failures must not prevent playback. This lookup uses the caller's request budget. */
    void enrichMetadataFromCatalog(PlayInfo info, MusicSource source, String sid) {
        if (!metaMissing(info)) return;
        try {
            fillMissingMetadata(info, fetchSongInfoOn(source, sid));
        } catch (RuntimeException ex) {
            log.debug("Song metadata enrichment skipped for {}/{}: {}",
                    source.getValue(), sid, ex.getMessage());
        }
    }

    static boolean coreMetaMissing(PlayInfo info) {
        if (info == null) return false;
        return isEmpty(info.getName()) || info.getId() != null && info.getId().equals(info.getName())
                || isEmpty(info.getArtist()) || isEmpty(info.getCoverUrl());
    }

    /**
     * Async history path: fill missing name/artist/cover before the history
     * row is written, under its own budget so it never delays playback.
     */
    public void enrichForHistory(PlayInfo info) {
        if (info == null || info.getSource() == null || isEmpty(info.getId())
                || !coreMetaMissing(info)) return;
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(5L, TimeUnit.SECONDS)) {
            SongSearchItem meta = fetchSongInfoOn(info.getSource(), info.getId());
            if (meta == null) return;
            if (isEmpty(info.getName()) || info.getId().equals(info.getName())) {
                if (!isEmpty(meta.getName())) info.setName(meta.getName());
            }
            fillMissingMetadata(info, meta);
        } catch (RuntimeException ex) {
            log.debug("History metadata enrichment skipped for {}/{}: {}",
                    info.getSource().getValue(), info.getId(), ex.getMessage());
        }
    }

    static void fillMissingMetadata(PlayInfo info, SongSearchItem meta) {
        if (info == null || meta == null) return;
        if (isEmpty(info.getName())) info.setName(meta.getName());
        if (isEmpty(info.getArtist())) info.setArtist(meta.getArtist());
        if (isEmpty(info.getAlbum())) info.setAlbum(meta.getAlbum());
        if (isEmpty(info.getCoverUrl())) info.setCoverUrl(meta.getCoverUrl());
        if (info.getDurationSec() == null) info.setDurationSec(meta.getDurationSec());
    }

    void logQqTextFallbackMatch(SongSearchItem requestedMeta, PlayInfo resolvedInfo, String requestedId) {
        if (requestedMeta == null || resolvedInfo == null) return;
        String requestedName = normalise(requestedMeta.getName());
        String resolvedName = normalise(resolvedInfo.getName());
        String requestedArtist = normaliseArtist(requestedMeta.getArtist());
        String resolvedArtist = normaliseArtist(resolvedInfo.getArtist());
        if (!requestedName.equals(resolvedName)
                || (!requestedArtist.isEmpty() && !resolvedArtist.isEmpty() && !requestedArtist.equals(resolvedArtist))) {
            log.warn("QQ text fallback potential mismatch for {}: requested='{} - {}', resolved='{} - {}'",
                    requestedId,
                    requestedMeta.getName(),
                    requestedMeta.getArtist(),
                    resolvedInfo.getName(),
                    resolvedInfo.getArtist());
        }
    }

    private static String normaliseArtist(String s) {
        if (s == null) return "";
        return s.toLowerCase()
                .replace("\uFF0F", "/")
                .replace("、", "/")
                .replace("&", "/")
                .replaceAll("\\s*/\\s*", "/")
                .replaceAll("\\s+", " ")
                .trim();
    }

    static String buildFallbackKeyword(SongSearchItem meta) {
        if (meta == null || isEmpty(meta.getName())) return "";
        if (isEmpty(meta.getArtist())) return meta.getName();
        return meta.getName() + " " + meta.getArtist();
    }
}
