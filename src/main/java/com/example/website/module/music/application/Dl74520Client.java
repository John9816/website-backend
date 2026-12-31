package com.example.website.module.music.application;

import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Optional OpenSubsonic resolver; priority is configured by music.resolver.primary. */
@Component
public class Dl74520Client {
    private static final String BASE_URL = "https://dl.74520.xyz/rest/";
    public static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 13) Symfonium/1.0";
    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final Dl74520StreamTicket tickets;
    private final String token;
    private final String user;

    public Dl74520Client(@Qualifier(OkHttpConfig.CLIENT_MUSIC_THIRD_PARTY) OkHttpClient client,
                         ObjectMapper mapper, Dl74520StreamTicket tickets) {
        this.client = client;
        this.mapper = mapper;
        this.tickets = tickets;
        this.token = System.getenv("DL74520_TOKEN");
        String configuredUser = System.getenv("DL74520_USER");
        this.user = configuredUser == null || configuredUser.trim().isEmpty()
                ? "John9816" : configuredUser.trim();
    }

    public boolean isEnabled() {
        return token != null && !token.trim().isEmpty();
    }

    public PlayInfo resolve(MusicSource source, String requestedId, SongSearchItem metadata, String quality) {
        if (!isEnabled() || metadata == null || normalize(metadata.getName()).isEmpty()) return null;
        try {
            String keyword = metadata.getName().trim();
            if (metadata.getArtist() != null && !metadata.getArtist().trim().isEmpty()) {
                keyword += " " + metadata.getArtist().trim();
            }
            HttpUrl searchUrl = endpoint("search3.view")
                    .addQueryParameter("f", "json")
                    .addQueryParameter("query", keyword)
                    .addQueryParameter("songCount", "5").build();
            Request request = new Request.Builder().url(searchUrl)
                    .header("User-Agent", USER_AGENT).get().build();
            Call call = client.newCall(request);
            MusicRequestBudget.constrain(call, 5, TimeUnit.SECONDS);
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null) return null;
                JsonNode root = mapper.readTree(response.body().string()).path("subsonic-response");
                if (!"ok".equals(root.path("status").asText())) return null;
                JsonNode songs = root.path("searchResult3").path("song");
                if (!songs.isArray()) return null;
                JsonNode best = null;
                double bestScore = -1;
                for (JsonNode song : songs) {
                    if (song.path("id").asText().trim().isEmpty()
                            || song.path("title").asText().trim().isEmpty()) continue;
                    double score = similarity(metadata.getName(), song.path("title").asText())
                            + similarity(metadata.getArtist(), song.path("artist").asText());
                    if (score > bestScore) {
                        best = song;
                        bestScore = score;
                    }
                }
                if (best == null || similarity(metadata.getName(), best.path("title").asText()) < 0.8) {
                    return null;
                }
                double requestedDuration = metadata.getDurationMs() != null && metadata.getDurationMs() > 0
                        ? metadata.getDurationMs() / 1000.0
                        : metadata.getDurationSec() == null ? 0 : metadata.getDurationSec();
                double matchedDuration = best.path("duration").asDouble(0);
                if (requestedDuration > 0 && matchedDuration > 0
                        && Math.abs(requestedDuration - matchedDuration) > 5) return null;
                PlayInfo info = new PlayInfo();
                info.setSource(source);
                info.setId(requestedId);
                info.setLyricMatch("unverified");
                info.setName(best.path("title").asText());
                info.setArtist(best.path("artist").asText());
                if (best.path("duration").canConvertToInt()) {
                    info.setDurationSec(best.path("duration").asInt());
                }
                String streamQuality = normalizeStreamQuality(quality);
                info.setPlayUrl("/api/public/music/dl/stream?ticket="
                        + tickets.issue(best.path("id").asText(), streamQuality));
                info.setExpireSec(1200);
                info.setActualQuality(quality);
                return info;
            }
        } catch (Exception ignored) {
            // This resolver is optional. A failed lookup or ticket leaves the next resolver available.
            return null;
        }
    }

    /** Only the server-side stream controller uses this credential-bearing URL. */
    public HttpUrl streamUrl(String songId, String quality) {
        if (!isEnabled()) throw new IllegalStateException("dl74520 is disabled");
        HttpUrl.Builder stream = endpoint("stream.view").addQueryParameter("id", songId);
        if ("128".equals(quality) || "320".equals(quality)) {
            stream.addQueryParameter("maxBitRate", quality);
        } else if ("flac".equals(quality)) {
            stream.addQueryParameter("format", "flac");
        } else if (!"original".equals(quality)) {
            throw new IllegalArgumentException("invalid dl stream quality");
        }
        return stream.build();
    }

    private static String normalizeStreamQuality(String quality) {
        String q = quality == null ? "" : quality.toLowerCase(Locale.ROOT);
        if (q.contains("128")) return "128";
        if (q.contains("320")) return "320";
        if (q.contains("flac") || q.contains("lossless") || q.contains("sq")) return "flac";
        return "original";
    }

    private HttpUrl.Builder endpoint(String name) {
        return HttpUrl.parse(BASE_URL + name).newBuilder()
                .addQueryParameter("u", user).addQueryParameter("p", token)
                .addQueryParameter("v", "1.16.1").addQueryParameter("c", "Symfonium");
    }

    private static String normalize(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]+", "");
    }

    private static double similarity(String left, String right) {
        String a = normalize(left);
        String b = normalize(right);
        if (a.isEmpty() || b.isEmpty()) return 0;
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            previous = current;
        }
        return 1.0 - (double) previous[b.length()] / Math.max(a.length(), b.length());
    }
}
