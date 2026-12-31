package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.config.OkHttpConfig;
import com.example.website.shared.concurrent.PerformanceSingleFlight;
import com.example.website.module.settings.application.SysConfigService;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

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

    private static final List<MusicSource> FALLBACK_ORDER =
            Arrays.asList(MusicSource.NETEASE, MusicSource.QQ, MusicSource.KUWO);

    private final QishuiMusicClient qishui;
    private final QishuiParseClient qishuiParse;

    private final MusicCache cache;
    private final MusicMetrics metrics;
    private final MusicLoadGuard playLoad = new MusicLoadGuard(4);
    private final SysConfigService configService;
    private final QqMusicClient qq;
    private final NeteaseMusicClient netease;
    private final KuwoMusicClient kuwo;
    private final ChkszNeteaseMusicClient chkszNetease;
    private final TuneFreePayClient tfPay;
    private final QqTextFallbackClient qqTextFallback;
    /** Optional v1 unified parse gateway; when absent (e.g. tests) legacy resolvers are used. */
    @Autowired(required = false)
    private TuneFreeV1PlayClient v1Play;
    @Autowired(required = false)
    private Dl74520Client dl74520;
    @Autowired(required = false)
    private LxScriptClient lxScript;
    // Required (not optional): if this bean/class is ever missing from the
    // deployed jar, fail startup loudly instead of silently handing raw
    // LX decrypt-proxy IP URLs to browsers (2026-12-31 regression).
    @Autowired
    private LxStreamTicket lxStreamTicket;
    private final PlayUrlVerifier playUrlVerifier;
    private final Executor musicResolverExecutor;
    private final long hedgeDelayMillis;
    private final PerformanceSingleFlight singleFlight =
            new PerformanceSingleFlight();

    @Autowired
    public MusicPlaybackService(MusicCache cache, SysConfigService configService,
            QqMusicClient qq, NeteaseMusicClient netease, KuwoMusicClient kuwo,
            ChkszNeteaseMusicClient chkszNetease, TuneFreePayClient tfPay,
            QqTextFallbackClient qqTextFallback, PlayUrlVerifier playUrlVerifier,
            @Qualifier(OkHttpConfig.EXECUTOR_MUSIC_RESOLVER) Executor musicResolverExecutor,
            MusicMetrics metrics, QishuiMusicClient qishui, QishuiParseClient qishuiParse) {
        this(cache, configService, qq, netease, kuwo, chkszNetease, tfPay, qqTextFallback,
                playUrlVerifier, musicResolverExecutor, DEFAULT_HEDGE_DELAY_MILLIS, metrics, qishui, qishuiParse);
    }

    MusicPlaybackService(MusicCache cache, SysConfigService configService,
            QqMusicClient qq, NeteaseMusicClient netease, KuwoMusicClient kuwo,
            ChkszNeteaseMusicClient chkszNetease, TuneFreePayClient tfPay,
            QqTextFallbackClient qqTextFallback, PlayUrlVerifier playUrlVerifier,
            Executor musicResolverExecutor, long hedgeDelayMillis,
            MusicMetrics metrics, QishuiMusicClient qishui, QishuiParseClient qishuiParse) {
        this.metrics = metrics;
        this.cache = cache;
        this.configService = configService;
        this.qq = qq;
        this.netease = netease;
        this.kuwo = kuwo;
        this.chkszNetease = chkszNetease;
        this.tfPay = tfPay;
        this.qqTextFallback = qqTextFallback;
        this.playUrlVerifier = playUrlVerifier;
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
        boolean dlPrimary = "dl74520".equalsIgnoreCase(
                configuredValue(CFG_RESOLVER_PRIMARY, DEFAULT_RESOLVER_PRIMARY));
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
            if (cached != null && acceptCachedPlayInfo(key, source, sid, cached)) {
                PlayInfo response = copyWithFromCache(cached);
                response.setRequestedQuality(quality.getRequestedValue());
                if (source == MusicSource.QISHUI) qishui.enrichCachedPlayback(response);
                if (coreMetaMissing(response)) {
                    enrichMetadataFromCatalog(response, source, sid);
                    if (!coreMetaMissing(response)) {
                        PlayInfo clean = copyPlayInfo(response);
                        clean.setFromCache(null);
                        clean.setProxyPlayUrl(null);
                        cachePlayInfo(key, clean);
                    }
                }
                attachProxyPlayUrl(response); // direct CDN primary; proxy URL as client fallback (cache stays absolute)
                logPlayResolution(source, quality, "cache", startedNanos, true, null);
                return response;
            }

            try {
                PlayInfo resolved = singleFlight.execute(key,
                        () -> {
                            PlayInfo fresh = cache.get(key, PlayInfo.class);
                            if (fresh != null && acceptCachedPlayInfo(key, source, sid, fresh)) {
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
                if (source == MusicSource.QISHUI) qishui.enrichCachedPlayback(response);
                if (source == MusicSource.QISHUI) {
                    enrichMetadataFromCatalog(response, source, sid);
                }
                attachProxyPlayUrl(response); // direct CDN primary; proxy URL as client fallback (cache stays absolute)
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

    private PlayInfo resolvePlay(MusicSource source,
                                 PlaybackQualityRequest quality,
                                 String sid,
                                 String key,
                                 boolean dlPrimary,
                                 boolean lxPrimary) {
        if (lxPrimary) {
            // Hedge race: script upstream takes 0.6-2.9s serially (single
            // Node worker, prefetch queues ahead of real plays). Give it an
            // 800ms head start, then race the built-in chain; first success
            // wins. Metadata is not awaited (scripts need the songmid;
            // catalog lookup added ~270ms to every play).
            long lxBudgetMs = Math.min(lxScript.primaryTimeoutMs(), 4_000L);
            long lxDeadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lxBudgetMs + 3_000L));
            SongMetaLookup lxMeta = new SongMetaLookup(source, sid);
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
                    try {
                        PlayInfo info = lxTask.get(Math.max(1L, lxBudgetMs - 800L), TimeUnit.MILLISECONDS);
                        if (info != null) {
                            cachePlayInfo(key, info);
                            return info;
                        }
                    } catch (Exception ignored) {
                        // fall through to built-in error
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

    private PlayInfo resolveBuiltIn(MusicSource source,
                                    PlaybackQualityRequest quality,
                                    String sid,
                                    String key,
                                    boolean dlPrimary,
                                    boolean lxPrimary) {
        if (dlPrimary && source != MusicSource.QISHUI && dl74520 != null && dl74520.isEnabled()) {
            long dlDeadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5L));
            SongMetaLookup dlMeta = new SongMetaLookup(source, sid);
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
        List<PlayResolver> resolvers = applicableResolvers(source, resolvePlayResolverOrder());
        if (resolvers.isEmpty()) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "no playback resolver configured for " + source.getValue());
        }

        long deadlineNanos = Math.min(MusicRequestBudget.deadlineNanos(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(PLAY_REQUEST_BUDGET_SEC));
        SongMetaLookup meta = new SongMetaLookup(source, sid);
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
                    if (metaMissing(info)) fillMissingMetadata(info, meta.get(600L));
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
                    ? fetchSongInfoOn(source, sid) : meta.get();
            PlayInfo info = dl74520.resolve(source, sid, metadata, quality.getRequestedValue());
            if (info != null) {
                info.setRequestedQuality(quality.getRequestedValue());
                fillMissingMetadata(info, metadata);
            }
            return info;
        } catch (RuntimeException ignored) {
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
                fillMissingMetadata(info, meta.getIfReady());
            }
            return info;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void submitResolver(ExecutorCompletionService<PlayInfo> completions,
                                Map<Future<PlayInfo>, ActiveResolver> active,
                                PlayResolver resolver,
                                MusicSource source,
                                PlaybackQualityRequest quality,
                                String sid,
                                SongMetaLookup meta,
                                long deadlineNanos) {
        MusicRequestBudget.CallGroup calls = new MusicRequestBudget.CallGroup();
        try {
            Future<PlayInfo> future = completions.submit(() -> {
                try (MusicRequestBudget.Scope ignored = MusicRequestBudget.useDeadline(deadlineNanos, calls)) {
                    return attemptResolver(resolver, source, quality, sid, meta);
                }
            });
            active.put(future, new ActiveResolver(resolver, calls));
        } catch (RuntimeException ex) {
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

    private PlayInfo attemptResolver(PlayResolver resolver,
                                     MusicSource source,
                                     PlaybackQualityRequest quality,
                                     String sid,
                                     SongMetaLookup meta) {
        long startedNanos = System.nanoTime();
        try {
            MusicRequestBudget.ensureRemaining();
            PlayInfo info;
            switch (resolver) {
                case PRIMARY:
                    info = verifyPlayableOrThrow(source, sid,
                            playWithPreferredResolver(source, sid, quality), "primary resolver");
                    identifyRecording(info, source, sid);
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

    private static List<PlayResolver> applicableResolvers(MusicSource source, List<PlayResolver> configured) {
        if (source == MusicSource.QISHUI) return configured.contains(PlayResolver.PRIMARY)
                ? Collections.singletonList(PlayResolver.PRIMARY) : Collections.emptyList();
        if (source == MusicSource.QQ) return configured;
        List<PlayResolver> filtered = new ArrayList<>();
        for (PlayResolver resolver : configured) {
            if (resolver != PlayResolver.QQ_TEXT) filtered.add(resolver);
        }
        return filtered;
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
        // Store a copy: callers mutate the returned PlayInfo in
        // attachProxyPlayUrl (ticket/proxy rewriting); the cache must keep
        // the original absolute upstream URL so every cache hit re-runs
        // the same ticket/proxy分流 on a fresh copy.
        PlayInfo stored = copyPlayInfo(info);
        stored.setFromCache(null);
        stored.setProxyPlayUrl(null);
        cache.put(key, stored, ttlSeconds);
    }

    private void logResolverAttempt(MusicSource source,
                                    PlayResolver resolver,
                                    long startedNanos,
                                    String outcome,
                                    Throwable error) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        String errorType = error == null ? "none" : error.getClass().getSimpleName();
        log.info("Music resolver stage source={} resolver={} outcome={} elapsedMs={} errorType={}",
                source.getValue(), resolver.value, outcome, elapsedMillis, errorType);
    }

    private void logPlayResolution(MusicSource source,
                                   PlaybackQualityRequest quality,
                                   String outcome,
                                   long startedNanos,
                                   boolean cacheHit,
                                   Throwable error) {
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

    private final class SongMetaLookup {
        private final MusicSource source;
        private final String id;
        private Future<SongSearchItem> future;
        private MusicRequestBudget.CallGroup calls;

        private SongMetaLookup(MusicSource source, String id) {
            this.source = source;
            this.id = id;
        }

        private void start(long deadlineNanos) {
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

        private SongSearchItem getIfReady() {
            return future != null && future.isDone() ? get() : null;
        }

        private SongSearchItem get(long timeoutMillis) {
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

        private SongSearchItem get() {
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

        private void cancel() {
            if (calls != null) calls.cancel();
            if (future != null) future.cancel(true);
        }
    }

    private PlayInfo playWithPreferredResolver(MusicSource source,
                                               String id,
                                               PlaybackQualityRequest quality) {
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

    private boolean acceptCachedPlayInfo(String key, MusicSource requestedSource, String requestedId, PlayInfo cached) {
        // Cache TTL already respects upstream expiry; do not probe on the request path.
        return cached != null && !isEmpty(cached.getPlayUrl());
    }

    /**
     * tf-pay resolver retired. The old tf-pay.sayqz.com / ums.sayqz.com endpoints
     * have expired certificates and are no longer used at runtime. Keep the field
     * injected for constructor/test compatibility, but skip every runtime call.
     */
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

    private PlayInfo tryFallback(MusicSource requested,
                                 String requestedId,
                                 MusicQuality quality,
                                 SongSearchItem meta,
                                 MusicBusinessException originalError) {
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

        String keyword = isEmpty(meta.getArtist())
                ? meta.getName()
                : meta.getName() + " " + meta.getArtist();

        for (MusicSource other : resolveCrossSourceOrder()) {
            if (other == requested || other == MusicSource.QISHUI) continue;
            MusicRequestBudget.ensureRemaining();
            try {
                List<SongSearchItem> hits = searchOn(other, keyword, 1, 3);
                SongSearchItem pick = RecordingMatch.pick(hits, meta);
                if (pick == null) continue;

                PlayInfo alt = disabledTfPayPlay(other, pick.getId(), quality);
                if (alt == null) {
                    throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                            "no playable url for " + other.getValue() + ":" + pick.getId());
                }
                identifyRecording(alt, other, pick.getId());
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

    private PlayInfo tryQqTextFallback(MusicSource requested,
                                       String requestedId,
                                       MusicQuality quality,
                                       SongSearchItem meta) {
        if (requested != MusicSource.QQ) return null;
        if (meta == null || isEmpty(meta.getName())) {
            log.info("QQ text fallback skipped for {} because song metadata is unavailable.", requestedId);
            return null;
        }

        try {
            PlayInfo info = qqTextFallback.fetchSongUrl(requestedId, quality, meta);
            fillMissingMetadata(info, meta);
            if (info != null) {
                info.setActualId(null);
                info.setLyricMatch("unverified");
            }
            logQqTextFallbackMatch(meta, info, requestedId);
            log.info("QQ text fallback success: qq/{} -> keyword='{}'",
                    requestedId, buildFallbackKeyword(meta));
            return info;
        } catch (MusicBusinessException ex) {
            log.debug("QQ text fallback failed for {}: {}", requestedId, ex.getMessage());
            return null;
        }
    }

    private PlayInfo verifyPlayableOrThrow(MusicSource requestedSource,
                                           String requestedId,
                                           PlayInfo info,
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

    private PlayInfo verifyPlayableOrNull(MusicSource requestedSource,
                                          String requestedId,
                                          PlayInfo info,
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

    private List<SongSearchItem> searchOn(MusicSource source, String keyword, int page, int pageSize) {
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

    private static void identifyRecording(PlayInfo info, MusicSource source, String id) {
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

    /**
     * Decide whether a resolved play URL should be Range-probed before it is handed
     * to the browser. This is the server-side counterpart of ios.25pan.com's
     * "probe before play" mechanism: a dead direct link is detected here and the
     * hedge/fallback resolver picks another source, so the listener never sees a
     * stalled <audio> element.
     *
     * <p>Scope is deliberately limited to the three remote "plaintext" catalogs and
     * their known CDN hosts. Two hard exclusions protect correctness and security:
     * <ul>
     *   <li>Qishui is never probed — its playUrl is a same-origin stream path; a
     *       probe would trigger a full download + CENC decrypt on the server.</li>
     *   <li>Private/loopback/link-local hosts are rejected so a compromised upstream
     *       cannot turn this into an SSRF primitive (the probe runs inside our network).</li>
     * </ul>
     */
    boolean shouldVerifyRemotePlayUrl(PlayInfo info) {
        if (info == null || isEmpty(info.getPlayUrl())) return false;
        MusicSource effective = info.getActualSource() != null
                ? info.getActualSource() : info.getSource();
        // Qishui uses a local stream (or an encrypted directUrl handled client-side);
        // probing it would force a full server-side decrypt and is never meaningful.
        if (effective == null || effective == MusicSource.QISHUI) return false;
        // Only remote plaintext sources produce an absolute http(s) CDN URL worth probing.
        if (effective != MusicSource.QQ && effective != MusicSource.NETEASE
                && effective != MusicSource.KUWO) {
            return false;
        }
        HttpUrl url = HttpUrl.parse(info.getPlayUrl());
        if (url == null) return false;
        String scheme = url.scheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        String host = url.host().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || isPrivateOrLocalHost(host)) return false;
        return isKnownCdnHost(host);
    }

    /** Hosts we know serve the plaintext catalogs. Whitelisting keeps the probe bounded. */
    private static boolean isKnownCdnHost(String host) {
        return host.equals("wx.music.tc.qq.com")
                || host.endsWith(".tc.qq.com")
                || host.endsWith(".qqmusic.qq.com")
                || host.endsWith(".music.126.net")
                || host.equals("music.126.net")
                || host.endsWith(".kuwo.cn")
                || host.equals("kuwo.cn");
    }

    /**
     * Mirror of DEFAULT_MEDIA_PROXY_ALLOWED_HOSTS in server/ecs-server.mjs:
     * hosts the /_media proxy will relay. Anything else (bare IPs, unknown
     * decrypt proxies from LX scripts) must go through the ticket stream,
     * because the proxy would 403 it. Keep the two lists in sync.
     */
    private static boolean isMediaProxyAllowedHost(String host) {
        String[] allowed = {
                "kuwo.cn", "tunefree.sayqz.com", "wx.music.tc.qq.com",
                "music.126.net", "74520.xyz", "gtimg.cn", "qq.com",
                "126.net", "163.com", "douyinpic.com", "byteimg.com",
                "pstatp.com",
        };
        for (String suffix : allowed) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) return true;
        }
        return false;
    }

    /** Reject loopback, private, link-local and metadata hosts to prevent SSRF. */
    private static boolean isPrivateOrLocalHost(String host) {
        if (host.equals("localhost") || host.endsWith(".localhost")
                || host.equals("::1") || host.endsWith(".local") || host.endsWith(".internal")) {
            return true;
        }
        // IPv4 literal (OkHttp normalises IPv6 literals to bracketed form, handled above).
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            try {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 10 || a == 127 || a == 0 || a >= 224) return true;       // private/loopback/reserved/multicast
                if (a == 169 && b == 254) return true;                             // link-local / cloud metadata
                if (a == 172 && b >= 16 && b <= 31) return true;                   // private
                if (a == 192 && b == 168) return true;                             // private
                if (a == 100 && b >= 64 && b <= 127) return true;                  // CGNAT
            } catch (NumberFormatException ignored) {
                // Not a dotted IPv4 literal; continue with hostname checks.
            }
        }
        return false;
    }

    /**
     * Audio goes direct from the upstream CDN to the browser by default: relaying every
     * byte through this ECS (3 Mbps uplink) made playback stutter as soon as more than
     * one listener streamed FLAC. Corporate/restricted networks may still block the
     * third-party CDNs, so we also hand the client a same-origin media-proxy URL
     * (/_media?url=..., served by the ECS Node server, which follows redirects and
     * relays Range requests) in {@code proxyPlayUrl}; the client switches to it only
     * when direct playback errors or stalls. Applied only to the response handed to
     * the client — the cache keeps the original absolute URL so probes/TTL stay correct.
     */
    private PlayInfo attachProxyPlayUrl(PlayInfo info) {
        if (info == null) return info;
        String url = info.getPlayUrl();
        if (isEmpty(url)) return info;
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) return info; // already relative (proxy or same-origin stream)
        String scheme = parsed.scheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return info;
        String host = parsed.host().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || isPrivateOrLocalHost(host)) return info;
        // Only external plaintext sources need proxying; Qishui uses a same-origin stream
        // path or a client-decrypted directUrl and must stay untouched.
        MusicSource effective = info.getActualSource() != null
                ? info.getActualSource() : info.getSource();
        if (effective != MusicSource.QQ && effective != MusicSource.NETEASE
                && effective != MusicSource.KUWO) {
            return info;
        }
        if (isMediaProxyAllowedHost(host)) {
            info.setProxyPlayUrl("/_media?url=" + URLEncoder.encode(url, StandardCharsets.UTF_8));
            return info;
        }
        // LX script resolvers return decrypt-proxy URLs on bare IP / unknown
        // hosts: browsers reject them (cert mismatch) and the /_media proxy
        // whitelist 403s them, so playback died despite successful resolution.
        // Hand out a same-origin signed ticket stream instead and keep the
        // upstream URL server-side. Only these URLs relay through our egress;
        // known CDNs above stay direct.
        if (lxStreamTicket != null) {
            info.setPlayUrl("/api/public/music/lx/stream?ticket=" + lxStreamTicket.issue(url));
            info.setProxyPlayUrl(null);
        }
        return info;
    }

    private SongSearchItem ensureMeta(MusicSource source, String id, SongSearchItem current) {
        return current != null ? current : fetchSongInfoOn(source, id);
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static boolean metaMissing(PlayInfo info) {
        if (info == null) return false;
        return isEmpty(info.getName()) || isEmpty(info.getArtist())
                || isEmpty(info.getCoverUrl()) || info.getDurationSec() == null
                || isEmpty(info.getAlbum());
    }

    /**
     * The v1 play-URL gateway never returns track metadata, so /play responses and
     * recorded playback history would otherwise show the raw song id as the title.
     * Fill missing fields from the song catalog. This runs on the request thread
     * after resolution (hedge cancellation is done), inside its own request budget
     * scope so a slow catalog lookup can never consume the play resolution budget,
     * and degrades silently — playback never depends on metadata being available.
     */
    private void enrichMetadataFromCatalog(PlayInfo info, MusicSource source, String sid) {
        if (!metaMissing(info)) return;
        try {
            fillMissingMetadata(info, fetchSongInfoOn(source, sid));
        } catch (RuntimeException ex) {
            log.debug("Song metadata enrichment skipped for {}/{}: {}",
                    source.getValue(), sid, ex.getMessage());
        }
    }

    private static boolean coreMetaMissing(PlayInfo info) {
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

    private static void fillMissingMetadata(PlayInfo info, SongSearchItem meta) {
        if (info == null || meta == null) return;
        if (isEmpty(info.getName())) info.setName(meta.getName());
        if (isEmpty(info.getArtist())) info.setArtist(meta.getArtist());
        if (isEmpty(info.getAlbum())) info.setAlbum(meta.getAlbum());
        if (isEmpty(info.getCoverUrl())) info.setCoverUrl(meta.getCoverUrl());
        if (info.getDurationSec() == null) info.setDurationSec(meta.getDurationSec());
    }

    private void logQqTextFallbackMatch(SongSearchItem requestedMeta, PlayInfo resolvedInfo, String requestedId) {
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

    private static String buildFallbackKeyword(SongSearchItem meta) {
        if (meta == null || isEmpty(meta.getName())) return "";
        if (isEmpty(meta.getArtist())) return meta.getName();
        return meta.getName() + " " + meta.getArtist();
    }

    private List<PlayResolver> resolvePlayResolverOrder() {
        String configured = configuredValue(CFG_PLAY_RESOLVER_ORDER, DEFAULT_PLAY_RESOLVER_ORDER);
        List<PlayResolver> parsed = new ArrayList<>();
        for (String token : configured.split("[,\\r\\n]+")) {
            PlayResolver resolver = PlayResolver.of(token);
            if (resolver != null && !parsed.contains(resolver)) {
                parsed.add(resolver);
            }
        }
        if (parsed.isEmpty()) {
            log.warn("Invalid {}, falling back to default: {}", CFG_PLAY_RESOLVER_ORDER, DEFAULT_PLAY_RESOLVER_ORDER);
            return PlayResolver.DEFAULT_ORDER;
        }
        return parsed;
    }

    private List<MusicSource> resolveCrossSourceOrder() {
        String configured = configuredValue(CFG_CROSS_SOURCE_ORDER, DEFAULT_CROSS_SOURCE_ORDER);
        List<MusicSource> parsed = new ArrayList<>();
        for (String token : configured.split("[,\\r\\n]+")) {
            try {
                MusicSource source = MusicSource.of(token.trim());
                if (!parsed.contains(source)) {
                    parsed.add(source);
                }
            } catch (MusicBusinessException ignored) {
                // Ignore unknown admin-configured sources and fall back below if nothing valid remains.
            }
        }
        if (parsed.isEmpty()) {
            log.warn("Invalid {}, falling back to default: {}", CFG_CROSS_SOURCE_ORDER, DEFAULT_CROSS_SOURCE_ORDER);
            return FALLBACK_ORDER;
        }
        return parsed;
    }

    private String configuredValue(String key, String fallback) {
        try {
            return configService.getValue(key)
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .orElse(fallback);
        } catch (RuntimeException ex) {
            log.warn("Failed to read {}, using default: {}", key, fallback);
            return fallback;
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

    private enum PlayResolver {
        PRIMARY("primary"),
        QQ_TEXT("qq_text"),
        CROSS_SOURCE("cross_source");

        static final List<PlayResolver> DEFAULT_ORDER =
                Collections.unmodifiableList(Arrays.asList(PRIMARY, QQ_TEXT, CROSS_SOURCE));

        private final String value;

        PlayResolver(String value) {
            this.value = value;
        }

        static PlayResolver of(String raw) {
            if (raw == null) return null;
            String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            for (PlayResolver resolver : values()) {
                if (resolver.value.equals(normalized)) {
                    return resolver;
                }
            }
            return null;
        }
    }
}
