package com.example.website.module.music.application;

import com.example.website.common.BusinessException;
import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.AppProperties;
import com.example.website.config.OkHttpConfig;
import com.example.website.shared.dto.PageView;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistCreateRequest;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistFavoriteStatusView;
import com.example.website.module.music.api.dto.PlaylistItemRequest;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.UserPlaylistDetailView;
import com.example.website.module.music.api.dto.UserPlaylistItemView;
import com.example.website.module.music.api.dto.UserPlaylistView;
import com.example.website.module.music.domain.UserPlaylist;
import com.example.website.module.music.domain.UserPlaylistItem;
import com.example.website.module.music.infrastructure.persistence.UserPlaylistItemRepository;
import com.example.website.module.music.infrastructure.persistence.UserPlaylistRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserPlaylistService {
    @org.springframework.beans.factory.annotation.Autowired
    private QishuiMusicClient qishui;

    private static final int MAX_IMPORT_TRACKS = 1000;
    private static final int IMPORT_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 30;
    private static final int MAX_PAGE_SIZE = 200;
    private static final String LOCAL_PLAYLIST_SOURCE = "local";

    private static final Pattern QQ_PATH_ID = Pattern.compile("/playlist/(\\d+)");
    private static final Pattern NUMERIC_ID = Pattern.compile("(\\d+)");

    private final QqMusicClient qq;
    private final NeteaseMusicClient netease;
    private final KuwoMusicClient kuwo;
    private final UserPlaylistRepository playlistRepository;
    private final UserPlaylistItemRepository itemRepository;
    @Qualifier(OkHttpConfig.CLIENT_QUICK)
    private final OkHttpClient okHttpClient;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties appProperties;

    public UserPlaylistView importFromUrl(Long userId, String rawUrl) {
        String url = requireText(rawUrl, "url is required");
        PlaylistRef ref = parseShareUrl(url);

        playlistRepository.findByUserIdAndSourceAndSourceId(userId, ref.source.getValue(), ref.externalId)
                .ifPresent(p -> { throw new BusinessException(409, "该歌单已导入"); });

        FetchedRemotePlaylist remote = fetchRemoteTracks(ref);

        // All upstream HTTP work above is finished; only the writes go inside the transaction
        // so HikariCP connections are not held during multi-second upstream paging.
        return persistRemotePlaylist(userId, ref, url, remote);
    }

    public UserPlaylistView favoriteRemote(Long userId, String rawSource, String rawPlaylistId) {
        PlaylistRef ref = remoteRef(rawSource, rawPlaylistId);
        UserPlaylist existing = playlistRepository
                .findByUserIdAndSourceAndSourceId(userId, ref.source.getValue(), ref.externalId)
                .orElse(null);
        if (existing != null) {
            return UserPlaylistView.from(existing);
        }
        return persistRemotePlaylist(userId, ref, null, fetchRemoteTracks(ref));
    }

    public PlaylistFavoriteStatusView favoriteStatus(Long userId,
                                                       String rawSource,
                                                       String rawPlaylistId) {
        PlaylistRef ref = remoteRef(rawSource, rawPlaylistId);
        UserPlaylist playlist = playlistRepository
                .findByUserIdAndSourceAndSourceId(userId, ref.source.getValue(), ref.externalId)
                .orElse(null);
        return new PlaylistFavoriteStatusView(
                ref.source.getValue(), ref.externalId, playlist != null,
                playlist == null ? null : playlist.getId());
    }

    @Transactional
    public void deleteRemoteFavorite(Long userId, String rawSource, String rawPlaylistId) {
        PlaylistRef ref = remoteRef(rawSource, rawPlaylistId);
        UserPlaylist playlist = playlistRepository
                .findByUserIdAndSourceAndSourceId(userId, ref.source.getValue(), ref.externalId)
                .orElseThrow(() -> new BusinessException(404, "歌单尚未收藏"));
        playlistRepository.delete(playlist);
    }

    private UserPlaylistView persistRemotePlaylist(Long userId,
                                                   PlaylistRef ref,
                                                   String sourceUrl,
                                                   FetchedRemotePlaylist remote) {
        return transactionTemplate.execute(status -> {
            UserPlaylist existing = playlistRepository
                    .findByUserIdAndSourceAndSourceId(userId, ref.source.getValue(), ref.externalId)
                    .orElse(null);
            if (existing != null) {
                return UserPlaylistView.from(existing);
            }

            UserPlaylist entity = new UserPlaylist();
            entity.setUserId(userId);
            entity.setSource(ref.source.getValue());
            entity.setSourceId(ref.externalId);
            entity.setSourceUrl(limit(sourceUrl, 1000));
            applyRemoteMetadata(entity, remote.firstPage);
            entity.setTrackCount(remote.songs.size());
            UserPlaylist saved = playlistRepository.save(entity);
            int trackCount = replacePlaylistItems(saved, ref, remote.songs);
            saved.setTrackCount(trackCount);
            playlistRepository.save(saved);

            log.info("Saved remote playlist {}/{} ({}) for user {}: {} tracks",
                    ref.source.getValue(), ref.externalId, saved.getName(), userId, trackCount);
            return UserPlaylistView.from(saved);
        });
    }

    private PlaylistRef remoteRef(String rawSource, String rawPlaylistId) {
        return new PlaylistRef(
                MusicSource.of(rawSource),
                limit(requireText(rawPlaylistId, "playlistId is required"), 100));
    }

    /**
     * Re-fetch tracks from the remote platform and replace local items.
     * Metadata (name/cover/description/creator) follows remote; track list is remote-wins.
     * Local-only playlists cannot be synced.
     */
    public UserPlaylistView syncFromRemote(Long userId, Long playlistId) {
        UserPlaylist existing = requireOwned(userId, playlistId);
        if (LOCAL_PLAYLIST_SOURCE.equalsIgnoreCase(existing.getSource())) {
            throw new BusinessException(400, "本地歌单不支持从远端同步");
        }

        PlaylistRef ref = resolvePlaylistRef(existing);
        FetchedRemotePlaylist remote = fetchRemoteTracks(ref);
        final String preferredSourceUrl = firstNonBlank(existing.getSourceUrl(), null);

        return transactionTemplate.execute(status -> {
            UserPlaylist playlist = requireOwned(userId, playlistId);
            applyRemoteMetadata(playlist, remote.firstPage);
            if (preferredSourceUrl != null) {
                playlist.setSourceUrl(limit(preferredSourceUrl, 1000));
            }
            // Keep source/sourceId stable; refresh if missing.
            if (trimmedOrNull(playlist.getSource()) == null) {
                playlist.setSource(ref.source.getValue());
            }
            if (trimmedOrNull(playlist.getSourceId()) == null) {
                playlist.setSourceId(ref.externalId);
            }
            int trackCount = replacePlaylistItems(playlist, ref, remote.songs);
            playlist.setTrackCount(trackCount);
            UserPlaylist saved = playlistRepository.save(playlist);

            log.info("Synced playlist {} ({} / {}) for user {}: {} tracks",
                    saved.getId(), ref.source.getValue(), ref.externalId, userId, trackCount);
            return UserPlaylistView.from(saved);
        });
    }

    private PlaylistRef resolvePlaylistRef(UserPlaylist playlist) {
        String sourceUrl = trimmedOrNull(playlist.getSourceUrl());
        if (sourceUrl != null) {
            try {
                return parseShareUrl(sourceUrl);
            } catch (RuntimeException ignored) {
                // Fall through to source + sourceId.
            }
        }
        String source = trimmedOrNull(playlist.getSource());
        String sourceId = trimmedOrNull(playlist.getSourceId());
        if (source == null || sourceId == null || LOCAL_PLAYLIST_SOURCE.equalsIgnoreCase(source)) {
            throw new BusinessException(400, "该歌单没有可同步的远端来源");
        }
        return new PlaylistRef(MusicSource.of(source), sourceId);
    }

    private FetchedRemotePlaylist fetchRemoteTracks(PlaylistRef ref) {
        List<SongSearchItem> allSongs = new ArrayList<>();
        PlaylistDetailView firstPage = fetchPage(ref, 1, IMPORT_PAGE_SIZE);
        if (firstPage == null || firstPage.getList() == null) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                    "empty playlist response from " + ref.source.getValue());
        }
        allSongs.addAll(firstPage.getList());

        Integer total = firstPage.getTotal();
        int targetCount = total != null && total > 0
                ? Math.min(total, MAX_IMPORT_TRACKS)
                : MAX_IMPORT_TRACKS;

        int page = 2;
        while (allSongs.size() < targetCount) {
            PlaylistDetailView next = fetchPage(ref, page, IMPORT_PAGE_SIZE);
            if (next == null || next.getList() == null || next.getList().isEmpty()) {
                break;
            }
            allSongs.addAll(next.getList());
            page++;
            if (page > 200) {
                log.warn("Import safety stop after 200 pages for {}/{}", ref.source.getValue(), ref.externalId);
                break;
            }
        }
        if (allSongs.size() > MAX_IMPORT_TRACKS) {
            allSongs = new ArrayList<>(allSongs.subList(0, MAX_IMPORT_TRACKS));
        }
        return new FetchedRemotePlaylist(firstPage, allSongs);
    }

    private void applyRemoteMetadata(UserPlaylist entity, PlaylistDetailView firstPage) {
        entity.setName(limit(firstNonBlank(firstPage.getName(), firstNonBlank(entity.getName(), "Imported Playlist")), 300));
        entity.setCoverUrl(limit(trimmedOrNull(firstPage.getCoverUrl()), 1000));
        entity.setDescription(limit(trimmedOrNull(firstPage.getDescription()), 2000));
        entity.setCreatorName(limit(trimmedOrNull(firstPage.getCreatorName()), 300));
    }

    private int replacePlaylistItems(UserPlaylist playlist, PlaylistRef ref, List<SongSearchItem> songs) {
        itemRepository.deleteByPlaylistId(playlist.getId());
        // Ensure deletes flush before re-inserts so unique (playlist,source,song) constraints stay happy.
        itemRepository.flush();
        List<UserPlaylistItem> items = new ArrayList<>(songs.size());
        for (int i = 0; i < songs.size(); i++) {
            SongSearchItem song = songs.get(i);
            String songId = trimmedOrNull(song.getId());
            if (songId == null) continue;
            UserPlaylistItem it = new UserPlaylistItem();
            it.setPlaylistId(playlist.getId());
            it.setSource(song.getSource() != null ? song.getSource().getValue() : ref.source.getValue());
            it.setSongId(limit(songId, 100));
            it.setName(limit(firstNonBlank(song.getName(), songId), 300));
            it.setArtist(limit(trimmedOrNull(song.getArtist()), 300));
            it.setAlbum(limit(trimmedOrNull(song.getAlbum()), 300));
            it.setCoverUrl(limit(trimmedOrNull(song.getCoverUrl()), 1000));
            it.setDurationSec(normalizeDuration(song.getDurationSec()));
            it.setSortOrder(i);
            items.add(it);
        }
        if (!items.isEmpty()) {
            itemRepository.saveAll(items);
        }
        return items.size();
    }

    private static final class FetchedRemotePlaylist {
        final PlaylistDetailView firstPage;
        final List<SongSearchItem> songs;

        FetchedRemotePlaylist(PlaylistDetailView firstPage, List<SongSearchItem> songs) {
            this.firstPage = firstPage;
            this.songs = songs;
        }
    }

    public PageView<UserPlaylistView> list(Long userId, int page, int size) {
        Pageable pageable = PageRequest.of(Math.max(page, 0), normalizeSize(size));
        Page<UserPlaylist> result = playlistRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId, pageable);
        return PageView.from(result, UserPlaylistView::from);
    }

    @Transactional
    public UserPlaylistView create(Long userId, PlaylistCreateRequest req) {
        UserPlaylist entity = new UserPlaylist();
        entity.setUserId(userId);
        entity.setSource(LOCAL_PLAYLIST_SOURCE);
        entity.setSourceId("local-" + UUID.randomUUID());
        entity.setName(limit(requireText(req.getName(), "name is required"), 300));
        entity.setDescription(limit(trimmedOrNull(req.getDescription()), 2000));
        entity.setCoverUrl(limit(trimmedOrNull(req.getCoverUrl()), 1000));
        entity.setCreatorName("Me");
        entity.setTrackCount(0);
        return UserPlaylistView.from(playlistRepository.save(entity));
    }

    public UserPlaylistDetailView detail(Long userId, Long playlistId, int page, int size) {
        UserPlaylist playlist = requireOwned(userId, playlistId);

        // 自动同步远程歌单（如果需要）
        playlist = autoSyncIfNeeded(userId, playlist);

        Pageable pageable = PageRequest.of(Math.max(page, 0), normalizeSize(size));
        Page<UserPlaylistItem> items = itemRepository.findByPlaylistIdOrderBySortOrderAscIdAsc(playlist.getId(), pageable);
        return new UserPlaylistDetailView(
                UserPlaylistView.from(playlist),
                PageView.from(items, UserPlaylistItemView::from)
        );
    }

    /**
     * 如果歌单是远程歌单且距离上次更新超过阈值，则自动同步
     */
    private UserPlaylist autoSyncIfNeeded(Long userId, UserPlaylist playlist) {
        // 检查是否启用自动同步
        if (!appProperties.getPlaylist().getAutoSync().isEnabled()) {
            return playlist;
        }

        // 本地歌单不需要同步
        if (LOCAL_PLAYLIST_SOURCE.equalsIgnoreCase(playlist.getSource())) {
            return playlist;
        }

        // 没有source或sourceId的跳过
        if (trimmedOrNull(playlist.getSource()) == null || trimmedOrNull(playlist.getSourceId()) == null) {
            return playlist;
        }

        // 检查是否需要同步（距离上次更新超过配置的时间间隔）
        int intervalHours = appProperties.getPlaylist().getAutoSync().getIntervalHours();
        if (playlist.getUpdatedAt() != null &&
            playlist.getUpdatedAt().isAfter(LocalDateTime.now().minusHours(intervalHours))) {
            log.debug("歌单 {} 最近已同步（{}小时内），跳过自动同步", playlist.getId(), intervalHours);
            return playlist;
        }

        try {
            log.info("自动同步远程歌单: id={}, source={}, sourceId={}",
                    playlist.getId(), playlist.getSource(), playlist.getSourceId());
            syncFromRemote(userId, playlist.getId());
            // 重新加载以获取更新后的数据
            return requireOwned(userId, playlist.getId());
        } catch (Exception e) {
            log.warn("自动同步歌单 {} 失败，使用缓存数据: {}", playlist.getId(), e.getMessage());
            return playlist;
        }
    }

    @Transactional
    public void delete(Long userId, Long playlistId) {
        UserPlaylist playlist = requireOwned(userId, playlistId);
        playlistRepository.delete(playlist);
    }

    @Transactional
    public void removeItem(Long userId, Long playlistId, Long itemId) {
        UserPlaylist playlist = requireOwned(userId, playlistId);
        UserPlaylistItem item = itemRepository.findByIdAndPlaylistId(itemId, playlist.getId())
                .orElseThrow(() -> new BusinessException(404, "Playlist item not found"));
        itemRepository.delete(item);
        long remaining = itemRepository.countByPlaylistId(playlist.getId());
        playlist.setTrackCount((int) remaining);
        playlistRepository.save(playlist);
    }

    @Transactional
    public UserPlaylistItemView addItem(Long userId, Long playlistId, PlaylistItemRequest req) {
        UserPlaylist playlist = requireOwned(userId, playlistId);
        String source = MusicSource.of(requireText(req.getSource(), "source is required")).getValue();
        String songId = limit(requireText(req.getSongId(), "songId is required"), 100);

        return itemRepository.findByPlaylistIdAndSourceAndSongId(playlist.getId(), source, songId)
                .map(UserPlaylistItemView::from)
                .orElseGet(() -> {
                    UserPlaylistItem item = new UserPlaylistItem();
                    item.setPlaylistId(playlist.getId());
                    item.setSource(source);
                    item.setSongId(songId);
                    item.setName(limit(requireText(req.getName(), "name is required"), 300));
                    item.setArtist(limit(trimmedOrNull(req.getArtist()), 300));
                    item.setAlbum(limit(trimmedOrNull(req.getAlbum()), 300));
                    item.setCoverUrl(limit(trimmedOrNull(req.getCoverUrl()), 1000));
                    item.setDurationSec(normalizeDuration(req.getDurationSec()));
                    item.setSortOrder((int) Math.min(itemRepository.countByPlaylistId(playlist.getId()), Integer.MAX_VALUE));

                    UserPlaylistItem saved = itemRepository.save(item);
                    long count = itemRepository.countByPlaylistId(playlist.getId());
                    playlist.setTrackCount((int) Math.min(count, Integer.MAX_VALUE));
                    if (trimmedOrNull(playlist.getCoverUrl()) == null) {
                        playlist.setCoverUrl(limit(trimmedOrNull(req.getCoverUrl()), 1000));
                    }
                    playlistRepository.save(playlist);
                    return UserPlaylistItemView.from(saved);
                });
    }

    @Transactional
    public UserPlaylistView rename(Long userId, Long playlistId, String name) {
        UserPlaylist playlist = requireOwned(userId, playlistId);
        playlist.setName(limit(requireText(name, "name is required"), 300));
        return UserPlaylistView.from(playlistRepository.save(playlist));
    }

    private UserPlaylist requireOwned(Long userId, Long playlistId) {
        return playlistRepository.findByIdAndUserId(playlistId, userId)
                .orElseThrow(() -> new BusinessException(404, "Playlist not found"));
    }

    private PlaylistDetailView fetchPage(PlaylistRef ref, int page, int pageSize) {
        switch (ref.source) {
            case QISHUI:
                return qishui.fetchPlaylistDetail(ref.externalId, page, pageSize);
            case QQ:
                return qq.fetchPlaylistDetail(ref.externalId, page, pageSize);
            case NETEASE:
                return netease.fetchPlaylistDetail(ref.externalId, page, pageSize);
            case KUWO:
                return kuwo.fetchPlaylistDetail(ref.externalId, page, pageSize);
            default:
                throw new MusicBusinessException(MusicErrorCode.INVALID_SOURCE,
                        "import not supported for " + ref.source.getValue());
        }
    }

    /**
     * Visible for tests.
     */
    PlaylistRef parseShareUrl(String rawUrl) {
        String url = rawUrl.trim();
        // Strip surrounding noise that mobile apps often include in share text.
        Matcher urlExtract = Pattern.compile("https?://[\\w./?%#=&\\-+:]+").matcher(url);
        if (urlExtract.find()) {
            url = urlExtract.group();
        }

        if (QishuiShareClient.isShareHost(url)) {
            return new PlaylistRef(MusicSource.QISHUI, qishui.resolveShareUrl(url));
        }
        PlaylistRef ref = matchKnownHost(url);
        if (ref != null) return ref;

        HttpUrl candidate = HttpUrl.parse(url);
        if (!trustedLegacyShare(candidate)) {
            throw new MusicBusinessException(MusicErrorCode.INVALID_SOURCE, "unsupported playlist share host");
        }
        // Short-link: every hop is restricted to the supported public music hosts.
        String resolved = followRedirects(url);
        if (resolved != null && !resolved.equals(url)) {
            ref = matchKnownHost(resolved);
            if (ref != null) return ref;
        }

        throw new MusicBusinessException(MusicErrorCode.INVALID_SOURCE,
                "unrecognised playlist url: " + rawUrl);
    }

    private PlaylistRef matchKnownHost(String url) {
        // Move "#" fragment payload (e.g. https://music.163.com/#/playlist?id=123)
        // into the query so HttpUrl can see the params.
        String hashFlattened = url.replaceFirst("#/", "");
        HttpUrl parsed = HttpUrl.parse(hashFlattened);
        if (!trustedLegacyShare(parsed)) return null;
        String host = parsed.host().toLowerCase();
        String path = parsed.encodedPath();

        if (isDomain(host, "163.com") || isDomain(host, "163cn.tv")) {
            String id = parsed.queryParameter("id");
            if (id != null && id.matches("\\d+")) {
                return new PlaylistRef(MusicSource.NETEASE, id);
            }
            Matcher m = Pattern.compile("/playlist/(\\d+)").matcher(path);
            if (m.find()) {
                return new PlaylistRef(MusicSource.NETEASE, m.group(1));
            }
            return null;
        }

        if (isDomain(host, "qq.com")) {
            Matcher m = QQ_PATH_ID.matcher(path);
            if (m.find()) {
                return new PlaylistRef(MusicSource.QQ, m.group(1));
            }
            String id = parsed.queryParameter("id");
            if (id != null && id.matches("\\d+")) {
                return new PlaylistRef(MusicSource.QQ, id);
            }
            String diss = parsed.queryParameter("disstid");
            if (diss != null && diss.matches("\\d+")) {
                return new PlaylistRef(MusicSource.QQ, diss);
            }
            return null;
        }

        return null;
    }

    private static boolean isDomain(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    private static boolean trustedLegacyShare(HttpUrl url) {
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                || (url.port() != 443 && url.port() != 80)) return false;
        String host = url.host();
        return isDomain(host, "qq.com") || isDomain(host, "163.com") || isDomain(host, "163cn.tv");
    }

    private String followRedirects(String raw) {
        if (okHttpClient == null) return null;
        OkHttpClient client = okHttpClient.newBuilder().followRedirects(false).followSslRedirects(false)
                .callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build();
        HttpUrl url = HttpUrl.parse(raw);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        try {
            for (int hop = 0; hop < 5 && trustedLegacyShare(url) && System.nanoTime() < deadline; hop++) {
                okhttp3.Call call = client.newCall(new Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").get().build());
                call.timeout().timeout(Math.max(1, Math.min(java.util.concurrent.TimeUnit.SECONDS.toNanos(3), deadline - System.nanoTime())), java.util.concurrent.TimeUnit.NANOSECONDS);
                try (Response response = call.execute()) {
                    if (!response.isRedirect()) return response.isSuccessful() ? url.toString() : null;
                    url = url.resolve(response.header("Location", ""));
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            log.debug("Cannot resolve playlist redirect: {}", ignored.getClass().getSimpleName());
        }
        return null;
    }

    private static String firstNonBlank(String first, String fallback) {
        String v = trimmedOrNull(first);
        return v != null ? v : fallback;
    }

    private static String trimmedOrNull(String value) {
        if (value == null) return null;
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static String limit(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) return value;
        return value.substring(0, maxLen);
    }

    private static String requireText(String value, String message) {
        String t = trimmedOrNull(value);
        if (t == null) throw new BusinessException(400, message);
        return t;
    }

    private static int normalizeSize(int size) {
        if (size <= 0) return DEFAULT_PAGE_SIZE;
        return Math.min(size, MAX_PAGE_SIZE);
    }

    private static Integer normalizeDuration(Integer durationSec) {
        if (durationSec == null || durationSec <= 0) return null;
        return durationSec;
    }

    static final class PlaylistRef {
        final MusicSource source;
        final String externalId;

        PlaylistRef(MusicSource source, String externalId) {
            this.source = source;
            this.externalId = externalId;
        }
    }
}
