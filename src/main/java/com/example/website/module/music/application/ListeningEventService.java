package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.ListeningEventRequest;
import com.example.website.module.music.api.dto.ListeningReport;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class ListeningEventService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;

    // The first delivery wins, including its timestamp. Heartbeats remain independent.
    public void record(long userId, ListeningEventRequest event) {
        jdbc.update("INSERT INTO music_listen_event (user_id, event_id, source, song_id, track_name, "
                        + "artist, played_seconds, started, played_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE event_id = event_id",
                userId, event.getEventId().toLowerCase(Locale.ROOT), event.getSource().trim(),
                event.getSongId().trim(), event.getName().trim(), event.getArtist().trim(),
                event.getSeconds(), event.getStarted() ? 1 : 0, LocalDateTime.now(ZONE));
    }

    @Transactional(readOnly = true)
    public ListeningReport report(long userId) {
        LocalDate today = LocalDate.now(ZONE);
        int days = jdbc.queryForObject("SELECT COUNT(DISTINCT DATE(played_at)) FROM music_listen_event "
                        + "WHERE user_id = ? AND played_at >= ? AND played_at < ?", Integer.class,
                userId, today.minusDays(29).atStartOfDay(), today.plusDays(1).atStartOfDay());
        int[] hourly = new int[24];
        jdbc.query("SELECT HOUR(played_at), COUNT(*) FROM music_listen_event "
                        + "WHERE user_id = ? AND started = 1 GROUP BY HOUR(played_at)",
                rs -> { hourly[rs.getInt(1)] = rs.getInt(2); }, userId);
        int plays = 0;
        for (int count : hourly) plays += count;

        int tracks = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT source, song_id FROM music_listen_event "
                + "WHERE user_id = ? GROUP BY source, song_id) t", Integer.class, userId);
        int artists = jdbc.queryForObject("SELECT COUNT(DISTINCT artist) FROM music_listen_event WHERE user_id = ?",
                Integer.class, userId);
        List<ListeningReport.Artist> topArtists = jdbc.query(
                "SELECT artist, COUNT(*) AS plays FROM music_listen_event WHERE user_id = ? AND started = 1 "
                        + "GROUP BY artist ORDER BY plays DESC, artist LIMIT 10",
                (rs, i) -> new ListeningReport.Artist(rs.getString(1), rs.getInt(2)), userId);
        List<ListeningReport.Track> topTracks = jdbc.query(
                "SELECT MIN(track_name), MIN(artist), SUM(started) AS plays, SUM(played_seconds), source, song_id "
                        + "FROM music_listen_event WHERE user_id = ? GROUP BY source, song_id "
                        + "HAVING SUM(started) > 0 ORDER BY plays DESC, source, song_id LIMIT 10",
                (rs, i) -> new ListeningReport.Track(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getString(5), rs.getString(6)),
                userId);
        return new ListeningReport(plays, tracks, artists, days, hourly, topArtists, topTracks);
    }
}
