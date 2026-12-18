package com.example.website.module.notification.api.dto;

import lombok.Data;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;

@Data
public class SendNotificationRequest {
    private Long userId;
    @NotBlank @Size(max = 32) private String type;
    @NotBlank @Size(max = 200) private String title;
    @Size(max = 2000) private String content;
    @Size(max = 500) private String link;
}
