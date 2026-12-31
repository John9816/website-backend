package com.example.website.module.music.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Same-origin stream tickets for LX script resolver URLs.
 *
 * <p>Script resolvers often return decrypt-proxy URLs on bare IP hosts
 * (e.g. https://1.2.3.4/api/music/decrypt?token=...): the browser cannot
 * play them directly (certificate mismatch) and the /_media proxy whitelist
 * rejects them with 403. Instead of exposing such URLs, the resolved URL is
 * kept server-side in this store and the client receives a short-lived
 * signed ticket; {@code LxStreamController} relays the audio with Range
 * support. Only non-whitelisted hosts take this path, so normal CDN
 * playback still bypasses our egress.
 */
@Component
public class LxStreamTicket {
    private static final long TTL_MS = 20 * 60 * 1000L; // matches ticket TTL
    private static final int MAX_ENTRIES = 512;

    private final QishuiStreamTicket delegate;
    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    public LxStreamTicket(@Value("${app.jwt.secret}") String jwtSecret,
                          @Value("${app.music.lx.ticket-salt:}") String ticketSalt) {
        delegate = new QishuiStreamTicket(jwtSecret, ticketSalt,
                "|lx-audio-stream-v1".getBytes(StandardCharsets.UTF_8));
    }

    /** Store the upstream URL and return a signed ticket bound to it. */
    public String issue(String upstreamUrl) {
        purgeExpired();
        if (store.size() >= MAX_ENTRIES) {
            // Drop arbitrary entries rather than grow unbounded under abuse.
            store.keySet().stream().limit(store.size() - MAX_ENTRIES + 1)
                    .forEach(store::remove);
        }
        String id = UUID.randomUUID().toString();
        store.put(id, new Entry(upstreamUrl, System.currentTimeMillis() + TTL_MS));
        return delegate.issue(id, "lx");
    }

    /** @return the upstream URL for a valid ticket, or null if unknown/expired. */
    public String resolve(String ticket) {
        QishuiStreamTicket.Payload payload = delegate.verify(ticket);
        Entry entry = store.get(payload.getTrackId());
        if (entry == null || entry.expiresAt < System.currentTimeMillis()) {
            if (entry != null) store.remove(payload.getTrackId());
            return null;
        }
        return entry.url;
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        store.entrySet().removeIf(e -> e.getValue().expiresAt < now);
    }

    private static final class Entry {
        final String url;
        final long expiresAt;

        Entry(String url, long expiresAt) {
            this.url = url;
            this.expiresAt = expiresAt;
        }
    }
}
