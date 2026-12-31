package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.settings.application.SysConfigService;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static com.example.website.module.music.application.MusicPlaybackService.CFG_PLAY_RESOLVER_ORDER;
import static com.example.website.module.music.application.MusicPlaybackService.CFG_RESOLVER_PRIMARY;
import static com.example.website.module.music.application.MusicPlaybackService.DEFAULT_RESOLVER_PRIMARY;
import static com.example.website.module.music.application.MusicPlaybackService.CFG_CROSS_SOURCE_ORDER;
import static com.example.website.module.music.application.MusicPlaybackService.DEFAULT_PLAY_RESOLVER_ORDER;
import static com.example.website.module.music.application.MusicPlaybackService.DEFAULT_CROSS_SOURCE_ORDER;

/** Read resolver settings per request so sys_config changes take effect immediately. */
@Slf4j
final class PlayResolverConfig {
    private static final List<MusicSource> FALLBACK_ORDER =
            Arrays.asList(MusicSource.NETEASE, MusicSource.QQ, MusicSource.KUWO);

    private final SysConfigService configService;

    PlayResolverConfig(SysConfigService configService) {
        this.configService = configService;
    }

    boolean dlPrimary() {
        return "dl74520".equalsIgnoreCase(configuredValue(CFG_RESOLVER_PRIMARY, DEFAULT_RESOLVER_PRIMARY));
    }

    List<PlayResolver> applicableResolvers(MusicSource source) {
        List<PlayResolver> configured = resolvePlayResolverOrder();
        if (source == MusicSource.QISHUI) return configured.contains(PlayResolver.PRIMARY)
                ? Collections.singletonList(PlayResolver.PRIMARY) : Collections.emptyList();
        if (source == MusicSource.QQ) return configured;
        List<PlayResolver> filtered = new ArrayList<>();
        for (PlayResolver resolver : configured) {
            if (resolver != PlayResolver.QQ_TEXT) filtered.add(resolver);
        }
        return filtered;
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

    List<MusicSource> resolveCrossSourceOrder() {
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

    enum PlayResolver {
        PRIMARY("primary"),
        QQ_TEXT("qq_text"),
        CROSS_SOURCE("cross_source");

        static final List<PlayResolver> DEFAULT_ORDER =
                Collections.unmodifiableList(Arrays.asList(PRIMARY, QQ_TEXT, CROSS_SOURCE));

        final String value;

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
