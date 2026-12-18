package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.ListeningEventRequest;
import com.example.website.module.music.api.dto.ListeningReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ListeningEventServiceTest {
    private JdbcTemplate jdbc;
    private ListeningEventService service;

    @BeforeEach
    void setup() {
        DriverManagerDataSource db = new DriverManagerDataSource("jdbc:h2:mem:listening;MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migrations/20261114_add_music_listen_event.sql"))
                .execute(db);
        jdbc = new JdbcTemplate(db);
        jdbc.update("DELETE FROM music_listen_event");
        service = new ListeningEventService(jdbc);
    }

    private ListeningEventRequest segment(int id, boolean started) {
        ListeningEventRequest event = new ListeningEventRequest();
        event.setEventId(new UUID(0, id).toString());
        event.setSource("A");
        event.setSongId("1");
        event.setName("Song");
        event.setArtist("Artist");
        event.setStarted(started);
        event.setSeconds(15);
        return event;
    }

    @Test
    void countsStartsButSumsUniqueSegmentsPerUser() {
        assertThat(service.report(1).getHourly()).containsExactly(new int[24]);
        service.record(1, segment(1, true));
        service.record(1, segment(1, true));
        service.record(1, segment(2, false));
        service.record(2, segment(1, true));
        ListeningReport report = service.report(1);
        assertThat(report.getPlayCount()).isEqualTo(1);
        assertThat(report.getTopTracks()).containsExactly(new ListeningReport.Track("Song", "Artist", 1, 30, "A", "1"));
        assertThat(report.getTopArtists()).containsExactly(new ListeningReport.Artist("Artist", 1));
        assertThat(service.report(2).getTopTracks().get(0).getSeconds()).isEqualTo(15);
    }

    @Test
    void onlyActiveDaysUsesThirtyCalendarDays() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for (int days : new int[]{0, 29, 30}) {
            ListeningEventRequest event = segment(days, days != 29);
            service.record(1, event);
            jdbc.update("UPDATE music_listen_event SET played_at = ? WHERE event_id = ?",
                    today.minusDays(days).atTime(23, 10), event.getEventId());
        }
        ListeningReport report = service.report(1);
        assertThat(report.getActiveDays()).isEqualTo(2);
        assertThat(report.getHourly()[23]).isEqualTo(2);
        assertThat(report.getPlayCount()).isEqualTo(2);
    }

    @Test
    void ranksByStartsAndSeparatesSources() {
        for (int i = 0; i < 12; i++) {
            ListeningEventRequest event = segment(i, true);
            event.setSource("source" + Math.min(i, 10));
            event.setArtist("artist" + Math.min(i, 10));
            service.record(1, event);
        }
        ListeningReport report = service.report(1);
        assertThat(report.getTrackCount()).isEqualTo(11);
        assertThat(report.getArtistCount()).isEqualTo(11);
        assertThat(report.getTopArtists()).hasSize(10);
        assertThat(report.getTopTracks()).hasSize(10);
        assertThat(report.getTopArtists().get(0).getCount()).isEqualTo(2);
        assertThat(report.getTopTracks().get(0).getCount()).isEqualTo(2);
    }
}
