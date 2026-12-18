package com.example.website.module.music.api.dto;

import lombok.Value;
import java.util.List;

@Value
public class ListeningReport {
    int playCount;
    int trackCount;
    int artistCount;
    int activeDays;
    int[] hourly;
    List<Artist> topArtists;
    List<Track> topTracks;

    @Value
    public static class Artist {
        String name;
        int count;
    }

    @Value
    public static class Track {
        String name;
        String artist;
        int count;
        long seconds;
        String source;
        String songId;
    }
}
