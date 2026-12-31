package com.example.website.module.music.api.controller;

import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.application.LxStreamTicket;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Relays audio for LX script resolver URLs that browsers cannot play
 * directly (bare-IP decrypt proxies etc.). Authenticated by a short-lived
 * signed ticket; the upstream URL never reaches the client.
 */
@RestController
@RequestMapping("/api/public/music/lx")
public class LxStreamController {
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    private final LxStreamTicket tickets;
    private final OkHttpClient http;

    public LxStreamController(LxStreamTicket tickets,
                              @Qualifier(OkHttpConfig.CLIENT_MUSIC_STREAM) OkHttpClient http) {
        this.tickets = tickets;
        this.http = http;
    }

    @GetMapping("/stream")
    public StreamingResponseBody stream(
            @RequestParam(value = "ticket", required = false) String ticket,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
            HttpServletResponse downstream) {
        String upstreamUrl = tickets.resolve(ticket); // throws 400 on bad ticket
        if (upstreamUrl == null || !isSafeUpstream(upstreamUrl)) {
            downstream.setStatus(410);
            return output -> { };
        }
        Request.Builder request = new Request.Builder()
                .url(upstreamUrl)
                .header(HttpHeaders.USER_AGENT, USER_AGENT)
                .header(HttpHeaders.ACCEPT_ENCODING, "identity")
                .get();
        if (range != null && !range.isEmpty()) request.header(HttpHeaders.RANGE, range);
        return output -> {
            try (Response upstream = http.newCall(request.build()).execute()) {
                ResponseBody body = upstream.body();
                if (upstream.code() == 416) {
                    downstream.setStatus(416);
                    copyHeader(upstream, downstream, HttpHeaders.CONTENT_RANGE);
                    copyHeader(upstream, downstream, HttpHeaders.ACCEPT_RANGES);
                    return;
                }
                if ((upstream.code() != 200 && upstream.code() != 206) || body == null) {
                    downstream.setStatus(502);
                    return;
                }
                downstream.setStatus(upstream.code());
                downstream.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                copyHeader(upstream, downstream, HttpHeaders.CONTENT_TYPE);
                copyHeader(upstream, downstream, HttpHeaders.CONTENT_LENGTH);
                copyHeader(upstream, downstream, HttpHeaders.CONTENT_RANGE);
                copyHeader(upstream, downstream, HttpHeaders.ACCEPT_RANGES);
                try (InputStream input = body.byteStream()) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                        output.flush();
                    }
                }
            } catch (IOException failure) {
                if (downstream.isCommitted()) throw new IOException("lx audio stream interrupted");
                downstream.reset();
                downstream.setStatus(502);
            }
        };
    }

    /** Block private/loopback/metadata upstreams so tickets cannot become an SSRF relay. */
    static boolean isSafeUpstream(String url) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) return false;
        String scheme = parsed.scheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        String host = parsed.host().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.equals("localhost") || host.endsWith(".localhost")
                || host.endsWith(".local") || host.endsWith(".internal")
                || host.equals("::1")) {
            return false;
        }
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            try {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 10 || a == 127 || a == 0 || a >= 224) return false;
                if (a == 169 && b == 254) return false;
                if (a == 172 && b >= 16 && b <= 31) return false;
                if (a == 192 && b == 168) return false;
                if (a == 100 && b >= 64 && b <= 127) return false;
            } catch (NumberFormatException ignored) {
                // hostname, not an IPv4 literal
            }
        }
        return true;
    }

    private static void copyHeader(Response upstream, HttpServletResponse downstream, String name) {
        String value = upstream.header(name);
        if (value != null) downstream.setHeader(name, value);
    }
}
