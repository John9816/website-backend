package com.example.website.module.notification.application;

import com.example.website.module.identity.infrastructure.persistence.UserRepository;
import com.example.website.module.notification.api.dto.NotificationView;
import com.example.website.module.notification.domain.Notification;
import com.example.website.module.notification.infrastructure.persistence.NotificationRepository;
import com.example.website.shared.dto.PageView;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class NotificationService {
    private final NotificationRepository repository;
    private final UserRepository userRepository;

    /** Internal API for other modules. */
    @Transactional
    public Notification send(Long userId, String type, String title, String content, String link) {
        Notification n = new Notification();
        n.setUserId(userId); n.setType(type); n.setTitle(title);
        n.setContent(content); n.setLink(link); n.setRead(false);
        return repository.save(n);
    }

    /** userId null = broadcast to all users. Returns number sent. */
    @Transactional
    public int sendTo(Long userId, String type, String title, String content, String link) {
        if (userId != null) { send(userId, type, title, content, link); return 1; }
        List<Long> ids = userRepository.findAll().stream()
                .map(u -> u.getId()).collect(Collectors.toList());
        ids.forEach(id -> send(id, type, title, content, link));
        return ids.size();
    }

    public PageView<NotificationView> list(Long userId, boolean unreadOnly, int page, int size) {
        PageRequest pr = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)));
        return PageView.from(unreadOnly
                ? repository.findByUserIdAndReadFalseOrderByCreatedAtDesc(userId, pr)
                : repository.findByUserIdOrderByCreatedAtDesc(userId, pr),
                NotificationView::from);
    }

    public long unreadCount(Long userId) { return repository.countByUserIdAndReadFalse(userId); }

    @Transactional
    public void markRead(Long userId, Long id) {
        repository.findById(id)
                .filter(n -> n.getUserId().equals(userId))
                .ifPresent(n -> { n.setRead(true); repository.save(n); });
    }

    @Transactional
    public int markAllRead(Long userId) { return repository.markAllRead(userId); }
}
