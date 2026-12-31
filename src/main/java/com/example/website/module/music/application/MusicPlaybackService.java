package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.config.OkHttpConfig;
import com.example.website.shared.concurrent.PerformanceSingleFlight;
import com.example.website.module.settings.application.SysConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class MusicPlaybackService {
    private static final long DEFAULT_HEDGE_DELAY_MILLIS = 600L;
    public static final String CFG_PLAY_RESOLVER_ORDER = "music.play.resolverOrder";
    public static final String CFG_RESOLVER_PRIMARY = "music.resolver.primary";
    public static final String DEFAULT_RESOLVER_PRIMARY = "default";
    public static final String CFG_CROSS_SOURCE_ORDER = "music.play.crossSourceOrder";
    public static final String DEFAULT_PLAY_RESOLVER_ORDER = "primary,qq_text,cross_source";
    public static final String DEFAULT_CROSS_SOURCE_ORDER = "netease,qq,kuwo";

    private final QishuiMusicClient qishui;
    private final QishuiParseClient qishuiParse;

    private final PlaybackCache cache;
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
        this.cache = new PlaybackCache(cache);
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
        PlayResolverAttempts attempts = new PlayResolverAttempts(qishuiParse, resolverConfig, enricher,
                qq, chkszNetease, qqTextFallback, v1Play);
        PlayResolverRace race = new PlayResolverRace(cache, attempts, resolverConfig, enricher,
                musicResolverExecutor, hedgeDelayMillis, dl74520, lxScript);
        boolean dlPrimary = resolverConfig.dlPrimary();
        boolean lxPrimary = race.useLxPrimary(source);
        String key = PlaybackCache.key(source, sid, quality, dlPrimary, lxPrimary);

        long requestBudgetSec = race.requestBudgetSeconds(lxPrimary);
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(requestBudgetSec, TimeUnit.SECONDS)) {
            PlayInfo hit = cache.get(key);
            if (hit != null) {
                hit.setRequestedQuality(quality.getRequestedValue());
                if (source == MusicSource.QISHUI) {
                    qishui.enrichCachedPlayback(hit);
                } else if (PlayMetadataEnricher.coreMetaMissing(hit)) {
                    enricher.enrichMetadataFromCatalog(hit, source, sid);
                    if (!PlayMetadataEnricher.coreMetaMissing(hit)) {
                        cache.put(key, hit);
                    }
                }
                urlRouter.attachProxyPlayUrl(hit);
                logPlayResolution(source, quality, "cache", startedNanos, true, null);
                return hit;
            }

            try {
                PlayInfo resolved = singleFlight.execute(key,
                        () -> {
                            PlayInfo fresh = cache.get(key);
                            if (fresh != null) {
                                fresh.setRequestedQuality(quality.getRequestedValue());
                                return fresh;
                            }
                            try (MusicLoadGuard.Lease lease = playLoad.acquire(source)) {
                                return race.resolve(source, quality, sid, key, dlPrimary, lxPrimary);
                            }
                        },
                        MusicRequestBudget.remainingNanos(), TimeUnit.NANOSECONDS);
                // A canonical quality and its legacy alias share a flight, but each
                // caller must receive its own requested value and mutable response.
                PlayInfo response = PlaybackCache.copyPlayInfo(resolved);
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

    private static String requireId(String id) {
        if (id == null || id.trim().isEmpty()) {
            throw new MusicBusinessException(MusicErrorCode.SONG_NOT_FOUND, "id is required");
        }
        return id.trim();
    }
}
