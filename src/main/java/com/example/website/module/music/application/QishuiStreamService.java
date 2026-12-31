package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.application.QishuiPlaybackClient.ParseResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Serves plain, browser-playable Qishui audio by composing the whole TuneFree v1 chain:
 * obtain an access token, call {@code /v1/parse}, download the CENC-encrypted MP4, decrypt it
 * in-process, and cache the plain bytes.
 *
 * <p>The upstream play URL is never handed to the browser: it is short-lived, on a foreign host
 * (CORS), and encrypted. Instead {@link QishuiParseClient} returns a signed local stream URL,
 * and this service produces the bytes behind it.
 *
 * <p>First-play latency used to be dominated by waiting for the whole encrypted track to
 * arrive before a single byte could be returned. The upstream MP4 is faststart (ftyp + moov
 * at the head, ~90 KB here), and CENC uses AES-CTR with a per-sample IV, so a load now runs on a
 * background task that downloads, decrypts sample-by-sample and writes the plain file as it
 * goes. As soon as the header is written the request thread returns an {@link AudioFile}
 * handle; {@link AudioFile#writeRange} waits only for the specific bytes it needs. Range reads
 * are still positional {@code FileChannel} reads, so no track is ever materialised whole in the
 * 768 MB heap. Concurrent requests for one key share a single load task.
 *
 * <p>Anything that breaks the faststart assumption (moov at the tail, unknown Content-Length,
 * oversized header, I/O error) falls back to the original whole-track download + one-shot
 * decrypt. Disk-caching-disabled deployments keep the original in-memory behaviour.
 */
@Slf4j
@Service
public class QishuiStreamService implements DisposableBean {

    private static final long DISK_CACHE_MAX_BYTES = 1024L * 1024 * 1024;
    private static final long CACHE_TTL_SEC = 1100L;

    private final QishuiPlaybackClient playback;
    private final Cache<String, AudioFile> plainCache;
    private final QishuiDiskCache diskCache;
    private final ConcurrentHashMap<String, QishuiLoadTask> loads = new ConcurrentHashMap<>();
    private final ExecutorService loaders = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "qishui-stream-loader");
        t.setDaemon(true);
        return t;
    });

    public QishuiStreamService(
            TuneFreeV1AuthService auth,
            @Qualifier(OkHttpConfig.CLIENT_MUSIC_THIRD_PARTY) OkHttpClient baseClient,
            ObjectMapper mapper,
            @Value("${app.music.qishui.cache-dir:/opt/website/cache/qishui-audio}") String cacheDir) {
        OkHttpClient http = baseClient.newBuilder()
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build();
        this.playback = new QishuiPlaybackClient(auth, http, mapper);
        this.diskCache = new QishuiDiskCache(cacheDir, DISK_CACHE_MAX_BYTES, CACHE_TTL_SEC);
        this.plainCache = Caffeine.newBuilder()
                .maximumSize(256)
                .expireAfterWrite(Duration.ofSeconds(CACHE_TTL_SEC))
                .build();
    }

    @Override
    public void destroy() {
        loaders.shutdownNow();
    }

    /**
     * Returns a handle to the decrypted track. A cache hit is a complete on-disk file; a miss
     * starts a single streaming load and returns as soon as the MP4 header is on disk.
     */
    public AudioFile open(String trackId, String quality) {
        String key = cacheKey(trackId, quality);

        AudioFile cached = plainCache.getIfPresent(key);
        if (cached != null && cached.isValid()) {
            return cached;
        }
        if (cached != null) {
            // The disk entry was evicted/trimmed while the handle stayed cached: force a reload.
            plainCache.invalidate(key);
        }

        if (!diskCache.isEnabled()) {
            // Preserve the original in-memory behaviour when there is no writable cache dir.
            byte[] plain = resolvePlaintext(trackId, quality);
            return new AudioFile(null, plain, plain.length);
        }

        Path disk = diskCache.resolve(key);
        if (disk != null) {
            try {
                AudioFile hit = new AudioFile(disk, null, Files.size(disk));
                plainCache.put(key, hit);
                return hit;
            } catch (IOException e) {
                log.warn("Qishui disk cache stat failed key={}: {}", key, e.toString());
            }
        }

        QishuiLoadTask mine = new QishuiLoadTask(key, trackId, quality, playback, diskCache,
                this::onLoadFinished);
        QishuiLoadTask task = loads.putIfAbsent(key, mine);
        if (task == null) {
            task = mine;
            loaders.execute(mine);
        }
        try {
            task.awaitHeader();
        } catch (IOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "Qishui audio header not ready: " + e.getMessage(), e);
        }
        return new AudioFile(task.staging, null, task.totalBytes, task);
    }

    private void onLoadFinished(QishuiLoadTask task, Path path) {
        if (path != null) {
            plainCache.put(task.key, new AudioFile(path, null, task.totalBytes));
        }
        loads.remove(task.key, task);
    }

    /**
     * Upstream {@code flac24bit} returns {@code actualQuality=flac} and byte-identical audio, so
     * both qualities share one cache entry. This halves the download/decrypt/memory cost for the
     * Hi-Res option without changing what the browser receives.
     */
    static String cacheKey(String trackId, String quality) {
        return trackId + "|" + normalizeQuality(quality);
    }

    static String normalizeQuality(String quality) {
        if (quality == null) {
            return "";
        }
        return "flac24bit".equalsIgnoreCase(quality) ? "flac" : quality;
    }

    private byte[] resolvePlaintext(String trackId, String quality) {
        ParseResult parsed = playback.parseWithRetry(trackId, quality);
        byte[] encrypted = playback.download(parsed.playUrl);
        try {
            byte[] plain = QishuiCencDecryptor.decrypt(encrypted, parsed.playAuth);
            log.info("Qishui stream ready trackLength={} quality={} bytes={}",
                    trackId.length(), quality, plain.length);
            return plain;
        } catch (GeneralSecurityException e) {
            log.warn("Qishui CENC decrypt failed: {}", e.getMessage());
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "failed to decode Qishui audio: " + e.getMessage(), e);
        }
    }

    /**
     * Resolve a Qishui track to its final (post-302) CDN URL plus the CENC play auth, so the
     * browser can fetch the encrypted bytes directly and decrypt them client-side. This keeps the
     * audio bytes off our ECS egress entirely — the backend only signs and points.
     */
    public QishuiResolvedPlayback resolveDirect(String trackId, String quality) throws Exception {
        ParseResult parsed = playback.parseWithRetry(trackId, quality);
        String directUrl = playback.resolveRedirect(parsed.playUrl);
        return new QishuiResolvedPlayback(directUrl, parsed.playAuth);
    }

    /** Final upstream CDN URL (post-redirect) and the CENC play auth needed to decrypt it. */
    public static final class QishuiResolvedPlayback {
        public final String directUrl;
        public final String playAuth;

        QishuiResolvedPlayback(String directUrl, String playAuth) {
            this.directUrl = directUrl;
            this.playAuth = playAuth;
        }
    }

    /**
     * A handle to decrypted audio. When {@code path} is set the bytes stay on disk and only the
     * requested Range is read into a small buffer; when the disk cache is unavailable the
     * {@code bytes} fallback preserves the original in-memory behaviour. A {@code task} means
     * the file is still being written and Range reads wait only for the bytes they need.
     */
    public static final class AudioFile {
        private static final int BUFFER_SIZE = 64 * 1024;
        private final Path path;
        private final byte[] bytes;
        private final long length;
        private final QishuiLoadTask task;

        private AudioFile(Path path, byte[] bytes, long length) {
            this(path, bytes, length, null);
        }

        private AudioFile(Path path, byte[] bytes, long length, QishuiLoadTask task) {
            this.path = path;
            this.bytes = bytes;
            this.length = length;
            this.task = task;
        }

        public long length() {
            return length;
        }

        boolean isValid() {
            if (task != null) {
                Path p = task.currentPath();
                return p != null && Files.isRegularFile(p);
            }
            return path == null ? bytes != null : Files.isRegularFile(path);
        }

        /** Writes the inclusive byte range [start, end] to the response stream. */
        public void writeRange(OutputStream out, long start, long end) throws IOException {
            long remaining = end - start + 1;
            if (remaining <= 0) {
                return;
            }
            if (bytes != null && task == null) {
                out.write(bytes, (int) start, (int) remaining);
                return;
            }
            Path source = task == null ? path : task.currentPath();
            if (source == null) {
                throw new IOException("Qishui audio file unavailable");
            }
            if (task != null) {
                task.awaitReady(end + 1);
                source = task.currentPath();
                if (source == null) {
                    throw new IOException("Qishui audio file unavailable");
                }
            }
            try (FileChannel channel = FileChannel.open(source, StandardOpenOption.READ)) {
                ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
                long position = start;
                while (remaining > 0) {
                    buffer.clear();
                    buffer.limit((int) Math.min(buffer.capacity(), remaining));
                    int read = channel.read(buffer, position);
                    if (read < 0) {
                        throw new EOFException("Qishui audio cache truncated at " + position);
                    }
                    out.write(buffer.array(), 0, read);
                    position += read;
                    remaining -= read;
                }
            }
        }
    }
}
