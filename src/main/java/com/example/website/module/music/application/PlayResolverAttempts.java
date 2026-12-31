package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.application.PlayMetadataEnricher.SongMetaLookup;
import com.example.website.module.music.application.PlayResolverConfig.PlayResolver;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.example.website.module.music.application.PlayMetadataEnricher.isEmpty;

@Slf4j
@RequiredArgsConstructor
final class PlayResolverAttempts {
    private static final MusicQuality[] QUALITY_DESC = {
            MusicQuality.FLAC24,
            MusicQuality.FLAC,
            MusicQuality.K320,
            MusicQuality.K128,
    };

    private final QishuiParseClient qishuiParse;
    private final PlayResolverConfig resolverConfig;
    private final PlayMetadataEnricher enricher;
    private final QqMusicClient qq;
    private final ChkszNeteaseMusicClient chkszNetease;
    private final QqTextFallbackClient qqTextFallback;
    private final TuneFreeV1PlayClient v1Play;

    PlayInfo attempt(PlayResolver resolver, MusicSource source, PlaybackQualityRequest quality,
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
                    info = resolveCrossSource(source, sid, quality.getLegacyQuality(), meta.get());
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

    private void logResolverAttempt(MusicSource source, PlayResolver resolver, long startedNanos, String outcome,
            Throwable error) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        String errorType = error == null ? "none" : error.getClass().getSimpleName();
        log.info("Music resolver stage source={} resolver={} outcome={} elapsedMs={} errorType={}",
                source.getValue(), resolver.value, outcome, elapsedMillis, errorType);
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

    private PlayInfo resolveCrossSource(MusicSource requested, String requestedId, MusicQuality quality,
            SongSearchItem meta) {
        MusicBusinessException fallbackError = new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                "no playable url for " + requested.getValue() + ":" + requestedId);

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
}
