package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.application.QishuiPlaybackClient.ParseResult;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.function.BiConsumer;

/** Streaming load task: one upstream connection, decrypt and write as bytes arrive. */
final class QishuiLoadTask implements Runnable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QishuiStreamService.class);
    private static final int MAX_HEADER_BYTES = 512 * 1024;  // faststart moov fits here comfortably
    private static final int READ_CHUNK = 16 * 1024;
    private static final long HEADER_TIMEOUT_MS = 45_000L;
    private static final long READY_TIMEOUT_MS = 60_000L;

    private final QishuiPlaybackClient playback;
    private final QishuiDiskCache diskCache;
    private final BiConsumer<QishuiLoadTask, Path> onFinished;
    final String key;
    private final String trackId;
    private final String quality;
    final Path staging;
    private final Object monitor = new Object();

    volatile long totalBytes = -1L;
    private volatile long readyBytes = 0L;
    private volatile boolean headerReady = false;
    private volatile boolean done = false;
    private volatile IOException failure = null;
    private volatile Path livePath;

    QishuiLoadTask(String key, String trackId, String quality, QishuiPlaybackClient playback,
            QishuiDiskCache diskCache, BiConsumer<QishuiLoadTask, Path> onFinished) {
        this.playback = playback;
        this.diskCache = diskCache;
        this.onFinished = onFinished;
        this.key = key;
        this.trackId = trackId;
        this.quality = quality;
        this.staging = diskCache.staging(key);
        this.livePath = staging;
    }

    @Override
    public void run() {
        long started = System.currentTimeMillis();
        try {
            ParseResult parsed = playback.parseWithRetry(trackId, quality);
            streamInto(parsed, started, System.currentTimeMillis());
        } catch (Exception e) {
            // Wake all waiting readers on any failure during parsing, download or decryption.
            fail(e);
        }
    }

    private void streamInto(ParseResult parsed, long started, long parsedAt) throws Exception {
        try (Response resp = playback.openAudio(parsed.playUrl)) {
            long connectedAt = System.currentTimeMillis();
            ResponseBody rb = resp.body();
            if (resp.code() < 200 || resp.code() >= 300 || rb == null) {
                throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                        "Qishui audio download returned HTTP " + resp.code());
            }
            long declared = rb.contentLength();
            if (declared <= 0 || declared > QishuiPlaybackClient.MAX_AUDIO_BYTES) {
                // No trustworthy length -> Content-Range would be a guess. Use the old path.
                fallbackWhole(parsed);
                return;
            }
            totalBytes = declared;

            BufferedSource source = rb.source();
            byte[] header = new byte[READ_CHUNK];
            int headerLen = 0;
            long[] mdat = null;
            while (mdat == null) {
                if (headerLen >= MAX_HEADER_BYTES) {
                    fallbackWhole(parsed);
                    return;
                }
                if (header.length < headerLen + READ_CHUNK) {
                    header = Arrays.copyOf(header, headerLen + READ_CHUNK);
                }
                int n = source.read(header, headerLen, READ_CHUNK);
                if (n < 0) break;
                headerLen += n;
                mdat = QishuiCencDecryptor.StreamPlan.locateMdat(header, headerLen);
                if (mdat != null && mdat[0] + 8 > headerLen) {
                    mdat = null; // the 8-byte mdat header itself is not complete yet
                }
            }
            if (mdat == null) {
                fallbackWhole(parsed);
                return;
            }

            long headerReadAt = System.currentTimeMillis();
            log.info("Qishui stream timing quality={} parse={}ms connect={}ms headerRead={}ms "
                            + "headerBytes={} size={}",
                    quality, parsedAt - started, connectedAt - parsedAt,
                    headerReadAt - connectedAt, headerLen, declared);
            QishuiCencDecryptor.StreamPlan plan = QishuiCencDecryptor.StreamPlan.parse(
                    header, headerLen, parsed.playAuth, mdat[0], mdat[1], declared);
            int payloadStart = plan.mdatPayloadStart();
            int prefixEnd = Math.min(headerLen, payloadStart);
            plan.patchHeader(header);

            try (FileChannel channel = FileChannel.open(staging,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(channel, header, 0, prefixEnd);
                markReady(prefixEnd);
                markHeaderReady();
                log.info("Qishui stream header ready quality={} headerBytes={} total={}",
                        quality, prefixEnd, declared);

                StreamInput in = new StreamInput(header, prefixEnd, headerLen, source);
                long readPtr = prefixEnd;
                long[] sizes = plan.sampleSizes();
                byte[] sampleBuf = new byte[READ_CHUNK];
                for (int i = 0; i < sizes.length; i++) {
                    int size = (int) sizes[i];
                    if (size <= 0 || readPtr + size > plan.payloadLimit()) break;
                    if (sampleBuf.length < size) sampleBuf = new byte[size];
                    if (!in.readFully(sampleBuf, 0, size)) break;
                    plan.decryptSample(sampleBuf, 0, size, i);
                    writeFully(channel, sampleBuf, 0, size);
                    readPtr += size;
                    markReady(readPtr);
                }
                // Any trailing bytes after the last sample are container padding: plain.
                byte[] rest = new byte[READ_CHUNK];
                int n;
                while ((n = in.readSome(rest)) > 0) {
                    writeFully(channel, rest, 0, n);
                    readPtr += n;
                    markReady(readPtr);
                }
            }

            long written = Files.size(staging);
            if (written != declared) {
                throw new IOException("Qishui streaming load truncated: wrote " + written
                        + " of " + declared);
            }
            finish(declared);
            log.info("Qishui stream ready quality={} bytes={} (streaming)", quality, written);
        }
    }

    private void fallbackWhole(ParseResult parsed) throws Exception {
        byte[] encrypted = playback.download(parsed.playUrl);
        byte[] plain = QishuiCencDecryptor.decrypt(encrypted, parsed.playAuth);
        diskCache.write(key, plain);
        totalBytes = plain.length;
        livePath = diskCache.target(key);
        if (livePath == null) livePath = staging;
        synchronized (monitor) {
            readyBytes = plain.length;
            headerReady = true;
            done = true;
            monitor.notifyAll();
        }
        onFinished.accept(this, livePath);
        log.info("Qishui stream ready quality={} bytes={} (whole-track fallback)",
                quality, plain.length);
    }

    private void finish(long length) {
        boolean published = diskCache.publish(key, staging);
        Path finalPath = published ? diskCache.target(key) : staging;
        livePath = finalPath;
        synchronized (monitor) {
            readyBytes = length;
            headerReady = true;
            done = true;
            monitor.notifyAll();
        }
        onFinished.accept(this, finalPath);
    }

    private void fail(Exception e) {
        IOException io = e instanceof IOException ? (IOException) e
                : new IOException(e.toString(), e);
        log.warn("Qishui streaming load failed key={}: {}", key, e.toString());
        synchronized (monitor) {
            failure = io;
            done = true;
            monitor.notifyAll();
        }
        if (staging != null) {
            try {
                Files.deleteIfExists(staging);
            } catch (IOException ignored) {
                // A cleanup failure must not replace the original load error.
            }
        }
        onFinished.accept(this, null);
    }

    private void markReady(long n) {
        synchronized (monitor) {
            if (n > readyBytes) {
                readyBytes = n;
                monitor.notifyAll();
            }
        }
    }

    private void markHeaderReady() {
        synchronized (monitor) {
            headerReady = true;
            monitor.notifyAll();
        }
    }

    void awaitHeader() throws IOException {
        long deadline = System.currentTimeMillis() + HEADER_TIMEOUT_MS;
        synchronized (monitor) {
            while (!headerReady && !done && failure == null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("timed out waiting for MP4 header");
                try {
                    monitor.wait(Math.min(200L, left));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting for MP4 header", e);
                }
            }
            if (failure != null && !headerReady) throw new IOException("audio load failed", failure);
            if (totalBytes <= 0) throw new IOException("unknown audio length");
        }
    }

    void awaitReady(long need) throws IOException {
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        synchronized (monitor) {
            while (readyBytes < need && !done && failure == null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    throw new IOException("timed out waiting for audio byte " + need);
                }
                try {
                    monitor.wait(Math.min(200L, left));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting for audio", e);
                }
            }
            if (failure != null && readyBytes < need) {
                throw new IOException("audio load failed", failure);
            }
        }
    }

    Path currentPath() {
        return livePath;
    }

    /** Feeds bytes from the header prefix first, then from the still-open upstream stream. */
    private static final class StreamInput {
        private final byte[] prefix;
        private final int prefixEnd;
        private final BufferedSource source;
        private int prefixPos;

        StreamInput(byte[] prefix, int from, int end, BufferedSource source) {
            this.prefix = prefix;
            this.prefixPos = from;
            this.prefixEnd = end;
            this.source = source;
        }

        boolean readFully(byte[] dst, int off, int len) throws IOException {
            int filled = 0;
            while (filled < len) {
                if (prefixPos < prefixEnd) {
                    int n = Math.min(len - filled, prefixEnd - prefixPos);
                    System.arraycopy(prefix, prefixPos, dst, off + filled, n);
                    prefixPos += n;
                    filled += n;
                } else {
                    int n = source.read(dst, off + filled, len - filled);
                    if (n < 0) return false;
                    filled += n;
                }
            }
            return true;
        }

        int readSome(byte[] dst) throws IOException {
            if (prefixPos < prefixEnd) {
                int n = Math.min(dst.length, prefixEnd - prefixPos);
                System.arraycopy(prefix, prefixPos, dst, 0, n);
                prefixPos += n;
                return n;
            }
            return source.read(dst);
        }
    }

    private static void writeFully(FileChannel channel, byte[] data, int off, int len)
            throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(data, off, len);
        while (bb.hasRemaining()) {
            channel.write(bb);
        }
    }
}
