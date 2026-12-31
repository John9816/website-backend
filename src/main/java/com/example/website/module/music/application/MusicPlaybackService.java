package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.application.PlayMetadataEnricher.SongMetaLookup;
import com.example.website.module.music.application.PlayResolverConfig.PlayResolver;
import com.example.website.config.OkHttpConfig;
import com.example.website.shared.concurrent.PerformanceSingleFlight;
import com.example.website.module.settings.application.SysConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static com.example.website.module.music.application.PlayMetadataEnricher.isEmpty;

@Slf4j
@Service
public class MusicPlaybackService {
    private static final long PLAY_TTL_SEC = 1800L;
    private static final long PLAY_EXPIRY_SAFETY_SEC = 30L;
    private static final long PLAY_REQUEST_BUDGET_SEC = 8L;
    private static final long DEFAULT_HEDGE_DELAY_MILLIS = 600L;
    private static final long NETEASE_HEDGE_DELAY_MILLIS = 400L;
    public static final String CFG_PLAY_RESOLVER_ORDER = "music.play.resolverOrder";
    public static final String CFG_RESOLVER_PRIMARY = "music.resolver.primary";
    public static final String DEFAULT_RESOLVER_PRIMARY = "default";
    public static final String CFG_CROSS_SOURCE_ORDER = "music.play.crossSourceOrder";
    public static final String DEFAULT_PLAY_RESOLVER_ORDER = "primary,qq_text,cross_source";
    public static final String DEFAULT_CROSS_SOURCE_ORDER = "netease,qq,kuwo";

    private static final MusicQuality[] QUALITY_DESC = {
            MusicQuality.FLAC24,
            MusicQuality.FLAC,
            MusicQuality.K320,
            MusicQuality.K128,
    };

    private final QishuiMusicClient qishui;
    private final QishuiParseClient qishuiParse;

    private final MusicCache cache;
    private final MusicMetrics metrics;
    private final MusicLoadGuard playLoad = new MusicLoadGuard(4);
    private final PlayResolverConfig resolverConfig;
    private final PlayUrlRouter urlRouter;
    private final PlayMetadataEnricher enricher;
    private final QqMusicClient qq;
    private final ChkszNeteaseMusicClient chkszNetease;
    private final QqTextFallbackClient qqTextFallback;
    /** Optional v1 unified parse gateway; when absent (e.g. tests) legacy resolvers are used. */
    @Autowired(required = false)
    private TuneFreeV1PlayClient v1Play;
    @Autowired(required = false)
    private Dl74520Client dl74520;
    @Autowired(required = false)
    private LxScriptClient lxScript;
    private final Executor musicResolverExecutor;
    private final long hedgeDelayMillis;
    private final PerformanceSingleFlight singleFlight =
            new PerformanceSingleFlight();

    @Autowired
    public MusicPlaybackService(MusicCache cache, SysConfigService configService,
            QqMusicClient qq, ChkszNeteaseMusicClient chkszNetease, QqTextFallbackClient qqTextFallback,
            @Qualifier(OkHttpConfig.EXECUTOR_MUSIC_RESOLVER) Executor musicResolverExecutor,
            MusicMetrics metrics, QishuiMusicClient qishui, QishuiParseClient qishuiParse,
            PlayUrlRouter urlRouter, PlayMetadataEnricher enricher) {
        this(cache, configService, qq, chkszNetease, qqTextFallback, musicResolverExecutor,
                DEFAULT_HEDGE_DELAY_MILLIS, metrics, qishui, qishuiParse, urlRouter, enricher);
    }

    MusicPlaybackService(MusicCache cache, SysConfigService configService,
            QqMusicClient qq, ChkszNeteaseMusicClient chkszNetease, QqTextFallbackClient qqTextFallback,
            Executor musicResolverExecutor, long hedgeDelayMillis, MusicMetrics metrics,
            QishuiMusicClient qishui, QishuiParseClient qishuiParse,
            PlayUrlRouter urlRouter, PlayMetadataEnricher enricher) {
        this.resolverConfig = new PlayResolverConfig(configService);
        this.urlRouter = urlRouter;
        this.enricher = enricher;
        this.metrics = metrics;
        this.cache = cache;
        this.qq = qq;
        this.chkszNetease = chkszNetease;
        this.qqTextFallback = qqTextFallback;
        this.musicResolverExecutor = musicResolverExecutor;
        this.hedgeDelayMillis = Math.max(0L, hedgeDelayMillis);
        this.qishui = qishui;
        this.qishuiParse = qishuiParse;
    }

    public PlayInfo play(String rawSource, String id, String rawQuality) {
        long startedNanos = System.nanoTime();
        MusicSource source = MusicSource.of(rawSource);
        PlaybackQualityRequest quality = PlaybackQualityRequest.parse(source, rawQuality);
        String sid = requireId(id);
        boolean dlPrimary = resolverConfig.dlPrimary();
        // LX script layer first when music.lx.primary=true (Qishui exempt);
        // separate cache namespace so switching modes never serves the other
        // mode's cached URL.
        // NetEase excluded: both scripts fail/slow there (HYW ~6s fail, then
        // budget timeout), so primary mode only added ~9s before fallback.
        boolean lxPrimary = source != MusicSource.QISHUI && source != MusicSource.NETEASE
                && lxScript != null && lxScript.isPrimary();
        String key = "music:play:" + source.getValue() + ":" + sid + ":" + quality.getCacheValue()
                + (lxPrimary ? ":lx" : dlPrimary ? ":dl74520" : "");

        long lxBudgetSec = 0L;
        if (lxPrimary) {
            // primaryTimeoutMs caps the whole script layer; plus metadata
            // wait. The built-in chain still gets its own budget after.
            lxBudgetSec = lxScript.primaryTimeoutMs() / 1000L + 5L;
        } else if (lxScript != null && lxScript.isEnabled()) {
            lxBudgetSec = 30L;
        }
        long requestBudgetSec = PLAY_REQUEST_BUDGET_SEC
                + (dl74520 != null && dl74520.isEnabled() ? 5L : 0L)
                + lxBudgetSec;
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(requestBudgetSec, TimeUnit.SECONDS)) {
            PlayInfo cached = cache.get(key, PlayInfo.class);
            if (acceptCachedPlayInfo(cached)) {
                PlayInfo response = copyWithFromCache(cached);
                response.setRequestedQuality(quality.getRequestedValue());
                if (source == MusicSource.QISHUI) {
                    qishui.enrichCachedPlayback(response);
                } else if (PlayMetadataEnricher.coreMetaMissing(response)) {
                    enricher.enrichMetadataFromCatalog(response, source, sid);
                    if (!PlayMetadataEnricher.coreMetaMissing(response)) {
                        cachePlayInfo(key, response);
                    }
                }
                urlRouter.attachProxyPlayUrl(response);
                logPlayResolution(source, quality, "cache", startedNanos, true, null);
                return response;
            }

            try {
                PlayInfo resolved = singleFlight.execute(key,
                        () -> {
                            PlayInfo fresh = cache.get(key, PlayInfo.class);
                            if (acceptCachedPlayInfo(fresh)) {
                                PlayInfo response = copyWithFromCache(fresh);
                                response.setRequestedQuality(quality.getRequestedValue());
                                return response;
                            }
                            try (MusicLoadGuard.Lease lease = playLoad.acquire(source)) {
                                return resolvePlay(source, quality, sid, key, dlPrimary, lxPrimary);
                            }
                        },
                        MusicRequestBudget.remainingNanos(), TimeUnit.NANOSECONDS);
                // A canonical quality and its legacy alias share a flight, but each
                // caller must receive its own requested value and mutable response.
                PlayInfo response = copyPlayInfo(resolved);
                response.setRequestedQuality(quality.getRequestedValue());
                if (source == MusicSource.QISHUI) {
                    qishui.enrichCachedPlayback(response);
                }
                urlRouter.attachProxyPlayUrl(response);
                boolean cacheHit = Boolean.TRUE.equals(response.getFromCache());
                logPlayResolution(source, quality, cacheHit ? "cache" : "upstream", startedNanos, cacheHit, null);
                return response;
            } catch (PerformanceSingleFlight.WaitTimeoutException ex) {
                MusicBusinessException timeout = new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT,
                        "music play resolution exceeded its time budget", ex);
                logPlayResolution(source, quality, "failed", startedNanos, false, timeout);
                throw timeout;
            } catch (RejectedExecutionException ex) {
                MusicBusinessException busy = new MusicBusinessException(MusicErrorCode.SERVICE_BUSY);
                logPlayResolution(source, quality, "failed", startedNanos, false, busy);
                throw busy;
            } catch (RuntimeException ex) {
                logPlayResolution(source, quality, "failed", startedNanos, false, ex);
                throw ex;
            }
        }
    }

    private PlayInfo resolvePlay(MusicSource source, PlaybackQualityRequest quality, String sid, String key,
            boolean dlPrimary, boolean lxPrimary) {
        if (lxPrimary) {
            // Hedge race: script upstream takes 0.6-2.9s serially (single
            // Node worker, prefetch queues ahead of real plays). Give it an
            // 800ms head start, then race the built-in chain; first success
            // wins. Metadata is not awaited (scripts need the songmid;
            // catalog lookup added ~270ms to every play).
            long lxBudgetMs = Math.min(lxScript.primaryTimeoutMs(), 4_000L);
            long lxDeadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lxBudgetMs + 3_000L));
            SongMetaLookup lxMeta = enricher.lookup(source, sid);
            lxMeta.start(lxDeadlineNanos);
            java.util.concurrent.FutureTask<PlayInfo> lxTask = new java.util.concurrent.FutureTask<>(() -> {
                try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(lxDeadlineNanos)) {
                    return tryLxScript(source, sid, quality, lxMeta, lxBudgetMs, 0L, true);
                }
            });
            try {
                musicResolverExecutor.execute(lxTask);
            } catch (RejectedExecutionException ex) {
                lxMeta.cancel();
                return resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
            }
            try {
                PlayInfo info = lxTask.get(800L, TimeUnit.MILLISECONDS);
                if (info != null) {
                    cachePlayInfo(key, info);
                    lxMeta.cancel();
                    return info;
                }
                lxMeta.cancel();
                return resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
            } catch (java.util.concurrent.TimeoutException hedge) {
                try {
                    PlayInfo info = resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
                    lxMeta.cancel();
                    return info;
                } catch (RuntimeException builtInError) {
                    // Give the pending script one last chance before propagating the original failure.
                    try {
                        PlayInfo info = lxTask.get(Math.max(1L, lxBudgetMs - 800L), TimeUnit.MILLISECONDS);
                        if (info != null) {
                            cachePlayInfo(key, info);
                            return info;
                        }
                    } catch (InterruptedException | ExecutionException | java.util.concurrent.TimeoutException
                             | RuntimeException ex) {
                        if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                        log.debug("LX hedge recovery failed for {}/{}: {}", source.getValue(), sid,
                                ex.getClass().getSimpleName());
                    } finally {
                        lxMeta.cancel();
                    }
                    throw builtInError;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                lxMeta.cancel();
                return resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
            } catch (ExecutionException ex) {
                lxMeta.cancel();
                return resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
            }
        }
        return resolveBuiltIn(source, quality, sid, key, dlPrimary, lxPrimary);
    }

    private PlayInfo resolveBuiltIn(MusicSource source, PlaybackQualityRequest quality, String sid, String key,
            boolean dlPrimary, boolean lxPrimary) {
        if (dlPrimary && source != MusicSource.QISHUI && dl74520 != null && dl74520.isEnabled()) {
            long dlDeadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5L));
            SongMetaLookup dlMeta = enricher.lookup(source, sid);
            try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(dlDeadlineNanos)) {
                if (source != MusicSource.QISHUI) dlMeta.start(dlDeadlineNanos);
                PlayInfo info = tryDl74520Fallback(source, sid, quality, dlMeta);
                if (info != null) {
                    cachePlayInfo(key, info);
                    return info;
                }
            } finally {
                dlMeta.cancel();
            }
        }
        List<PlayResolver> resolvers = resolverConfig.applicableResolvers(source);
        if (resolvers.isEmpty()) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "no playback resolver configured for " + source.getValue());
        }

        long deadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(PLAY_REQUEST_BUDGET_SEC));
        SongMetaLookup meta = enricher.lookup(source, sid);
        if (source != MusicSource.QISHUI) meta.start(deadlineNanos);
        // Qishui's sole resolver signs a local stream ticket. Remote-source saturation
        // must not queue or reject that work; keep the same budget and resolver handling.
        Executor executor = source == MusicSource.QISHUI ? Runnable::run : musicResolverExecutor;
        ExecutorCompletionService<PlayInfo> completions = new ExecutorCompletionService<>(executor);
        Map<Future<PlayInfo>, ActiveResolver> active = new HashMap<>();
        Map<PlayResolver, MusicBusinessException> errors = new EnumMap<>(PlayResolver.class);
        int nextResolver = 0;
        long resolverHedgeDelayMillis = hedgeDelayMillisFor(source);

        long nextHedgeNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resolverHedgeDelayMillis);

        MusicBusinessException terminalError = null;
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(deadlineNanos)) {
            submitResolver(completions, active, resolvers.get(nextResolver++), source, quality, sid, meta,
                    deadlineNanos);
            while (!active.isEmpty() || nextResolver < resolvers.size()) {
                MusicRequestBudget.ensureRemaining();
                if (active.isEmpty()) {
                    submitResolver(completions, active, resolvers.get(nextResolver++), source, quality, sid, meta,
                            deadlineNanos);
                    nextHedgeNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resolverHedgeDelayMillis);
                    continue;
                }

                long remainingNanos = MusicRequestBudget.remainingNanos();
                long waitNanos = remainingNanos;
                if (nextResolver < resolvers.size()) {
                    waitNanos = Math.min(waitNanos, Math.max(0L, nextHedgeNanos - System.nanoTime()));
                }

                Future<PlayInfo> completed;
                try {
                    completed = completions.poll(waitNanos, TimeUnit.NANOSECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT,
                            "music play resolution was interrupted", ex);
                }

                if (completed == null) {
                    if (nextResolver < resolvers.size()) {
                        submitResolver(completions, active, resolvers.get(nextResolver++), source, quality, sid, meta,
                                deadlineNanos);
                        nextHedgeNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resolverHedgeDelayMillis);
                        continue;
                    }
                    MusicRequestBudget.ensureRemaining();
                    continue;
                }

                ActiveResolver attempt = active.remove(completed);
                PlayResolver resolver = attempt.resolver;
                attempt.calls.cancel();
                try {
                    PlayInfo info = completed.get();
                    if (info == null) continue;
                    info.setRequestedQuality(quality.getRequestedValue());
                    // The catalog lookup ran in parallel with resolution; give it
                    // a short grace period instead of discarding it whenever the
                    // (metadata-less) primary resolver wins the race.
                    if (PlayMetadataEnricher.metaMissing(info)) {
                        PlayMetadataEnricher.fillMissingMetadata(info, meta.get(600L));
                    }
                    cachePlayInfo(key, info);
                    log.debug("Music play resolver winner source={} resolver={}", source.getValue(), resolver.value);
                    return info;
                } catch (CancellationException cancelled) {
                    // A cancelled loser cannot become the selected result.
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT,
                            "music play resolution was interrupted", ex);
                } catch (ExecutionException ex) {
                    MusicBusinessException error = asMusicError(ex.getCause());
                    if (resolver != null) errors.put(resolver, error);
                }
            }
        } catch (MusicBusinessException ex) {
            terminalError = ex;
        } finally {
            cancelAll(active);
            meta.cancel();
        }

        try {
            PlayInfo lastFallback = dlPrimary ? null : tryDl74520Fallback(source, sid, quality, meta);
            if (lastFallback != null) {
                cachePlayInfo(key, lastFallback);
                return lastFallback;
            }
        } finally {
            meta.cancel();
        }
        // LX custom-source script as last resort (skipped in primary mode,
        // where it already ran first): only after every built-in resolver
        // and dl74520 have failed.
        PlayInfo lxFallback = lxPrimary ? null
                : tryLxScript(source, sid, quality, meta, 20_000L, -1L, false);
        if (lxFallback != null) {
            cachePlayInfo(key, lxFallback);
            return lxFallback;
        }
        if (terminalError != null) throw terminalError;

        for (PlayResolver resolver : resolvers) {
            MusicBusinessException error = errors.get(resolver);
            if (error != null) throw error;
        }
        throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                "no playable url for " + source.getValue() + ":" + sid);
    }

    private long hedgeDelayMillisFor(MusicSource source) {
        if (source == MusicSource.NETEASE) {
            return Math.min(hedgeDelayMillis, NETEASE_HEDGE_DELAY_MILLIS);
        }
        return hedgeDelayMillis;
    }

    private PlayInfo tryDl74520Fallback(MusicSource source, String sid,
                                       PlaybackQualityRequest quality, SongMetaLookup meta) {
        if (dl74520 == null || !dl74520.isEnabled()) return null;
        try {
            SongSearchItem metadata = source == MusicSource.QISHUI
                    ? enricher.ensureMeta(source, sid, null) : meta.get();
            PlayInfo info = dl74520.resolve(source, sid, metadata, quality.getRequestedValue());
            if (info != null) {
                info.setRequestedQuality(quality.getRequestedValue());
                PlayMetadataEnricher.fillMissingMetadata(info, metadata);
            }
            return info;
        } catch (RuntimeException ex) {
            log.debug("dl74520 failed for {}/{}: {}", source.getValue(), sid, ex.getClass().getSimpleName());
            return null;
        }
    }

    private PlayInfo tryLxScript(MusicSource source, String sid,
            PlaybackQualityRequest quality, SongMetaLookup meta,
            long timeoutMs, long metaWaitMs, boolean totalBudget) {
        if (lxScript == null || !lxScript.isEnabled() || source == MusicSource.QISHUI) return null;
        try {
            SongSearchItem metadata = metaWaitMs < 0L ? meta.get() : meta.get(metaWaitMs);
            PlayInfo info = lxScript.resolve(source, sid, quality.getLegacyQuality(),
                    metadata, timeoutMs, totalBudget);
            if (info != null) {
                info.setRequestedQuality(quality.getRequestedValue());
                PlayMetadataEnricher.fillMissingMetadata(info, meta.getIfReady());
            }
            return info;
        } catch (RuntimeException ex) {
            log.debug("LX script failed for {}/{}: {}", source.getValue(), sid, ex.getClass().getSimpleName());
            return null;
        }
    }

    private void submitResolver(ExecutorCompletionService<PlayInfo> completions,
            Map<Future<PlayInfo>, ActiveResolver> active, PlayResolver resolver, MusicSource source,
            PlaybackQualityRequest quality, String sid, SongMetaLookup meta, long deadlineNanos) {
        MusicRequestBudget.CallGroup calls = new MusicRequestBudget.CallGroup();
        try {
            Future<PlayInfo> future = completions.submit(() -> {
                try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(deadlineNanos, calls)) {
                    return attemptResolver(resolver, source, quality, sid, meta);
                }
            });
            active.put(future, new ActiveResolver(resolver, calls));
        } catch (RuntimeException ex) {
            // Release the call group even if submission fails before a future is registered.
            calls.cancel();
            throw ex;
        }
    }

    private static final class ActiveResolver {
        final PlayResolver resolver;
        final MusicRequestBudget.CallGroup calls;
        ActiveResolver(PlayResolver resolver, MusicRequestBudget.CallGroup calls) {
            this.resolver = resolver;
            this.calls = calls;
        }
    }

    private PlayInfo attemptResolver(PlayResolver resolver, MusicSource source, PlaybackQualityRequest quality,
            String sid, SongMetaLookup meta) {
        long startedNanos = System.nanoTime();
        try {
            MusicRequestBudget.ensureRemaining();
            PlayInfo info;
            switch (resolver) {
                case PRIMARY:
                    info = verifyPlayableOrThrow(source, sid,
                            playWithPreferredResolver(source, sid, quality), "primary resolver");
                    PlayMetadataEnricher.identifyRecording(info, source, sid);
                    break;
                case QQ_TEXT:
                    info = verifyPlayableOrNull(source, sid,
                            tryQqTextFallback(source, sid, quality.getLegacyQuality(), meta.get()),
                            "qq text fallback");
                    break;
                case CROSS_SOURCE:
                    info = tryFallback(source, sid, quality.getLegacyQuality(), meta.get(), null);
                    break;
                default:
                    info = null;
            }
            logResolverAttempt(source, resolver, startedNanos, info == null ? "empty" : "success", null);
            return info;
        } catch (RuntimeException ex) {
            logResolverAttempt(source, resolver, startedNanos, "failed", ex);
            throw ex;
        }
    }

    private static void cancelAll(Map<Future<PlayInfo>, ActiveResolver> active) {
        active.forEach((future, attempt) -> {
            attempt.calls.cancel();
            future.cancel(true);
        });
        active.clear();
    }

    private static MusicBusinessException asMusicError(Throwable error) {
        if (error instanceof MusicBusinessException) return (MusicBusinessException) error;
        return new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                "music resolver failed: " + (error == null ? "unknown error" : error.getMessage()), error);
    }

    private void cachePlayInfo(String key, PlayInfo info) {
        long ttlSeconds = PLAY_TTL_SEC;
        Integer upstreamExpiry = info == null ? null : info.getExpireSec();
        if (upstreamExpiry != null) {
            long safeTtl = upstreamExpiry.longValue() - PLAY_EXPIRY_SAFETY_SEC;
            if (safeTtl <= 0L) {
                log.debug("Skipping play URL cache because upstream expiry is too close: expireSec={}", upstreamExpiry);
                return;
            }
            ttlSeconds = Math.min(ttlSeconds, safeTtl);
        }
        // Route only response copies. Cache the absolute upstream URL so each hit gets a fresh ticket.
        PlayInfo stored = copyPlayInfo(info);
        stored.setFromCache(null);
        stored.setProxyPlayUrl(null);
        cache.put(key, stored, ttlSeconds);
    }

    private void logResolverAttempt(MusicSource source, PlayResolver resolver, long startedNanos, String outcome,
            Throwable error) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        String errorType = error == null ? "none" : error.getClass().getSimpleName();
        log.info("Music resolver stage source={} resolver={} outcome={} elapsedMs={} errorType={}",
                source.getValue(), resolver.value, outcome, elapsedMillis, errorType);
    }

    private void logPlayResolution(MusicSource source, PlaybackQualityRequest quality, String outcome,
            long startedNanos, boolean cacheHit, Throwable error) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        String errorType = error == null ? "none" : error.getClass().getSimpleName();
        boolean busy = error instanceof MusicBusinessException
                && ((MusicBusinessException) error).getErrorCode() == MusicErrorCode.SERVICE_BUSY;
        metrics.cache(source.getValue(), "play", cacheHit);
        metrics.record(source.getValue(), "play", busy ? "rejected" : error != null ? "failure"
                : cacheHit ? "cache_hit" : "success", startedNanos);
        if (busy) metrics.rejected(source.getValue(), "play");
        log.info("Music play resolution source={} quality={} outcome={} cacheHit={} elapsedMs={} errorType={}",
                source.getValue(), quality.getCacheValue(), outcome, cacheHit, elapsedMillis, errorType);
    }

    public void enrichForHistory(PlayInfo info) {
        enricher.enrichForHistory(info);
    }

    private PlayInfo playWithPreferredResolver(MusicSource source, String id, PlaybackQualityRequest quality) {
        if (source == MusicSource.QISHUI) return qishuiParse.play(id, quality.getLegacyQuality());

        // Primary: TuneFree v1 unified gateway for QQ / Netease / Kuwo.
        // Legacy resolvers below stay as fallback so v1 failures never reduce availability.
        if (v1Play != null && supportsV1(source)) {
            try {
                return v1Play.play(source, id, quality.getLegacyQuality());
            } catch (MusicBusinessException ex) {
                log.debug("TuneFree v1 resolver failed for {}/{} quality={}: {}",
                        source.getValue(), id, quality.getCacheValue(), ex.getMessage());
            }
        }

        if (source == MusicSource.QQ) {
            try {
                return qq.resolvePlay(id, quality.getLegacyQuality());
            } catch (MusicBusinessException ex) {
                log.debug("Xunhuisi QQ resolver failed for {}/{} quality={}: {}",
                        source.getValue(), id, quality.getCacheValue(), ex.getMessage());
            }
        }
        if (source == MusicSource.NETEASE) {
            try {
                return chkszNetease.resolve(id, quality.getNeteaseQuality());
            } catch (MusicBusinessException ex) {
                log.debug("ChKSz NetEase resolver failed for {}/{} quality={}: {}",
                        source.getValue(), id, quality.getCacheValue(), ex.getMessage());
            }
        }
        return playWithQualityFallback(source, id, quality.getLegacyQuality());
    }

    private static boolean supportsV1(MusicSource source) {
        return source == MusicSource.QQ || source == MusicSource.NETEASE || source == MusicSource.KUWO;
    }

    private boolean acceptCachedPlayInfo(PlayInfo cached) {
        // Cache TTL already respects upstream expiry; do not probe on the request path.
        return cached != null && !isEmpty(cached.getPlayUrl());
    }

    // The retired tf-pay resolver still participates in the quality fallback sequence.
    private PlayInfo disabledTfPayPlay(MusicSource source, String id, MusicQuality quality) {
        log.debug("tf-pay resolver retired, skipped: {}/{}", source.getValue(), id);
        return null;
    }

    private PlayInfo playWithQualityFallback(MusicSource source, String id, MusicQuality requested) {
        MusicBusinessException lastNoUrl = null;
        for (MusicQuality q : degradeChainFrom(requested)) {
            MusicRequestBudget.ensureRemaining();
            try {
                PlayInfo info = disabledTfPayPlay(source, id, q);
                if (info == null) {
                    throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                            "no playable url for " + source.getValue() + ":" + id);
                }
                if (isEmpty(info.getActualQuality())) {
                    info.setActualQuality(q.getValue());
                }
                if (q != requested) {
                    log.info("Quality fallback success: {}/{} {} -> {}",
                            source.getValue(), id, requested.getValue(), q.getValue());
                }
                return info;
            } catch (MusicBusinessException ex) {
                if (ex.getErrorCode() != MusicErrorCode.NO_PLAYABLE_URL) {
                    throw ex;
                }
                lastNoUrl = ex;
                log.debug("Quality fallback {}/{} quality={} -> no url, trying lower",
                        source.getValue(), id, q.getValue());
            }
        }
        throw lastNoUrl;
    }

    private static List<MusicQuality> degradeChainFrom(MusicQuality requested) {
        for (int i = 0; i < QUALITY_DESC.length; i++) {
            if (QUALITY_DESC[i] == requested) {
                return Arrays.asList(QUALITY_DESC).subList(i, QUALITY_DESC.length);
            }
        }
        return Collections.singletonList(requested);
    }

    private PlayInfo tryFallback(MusicSource requested, String requestedId, MusicQuality quality,
            SongSearchItem meta, MusicBusinessException originalError) {
        MusicBusinessException fallbackError = originalError == null
                ? new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                "no playable url for " + requested.getValue() + ":" + requestedId)
                : originalError;

        if (fallbackError.getErrorCode() == MusicErrorCode.MISSING_UPSTREAM_TOKEN) {
            throw fallbackError;
        }

        if (meta == null || isEmpty(meta.getName())) {
            log.info("Play fallback: no song info for {}/{}, cannot cross-search.",
                    requested.getValue(), requestedId);
            throw fallbackError;
        }

        String keyword = PlayMetadataEnricher.buildFallbackKeyword(meta);

        for (MusicSource other : resolverConfig.resolveCrossSourceOrder()) {
            if (other == requested || other == MusicSource.QISHUI) continue;
            MusicRequestBudget.ensureRemaining();
            try {
                List<SongSearchItem> hits = enricher.searchOn(other, keyword, 1, 3);
                SongSearchItem pick = RecordingMatch.pick(hits, meta);
                if (pick == null) continue;

                if (v1Play == null || !supportsV1(other)) continue;
                PlayInfo alt = verifyPlayableOrThrow(other, pick.getId(),
                        v1Play.play(other, pick.getId(), quality), "cross-source resolver");
                PlayMetadataEnricher.identifyRecording(alt, other, pick.getId());
                alt.setSource(requested);
                alt.setId(requestedId);
                log.info("Play fallback success: {}/{} -> {}/{} (keyword='{}')",
                        requested.getValue(), requestedId, other.getValue(), pick.getId(), keyword);
                return alt;
            } catch (MusicBusinessException fallbackErr) {
                log.debug("Play fallback {}->{} also failed: {}",
                        requested.getValue(), other.getValue(), fallbackErr.getMessage());
            }
        }

        throw fallbackError;
    }

    private PlayInfo tryQqTextFallback(MusicSource requested, String requestedId, MusicQuality quality,
            SongSearchItem meta) {
        if (requested != MusicSource.QQ) return null;
        if (meta == null || isEmpty(meta.getName())) {
            log.info("QQ text fallback skipped for {} because song metadata is unavailable.", requestedId);
            return null;
        }

        try {
            PlayInfo info = qqTextFallback.fetchSongUrl(requestedId, quality, meta);
            PlayMetadataEnricher.fillMissingMetadata(info, meta);
            if (info != null) {
                info.setActualId(null);
                info.setLyricMatch("unverified");
            }
            enricher.logQqTextFallbackMatch(meta, info, requestedId);
            log.info("QQ text fallback success: qq/{} -> keyword='{}'",
                    requestedId, PlayMetadataEnricher.buildFallbackKeyword(meta));
            return info;
        } catch (MusicBusinessException ex) {
            log.debug("QQ text fallback failed for {}: {}", requestedId, ex.getMessage());
            return null;
        }
    }

    private PlayInfo verifyPlayableOrThrow(MusicSource requestedSource, String requestedId, PlayInfo info,
            String stage) {
        if (info == null) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "no playable url for " + requestedSource.getValue() + ":" + requestedId);
        }
        if (isEmpty(info.getPlayUrl())) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "empty play url for " + requestedSource.getValue() + ":" + requestedId);
        }
        // Let the frontend retry failed playback; CDN probes add a round trip to every parse.
        return info;
    }

    private PlayInfo verifyPlayableOrNull(MusicSource requestedSource, String requestedId, PlayInfo info,
            String stage) {
        try {
            return verifyPlayableOrThrow(requestedSource, requestedId, info, stage);
        } catch (MusicBusinessException ex) {
            if (ex.getErrorCode() != MusicErrorCode.NO_PLAYABLE_URL) {
                throw ex;
            }
            log.info("QQ play URL probe forced fallback for stage={} song={}/{}",
                    stage, requestedSource.getValue(), requestedId);
            return null;
        }
    }

    private PlayInfo copyWithFromCache(PlayInfo src) {
        PlayInfo response = copyPlayInfo(src);
        response.setFromCache(Boolean.TRUE);
        return response;
    }

    private PlayInfo copyPlayInfo(PlayInfo src) {
        PlayInfo p = new PlayInfo();
        p.setId(src.getId());
        p.setSource(src.getSource());
        p.setActualSource(src.getActualSource());
        p.setActualId(src.getActualId());
        p.setLyricMatch(src.getLyricMatch());
        p.setName(src.getName());
        p.setArtist(src.getArtist());
        p.setAlbum(src.getAlbum());
        p.setCoverUrl(src.getCoverUrl());
        p.setDurationSec(src.getDurationSec());
        p.setPlayUrl(src.getPlayUrl());
        p.setProxyPlayUrl(src.getProxyPlayUrl());
        p.setRequestedQuality(src.getRequestedQuality());
        p.setActualQuality(src.getActualQuality());
        p.setFileSize(src.getFileSize());
        p.setExpireSec(src.getExpireSec());
        p.setFromCache(src.getFromCache());
        p.setDirectUrl(src.getDirectUrl());
        p.setPlayAuth(src.getPlayAuth());
        p.setLyric(src.getLyric());
        return p;
    }

    private static String requireId(String id) {
        if (id == null || id.trim().isEmpty()) {
            throw new MusicBusinessException(MusicErrorCode.SONG_NOT_FOUND, "id is required");
        }
        return id.trim();
    }
}
