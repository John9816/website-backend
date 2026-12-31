package com.example.website.module.images.api.dto;

import com.example.website.module.images.domain.ImageGenerationTask;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class ImageTaskView {

    private Long id;
    private String prompt;
    private String size;
    private Integer n;
    private String model;
    private String status;
    private String errorMessage;
    private ImageGenerationsResponse result;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime completedAt;

    public static ImageTaskView from(ImageGenerationTask t, ObjectMapper mapper) {
        ImageGenerationsResponse result = null;
        if (ImageGenerationTask.STATUS_COMPLETED.equals(t.getStatus()) && t.getResultJson() != null) {
            try {
                result = mapper.readValue(t.getResultJson(), ImageGenerationsResponse.class);
            } catch (JsonProcessingException ignore) {
                log.debug("Cannot decode completed image result: {}", ignore.getClass().getSimpleName());
            }
        }
        return new ImageTaskView(
                t.getId(), t.getPrompt(), t.getSize(), t.getN(), t.getModel(),
                t.getStatus(), t.getErrorMessage(), result,
                t.getCreatedAt(), t.getUpdatedAt(), t.getCompletedAt()
        );
    }
}
