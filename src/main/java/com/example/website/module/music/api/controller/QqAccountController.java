package com.example.website.module.music.api.controller;

import com.example.website.common.ApiResponse;
import com.example.website.module.identity.application.UserScopeService;
import com.example.website.module.music.api.dto.QqAccountView;
import com.example.website.module.music.application.QqAccountService;
import com.example.website.module.music.application.QqDiscoveryService;
import com.example.website.module.music.application.QqLibraryService;
import com.example.website.module.music.application.QqSyncService;

import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

/** QQ Music account binding: QR start / poll / status / refresh / unbind. */
@RestController
@RequestMapping("/api/v1/music/qq")
@RequiredArgsConstructor
public class QqAccountController {
    private final QqAccountService service;
    private final QqDiscoveryService discovery;
    private final QqLibraryService library;
    private final QqSyncService sync;
    private final UserScopeService users;

    @PostMapping("/auth/qr")
    public ResponseEntity<ApiResponse<QqAccountView>> start(HttpServletRequest request) {
        return response(service.start(users.requireAuthenticatedUserId(request)));
    }

    @GetMapping("/auth/qr/{sessionId}")
    public ResponseEntity<ApiResponse<QqAccountView>> poll(
            HttpServletRequest request, @PathVariable String sessionId) {
        return response(service.poll(users.requireAuthenticatedUserId(request), sessionId));
    }

    @GetMapping("/account")
    public ResponseEntity<ApiResponse<QqAccountView>> account(HttpServletRequest request) {
        return response(service.account(users.requireAuthenticatedUserId(request)));
    }

    @PostMapping("/account/refresh")
    public ResponseEntity<ApiResponse<QqAccountView>> refresh(HttpServletRequest request) {
        return response(service.refresh(users.requireAuthenticatedUserId(request)));
    }

    @DeleteMapping("/account")
    public ResponseEntity<ApiResponse<Void>> delete(HttpServletRequest request) {
        service.delete(users.requireAuthenticatedUserId(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(null));
    }

    /** Personalized QQ Music daily recommendations (每日30首), requires a bound QQ account. */
    @GetMapping("/discovery")
    public ResponseEntity<ApiResponse<Map<String, Object>>> discovery(HttpServletRequest request) {
        Long userId = users.requireAuthenticatedUserId(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "qq");
        body.put("list", discovery.dailySongs(userId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }

    /** One batch of QQ Music "猜你喜欢" radio tracks; request again to continue the feed. */
    @GetMapping("/discovery/guess")
    public ResponseEntity<ApiResponse<Map<String, Object>>> guess(
            HttpServletRequest request, @RequestParam(defaultValue = "4") int rounds) {
        Long userId = users.requireAuthenticatedUserId(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "qq");
        body.put("kind", "guess");
        body.put("list", discovery.guessYouLike(userId, rounds));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }

    /** All songs in the bound QQ account's "我喜欢". */
    @GetMapping("/library/liked")
    public ResponseEntity<ApiResponse<Map<String, Object>>> liked(HttpServletRequest request) {
        Long userId = users.requireAuthenticatedUserId(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "qq");
        body.put("list", library.likedSongs(userId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }

    /** Created + collected playlists of the bound QQ account. */
    @GetMapping("/library/playlists")
    public ResponseEntity<ApiResponse<Map<String, Object>>> playlists(HttpServletRequest request) {
        Long userId = users.requireAuthenticatedUserId(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "qq");
        body.put("list", library.playlists(userId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }

    /** Tracks of a QQ playlist: qq-liked:201 or a numeric disstid. */
    @GetMapping("/library/playlist/tracks")
    public ResponseEntity<ApiResponse<Map<String, Object>>> playlistTracks(
            HttpServletRequest request, @RequestParam String id) {
        Long userId = users.requireAuthenticatedUserId(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "qq");
        body.put("list", library.playlistTracks(userId, id));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }

    /** Incrementally sync site favorites into QQ "我喜欢" (additive only). */
    @PostMapping("/library/sync/liked")
    public ResponseEntity<ApiResponse<Map<String, Object>>> syncLiked(HttpServletRequest request) {
        Long userId = users.requireAuthenticatedUserId(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(sync.syncLiked(userId).toMap()));
    }

    /** Incrementally sync site playlists into QQ (additive only). */
    @PostMapping("/library/sync/playlists")
    public ResponseEntity<ApiResponse<Map<String, Object>>> syncPlaylists(HttpServletRequest request) {
        Long userId = users.requireAuthenticatedUserId(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(sync.syncPlaylists(userId).toMap()));
    }

    private ResponseEntity<ApiResponse<QqAccountView>> response(QqAccountView view) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
    }
}
