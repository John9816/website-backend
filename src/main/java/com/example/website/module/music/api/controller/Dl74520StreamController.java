package com.example.website.module.music.api.controller;

import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.application.Dl74520Client;
import com.example.website.module.music.application.Dl74520StreamTicket;
import com.example.website.module.music.application.QishuiStreamTicket;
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

/** Public audio GET authenticated by a short-lived ticket, with credentials kept server-side. */
@RestController
@RequestMapping("/api/public/music/dl")
public class Dl74520StreamController {
    private final Dl74520StreamTicket tickets;
    private final Dl74520Client dl;
    private final OkHttpClient http;

    public Dl74520StreamController(Dl74520StreamTicket tickets, Dl74520Client dl,
                                  @Qualifier(OkHttpConfig.CLIENT_MUSIC_STREAM) OkHttpClient http) {
        this.tickets = tickets;
        this.dl = dl;
        this.http = http;
    }

    @GetMapping("/stream")
    public StreamingResponseBody stream(
            @RequestParam(value = "ticket", required = false) String ticket,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
            HttpServletResponse downstream) {
        QishuiStreamTicket.Payload payload = tickets.verify(ticket);
        Request.Builder request = new Request.Builder()
                .url(dl.streamUrl(payload.getTrackId(), payload.getQuality()))
                .header(HttpHeaders.USER_AGENT, Dl74520Client.USER_AGENT)
                .header(HttpHeaders.ACCEPT_ENCODING, "identity")
                .get();
        if (range != null && !range.isEmpty()) request.header(HttpHeaders.RANGE, range);
        // Open within the async callback so every response is closed even on client disconnect.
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
                // Never forward Location, upstream error bodies or credential-bearing URLs.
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
                if (downstream.isCommitted()) throw new IOException("dl audio stream interrupted");
                downstream.reset();
                downstream.setStatus(502);
            }
        };
    }

    private static void copyHeader(Response upstream, HttpServletResponse downstream, String name) {
        String value = upstream.header(name);
        if (value != null) downstream.setHeader(name, value);
    }
}
