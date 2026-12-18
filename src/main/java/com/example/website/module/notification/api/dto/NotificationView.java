package com.example.website.module.notification.api.dto;

import com.example.website.module.notification.domain.Notification;
import lombok.Data;
import java.time.LocalDateTime;

@Data
public class NotificationView {
    private Long id; private String type; private String title;
    private String content; private String link; private boolean read;
    private LocalDateTime createdAt;
    public static NotificationView from(Notification n) {
        NotificationView v = new NotificationView();
        v.id = n.getId(); v.type = n.getType(); v.title = n.getTitle();
        v.content = n.getContent(); v.link = n.getLink(); v.read = n.isRead();
        v.createdAt = n.getCreatedAt();
        return v;
    }
}
