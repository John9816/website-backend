package com.example.website.module.music.infrastructure.persistence;

import com.example.website.module.music.domain.UserPlaylist;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserPlaylistRepository extends JpaRepository<UserPlaylist, Long> {

    Page<UserPlaylist> findByUserIdOrderByCreatedAtDescIdDesc(Long userId, Pageable pageable);

    List<UserPlaylist> findByUserIdOrderByCreatedAtAscIdAsc(Long userId);

    long countByUserId(Long userId);

    Optional<UserPlaylist> findByIdAndUserId(Long id, Long userId);

    Optional<UserPlaylist> findByUserIdAndSourceAndSourceId(Long userId, String source, String sourceId);
}
