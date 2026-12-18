package com.example.website.module.music.api.controller;

import com.example.website.common.ApiResponse;
import com.example.website.module.identity.application.UserScopeService;
import com.example.website.module.music.api.dto.ListeningEventRequest;
import com.example.website.module.music.api.dto.ListeningReport;
import com.example.website.module.music.application.ListeningEventService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.validation.Valid;

@RestController
@RequestMapping("/api/user/music/listening")
@RequiredArgsConstructor
public class UserListeningEventController {
    private final UserScopeService userScopeService;
    private final ListeningEventService events;

    @PostMapping("/event")
    public ApiResponse<Void> event(HttpServletRequest request, @Valid @RequestBody ListeningEventRequest event) {
        events.record(userScopeService.requireAuthenticatedUserId(request), event);
        return ApiResponse.ok();
    }

    @GetMapping("/report")
    public ApiResponse<ListeningReport> report(HttpServletRequest request) {
        return ApiResponse.ok(events.report(userScopeService.requireAuthenticatedUserId(request)));
    }
}
