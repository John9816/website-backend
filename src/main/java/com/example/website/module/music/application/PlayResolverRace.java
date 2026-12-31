package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.application.PlayMetadataEnricher.SongMetaLookup;
import com.example.website.module.music.application.PlayResolverConfig.PlayResolver;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;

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

@Slf4j
@RequiredArgsConstructor
final class PlayResolverRace {
    private static final long PLAY_REQUEST_BUDGET_SEC = 8L;
    private static final long NETEASE_HEDGE_DELAY_MILLIS = 400L;
    private static final long LX_HEAD_START_MILLIS = 800L;

    private final PlaybackCache cache;
    private final PlayResolverAttempts attempts;
    private final PlayResolverConfig resolverConfig;
    private final PlayMetadataEnricher enricher;
    private final Executor musicResolverExecutor;
    private final long hedgeDelayMillis;
    private final Dl74520Client dl74520;
    private final LxScriptClient lxScript;

    boolean useLxPrimary(MusicSource source) {
        // NetEase excluded: both scripts fail/slow there (HYW ~6s fail, then
        // budget timeout), so primary mode only added ~9s before fallback.
        return source != MusicSource.QISHUI && source != MusicSource.NETEASE
                && lxScript != null && lxScript.isPrimary();
    }

    long requestBudgetSeconds(boolean lxPrimary) {
        long lxBudgetSec = 0L;
        if (lxPrimary) {
            // primaryTimeoutMs caps the whole script layer; plus metadata
            // wait. The built-in chain still gets its own budget after.
            lxBudgetSec = lxScript.primaryTimeoutMs() / 1000L + 5L;
        } else if (lxScript != null && lxScript.isEnabled()) {
            lxBudgetSec = 30L;
        }
        return PLAY_REQUEST_BUDGET_SEC
                + (dl74520 != null && dl74520.isEnabled() ? 5L : 0L)
                + lxBudgetSec;
    }

    PlayInfo resolve(MusicSource source, PlaybackQualityRequest quality, String sid, String key,
            boolean dlPrimary, boolean lxPrimary) {
        if (lxPrimary) {
            // Hedge race: script upstream takes 0.6-2.9s serially (single
            // Node worker, prefetch queues ahead of real plays). Give it an
            // 800ms head start, then prefer the built-in result and
            // recover the script result if that chain fails. Metadata is not awaited (scripts need the songmid;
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
                PlayInfo info = lxTask.get(LX_HEAD_START_MILLIS, TimeUnit.MILLISECONDS);
                if (info != null) {
                    cache.put(key, info);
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
                        PlayInfo info = lxTask.get(Math.max(1L, lxBudgetMs - LX_HEAD_START_MILLIS), TimeUnit.MILLISECONDS);
                        if (info != null) {
                            cache.put(key, info);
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
                    cache.put(key, info);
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
                    cache.put(key, info);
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
                cache.put(key, lastFallback);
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
            cache.put(key, lxFallback);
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
                    return attempts.attempt(resolver, source, quality, sid, meta);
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
}
