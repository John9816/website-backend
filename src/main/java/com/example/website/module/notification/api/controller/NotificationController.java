package com.example.website.module.notification.api.controller;

import com.example.website.common.ApiResponse;
import com.example.website.module.notification.api.dto.NotificationView;
import com.example.website.module.notification.application.NotificationService;
import com.example.website.shared.dto.PageView;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;

@RestController
@RequestMapping("/api/user/notifications")
@RequiredArgsConstructor
public class NotificationController {
    private final NotificationService service;

    @GetMapping
    public ApiResponse<PageView<NotificationView>> list(HttpServletRequest request,
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long userId = (Long) request.getAttribute("userId");
        return ApiResponse.ok(service.list(userId, unreadOnly, page, size));
    }

    @GetMapping("/unread-count")
    public ApiResponse<Map<String, Long>> unreadCount(HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("userId");
        return ApiResponse.ok(Collections.singletonMap("count", service.unreadCount(userId)));
    }

    @PostMapping("/{id}/read")
    public ApiResponse<Void> read(HttpServletRequest request, @PathVariable Long id) {
        service.markRead((Long) request.getAttribute("userId"), id);
        return ApiResponse.ok();
    }

    @PostMapping("/read-all")
    public ApiResponse<Map<String, Integer>> readAll(HttpServletRequest request) {
        int n = service.markAllRead((Long) request.getAttribute("userId"));
        return ApiResponse.ok(Collections.singletonMap("updated", n));
    }
}
