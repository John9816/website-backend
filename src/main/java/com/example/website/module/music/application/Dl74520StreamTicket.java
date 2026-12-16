package com.example.website.module.music.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/** Dl tickets use the Qishui format but cannot be replayed at the Qishui endpoint. */
@Component
public class Dl74520StreamTicket {
    private final QishuiStreamTicket delegate;

    public Dl74520StreamTicket(@Value("${app.jwt.secret}") String jwtSecret,
                              @Value("${app.music.dl74520.ticket-salt:}") String ticketSalt) {
        delegate = new QishuiStreamTicket(jwtSecret, ticketSalt,
                "|dl74520-audio-stream-v1".getBytes(StandardCharsets.UTF_8));
    }

    public String issue(String songId, String quality) {
        return delegate.issue(songId, quality);
    }

    public QishuiStreamTicket.Payload verify(String ticket) {
        return delegate.verify(ticket);
    }
}
