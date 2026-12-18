package com.example.website.module.music.api.dto;

import lombok.Data;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;

@Data
public class ListeningEventRequest {
    @NotNull
    @Pattern(regexp = "(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private String eventId;
    @NotBlank @Size(max = 64)
    private String source;
    @NotBlank @Size(max = 255)
    private String songId;
    @NotBlank @Size(max = 512)
    private String name;
    @NotBlank @Size(max = 512)
    private String artist;
    @NotNull @Positive
    private Integer seconds;
    @NotNull
    private Boolean started;
}
