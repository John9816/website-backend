package com.example.website.module.music.api.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response for {@code POST /api/v1/music/recognize}. {@code matched=false}
 * (with {@code song=null}) means NetEase found no match for the fingerprint;
 * it is a normal outcome, not an error.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RecognizeResultView {

    private boolean matched;
    /** Matched song in the unified search-item shape; null when unmatched. */
    private SongSearchItem song;
    /** Offset in milliseconds where the sample occurs in the matched song, when upstream reports it. */
    private Long startTimeMs;
}
