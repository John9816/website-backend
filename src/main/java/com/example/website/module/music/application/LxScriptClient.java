package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.settings.application.SysConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/**
 * LX Music （落雪） custom-source script resolver.
 *
 * <p>Placement is admin-controlled: by default it is the last-resort fallback
 * after every built-in resolver; with {@code music.lx.primary=true} it runs
 * first (total script-layer budget {@code music.lx.primaryTimeoutMs},
 * default 9s across all scripts in rotation)
 * and any failure/timeout falls back to the existing chain.
 *
 * <p>The script is plain JavaScript using async/await and the lx preload
 * protocol, so it cannot run on Nashorn (no Promise/async) and GraalJS on this
 * JDK 17 / 512m-heap ECS would be interpreter-only with tens of MB of deps.
 * Instead a small Node worker (resources/lx/lx-worker.js, Node is already on
 * the ECS for the frontend server) hosts the script in a vm context exposing
 * only the lx API: no require/process/fs, network via host fetch with timeout,
 * size cap and private-host SSRF guard. The worker is spawned lazily, requests
 * are serialised, and it is killed on timeout/error so a bad script can never
 * wedge playback.
 *
 * <p>Admin control via sys_config (no user upload):
 * <ul>
 *   <li>{@code music.lx.enabled} = true/false (default false)</li>
 *   <li>{@code music.lx.scriptPath} script file on the server
 *       (default /opt/website/lx-source.js; file, not DB, because sys_config
 *       values are capped at 2000 chars and scripts are tens of KB)</li>
 *   <li>{@code music.lx.nodePath} (default /usr/local/bin/node)</li>
 *   <li>{@code music.lx.primary} = true/false (default false; true = script
 *       layer first, set false to switch back to last-resort fallback)</li>
 *   <li>{@code music.lx.primaryTimeoutMs} total script-layer budget in
 *       primary mode across all scripts (default 9000, clamped 1000-15000);
 *       each script gets whatever budget remains</li>
 * </ul>
 * Replacing the script file hot-reloads it (mtime check per resolve).
 */
@Slf4j
@Component
public class LxScriptClient {

    public static final String CFG_ENABLED = "music.lx.enabled";
    public static final String CFG_SCRIPT_PATH = "music.lx.scriptPath";
    public static final String CFG_NODE_PATH = "music.lx.nodePath";
    public static final String CFG_PRIMARY = "music.lx.primary";
    public static final String CFG_PRIMARY_TIMEOUT_MS = "music.lx.primaryTimeoutMs";
    public static final long DEFAULT_PRIMARY_TIMEOUT_MS = 9_000L;
    private static final String DEFAULT_SCRIPT_PATH = "/opt/website/lx-source.js";
    private static final String DEFAULT_NODE_PATH = "/usr/local/bin/node";
    private static final long RESOLVE_TIMEOUT_MS = 20_000L;
    private static final long LOAD_TIMEOUT_MS = 15_000L;

    private final SysConfigService configService;
    private final ObjectMapper mapper;
    private final Object lock = new Object();

    private Process process;
    private BufferedWriter stdin;
    private BufferedReader stdout;
    private long seq;
    private long loadedScriptMtime = -1L;
    private String loadedScriptPath;

    public LxScriptClient(SysConfigService configService, ObjectMapper mapper) {
        this.configService = configService;
        this.mapper = mapper;
    }

    public boolean isEnabled() {
        return "true".equalsIgnoreCase(configured(CFG_ENABLED, "false"));
    }

    /** True when the script layer should resolve before the built-in chain. */
    public boolean isPrimary() {
        return isEnabled() && "true".equalsIgnoreCase(configured(CFG_PRIMARY, "false"));
    }

    /** Total script-layer budget for primary mode; slow scripts must not stall playback. */
    public long primaryTimeoutMs() {
        try {
            long v = Long.parseLong(configured(CFG_PRIMARY_TIMEOUT_MS,
                    String.valueOf(DEFAULT_PRIMARY_TIMEOUT_MS)));
            return Math.max(1_000L, Math.min(15_000L, v));
        } catch (NumberFormatException ex) {
            return DEFAULT_PRIMARY_TIMEOUT_MS;
        }
    }

    private String configured(String key, String fallback) {
        try {
            return configService.getValue(key).map(String::trim)
                    .filter(v -> !v.isEmpty()).orElse(fallback);
        } catch (RuntimeException ex) {
            // The worker can still start with defaults when the settings store is unavailable.
            return fallback;
        }
    }

    private static String lxSource(MusicSource source) {
        switch (source) {
            case QQ: return "tx";
            case NETEASE: return "wy";
            case KUWO: return "kw";
            default: return null;
        }
    }

    /**
     * Resolve a play URL via the LX script. Returns null on any failure —
     * this is a fallback layer and must never break the main chain.
     */
    public PlayInfo resolve(MusicSource source, String sid, MusicQuality quality, SongSearchItem meta) {
        return resolve(source, sid, quality, meta, RESOLVE_TIMEOUT_MS, false);
    }

    /**
     * @param timeoutMs   script timeout budget
     * @param totalBudget true in primary mode: timeoutMs caps the whole script
     *                    layer across all scripts in rotation (each script
     *                    gets the remaining budget), so a fast-script failure
     *                    plus a slow script can never stack up and stall
     *                    playback before falling back. False in last-resort
     *                    mode: timeoutMs applies per script.
     */
    public PlayInfo resolve(MusicSource source, String sid, MusicQuality quality,
                            SongSearchItem meta, long timeoutMs, boolean totalBudget) {
        String lx = lxSource(source);
        if (lx == null || !isEnabled()) return null;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        // scriptPath may list several scripts comma-separated: tried in order
        // until one returns a URL (fast script first, slow all-source script last).
        for (String scriptPath : configured(CFG_SCRIPT_PATH, DEFAULT_SCRIPT_PATH).split(",")) {
            long scriptTimeoutMs = timeoutMs;
            if (totalBudget) {
                scriptTimeoutMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (scriptTimeoutMs < 1_000L) break;
            }
            PlayInfo info = resolveWith(scriptPath.trim(), source, lx, sid, quality, meta, scriptTimeoutMs);
            if (info != null) return info;
        }
        return null;
    }

    private PlayInfo resolveWith(String scriptPath, MusicSource source, String lx,
                                 String sid, MusicQuality quality, SongSearchItem meta,
                                 long timeoutMs) {
        long startedNanos = System.nanoTime();
        synchronized (lock) {
            try {
                ensureWorker(scriptPath);
                ObjectNode musicInfo = mapper.createObjectNode();
                musicInfo.put("name", meta != null && meta.getName() != null ? meta.getName() : "");
                musicInfo.put("singer", meta != null && meta.getArtist() != null ? meta.getArtist() : "");
                musicInfo.put("source", lx);
                musicInfo.put("songmid", sid);
                musicInfo.put("id", sid);
                musicInfo.put("albumName", meta != null && meta.getAlbum() != null ? meta.getAlbum() : "");
                if (meta != null && meta.getDurationSec() != null) {
                    int sec = meta.getDurationSec();
                    musicInfo.put("interval", String.format("%02d:%02d", sec / 60, sec % 60));
                }
                ObjectNode req = mapper.createObjectNode();
                req.put("action", "musicUrl");
                req.put("source", lx);
                req.put("type", quality.getValue());
                req.set("musicInfo", musicInfo);
                req.put("timeoutMs", timeoutMs);
                JsonNode data = call(req, timeoutMs + 2_000L);
                String url = data.path("data").path("url").asText(null);
                if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return null;
                PlayInfo info = new PlayInfo();
                info.setId(sid);
                info.setSource(source);
                info.setActualSource(source);
                info.setActualId(sid);
                info.setLyricMatch("exact");
                info.setPlayUrl(url);
                info.setActualQuality(data.path("data").path("type").asText(quality.getValue()));
                log.info("LX script resolver success source={} id={} quality={} elapsedMs={}",
                        source.getValue(), sid, quality.getValue(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
                return info;
            } catch (Exception ex) {
                log.warn("LX script resolver failed source={} id={} elapsedMs={}: {}",
                        source.getValue(), sid,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), ex.getMessage());
                killWorker();
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private void ensureWorker(String scriptPath) throws Exception {
        File scriptFile = new File(scriptPath);
        if (!scriptFile.isFile()) throw new IllegalStateException("lx script not found: " + scriptPath);
        long mtime = scriptFile.lastModified();
        if (process != null && process.isAlive()
                && scriptPath.equals(loadedScriptPath) && mtime == loadedScriptMtime) {
            return;
        }
        killWorker();
        Path worker = extractResource("/lx/lx-worker.js", "lx-worker.js");
        String preload = readResource("/lx/user-api-preload.js");
        String script = new String(Files.readAllBytes(scriptFile.toPath()), StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder(
                configured(CFG_NODE_PATH, DEFAULT_NODE_PATH),
                "--max-old-space-size=128", worker.toString());
        pb.redirectErrorStream(false);
        process = pb.start();
        stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        Thread errDrain = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) log.debug("{}", line);
            } catch (Exception ignored) {
                log.debug("LX stderr drain stopped: {}", ignored.getClass().getSimpleName());
            }
        });
        errDrain.setDaemon(true);
        errDrain.start();
        ObjectNode load = mapper.createObjectNode();
        load.put("action", "load");
        load.put("script", script);
        load.put("preload", preload);
        JsonNode info = call(load, LOAD_TIMEOUT_MS);
        loadedScriptPath = scriptPath;
        loadedScriptMtime = mtime;
        log.info("LX script loaded from {} sources={}", scriptPath, info.path("sources").toString());
    }

    private JsonNode call(ObjectNode req, long timeoutMs) throws Exception {
        long id = ++seq;
        req.put("id", id);
        stdin.write(mapper.writeValueAsString(req));
        stdin.write('\n');
        stdin.flush();
        // Read with a deadline via a helper thread; stdout is line based and
        // requests are serialised by lock, so one outstanding call at a time.
        final String[] lineHolder = new String[1];
        final Exception[] errHolder = new Exception[1];
        Thread reader = new Thread(() -> {
            try {
                lineHolder[0] = stdout.readLine();
            } catch (Exception ex) {
                // Propagate read failures, including a concurrent worker shutdown, to the caller.
                errHolder[0] = ex;
            }
        });
        reader.setDaemon(true);
        reader.start();
        reader.join(timeoutMs);
        if (reader.isAlive()) throw new IllegalStateException("lx worker timeout");
        if (errHolder[0] != null) throw errHolder[0];
        if (lineHolder[0] == null) throw new IllegalStateException("lx worker exited");
        JsonNode resp = mapper.readTree(lineHolder[0]);
        if (!resp.path("ok").asBoolean(false)) {
            throw new IllegalStateException(resp.path("error").asText("lx worker error"));
        }
        return resp.path("data");
    }

    private Path extractResource(String resource, String name) throws Exception {
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "lx-worker");
        Files.createDirectories(dir);
        Path target = dir.resolve(name);
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing resource " + resource);
            Files.write(target, in.readAllBytes());
        }
        return target;
    }

    private String readResource(String resource) throws Exception {
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing resource " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void killWorker() {
        if (process != null) {
            try {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (Exception ignored) {
                if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
                log.debug("LX worker shutdown interrupted or failed: {}", ignored.getClass().getSimpleName());
            }
            process = null;
            stdin = null;
            stdout = null;
            loadedScriptMtime = -1L;
            loadedScriptPath = null;
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (lock) {
            killWorker();
        }
    }
}
