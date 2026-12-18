package com.example.website.module.notification.api.controller;

import com.example.website.common.ApiResponse;
import com.example.website.module.notification.api.dto.SendNotificationRequest;
import com.example.website.module.notification.application.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import java.util.Collections;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/notifications")
@RequiredArgsConstructor
public class AdminNotificationController {
    private final NotificationService service;

    @PostMapping
    public ApiResponse<Map<String, Integer>> send(@Valid @RequestBody SendNotificationRequest req) {
        int n = service.sendTo(req.getUserId(), req.getType(), req.getTitle(), req.getContent(), req.getLink());
        return ApiResponse.ok(Collections.singletonMap("sent", n));
    }
}
