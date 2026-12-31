package com.example.website.module.editor.application;

import com.example.website.module.editor.domain.EditorPresence;
import com.example.website.module.editor.infrastructure.persistence.EditorPresenceRepository;
import lombok.RequiredArgsConstructor;

import java.util.*;

@RequiredArgsConstructor
class EditorPresenceService {

    private static final long PRESENCE_TTL_MS = 60_000L;

    private final EditorPresenceRepository presenceRepo;

    // ================================================================== 在线 / 心跳
    Map<String, Object> presence() {
        long now = System.currentTimeMillis();
        List<EditorPresence> all = presenceRepo.findAll();
        Map<String, Object> out = new LinkedHashMap<>();
        List<EditorPresence> expired = new ArrayList<>();
        for (EditorPresence p : all) {
            if (p.getAt() != null && now - p.getAt() < PRESENCE_TTL_MS) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("name", p.getName()); v.put("at", p.getAt()); v.put("docId", p.getDocId());
                out.put(String.valueOf(p.getUserId()), v);
            } else {
                expired.add(p);
            }
        }
        if (!expired.isEmpty()) presenceRepo.deleteAll(expired);
        return out;
    }

    Map<String, Object> heartbeat(Long userId, String username, String docId) {
        EditorPresence p = presenceRepo.findById(userId).orElseGet(EditorPresence::new);
        p.setUserId(userId); p.setName(username != null ? username : String.valueOf(userId));
        p.setDocId(docId); p.setAt(System.currentTimeMillis());
        presenceRepo.save(p);
        return presence();
    }
}
