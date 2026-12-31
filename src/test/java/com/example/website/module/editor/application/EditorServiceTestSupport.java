package com.example.website.module.editor.application;

import com.example.website.module.editor.infrastructure.persistence.EditorPresenceRepository;
import com.example.website.module.editor.infrastructure.persistence.EditorShareRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 用内存 Map 模拟 EditorStore 的 readColl/writeColl/findOwnerOfDoc 行为。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
abstract class EditorServiceTestSupport {

    static final long OWNER = 2L;
    static final long APPLICANT = 4L;
    static final String DOC_ID = "bd56131e78a4";

    @Mock EditorStore store;
    @Mock EditorShareRepository shareRepo;
    @Mock EditorPresenceRepository presenceRepo;
    @Mock JdbcTemplate jdbcTemplate;

    ObjectMapper mapper = new ObjectMapper();
    EditorService service;

    // userId -> (Coll name -> JSON string)
    Map<Long, Map<String, String>> mem = new HashMap<>();

    @BeforeEach
    void setUp() {
        mem.put(OWNER, new HashMap<>());
        mem.put(APPLICANT, new HashMap<>());

        // 所有者有一篇文档
        List<Object> docs = new ArrayList<>();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", DOC_ID); doc.put("title", "自制卡丁车"); doc.put("content", "内容正文");
        docs.add(doc);
        put(OWNER, "DOCS", docs);

        // readColl: 从 mem 读
        when(store.readColl(anyLong(), any(EditorStore.Coll.class))).thenAnswer(inv -> {
            long uid = inv.getArgument(0);
            EditorStore.Coll coll = inv.getArgument(1);
            String json = mem.getOrDefault(uid, new HashMap<>()).get(coll.name());
            if (json == null) return new ArrayList<Object>();
            return mapper.readValue(json, List.class);
        });
        // writeColl: 写回 mem
        doAnswer(inv -> {
            long uid = inv.getArgument(0);
            EditorStore.Coll coll = inv.getArgument(1);
            List<?> value = inv.getArgument(2);
            mem.computeIfAbsent(uid, k -> new HashMap<>()).put(coll.name(), mapper.writeValueAsString(value));
            return null;
        }).when(store).writeColl(anyLong(), any(EditorStore.Coll.class), anyList());

        // findOwnerOfDoc: 反查
        when(store.findOwnerOfDoc(anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            for (Map.Entry<Long, Map<String, String>> e : mem.entrySet()) {
                String json = e.getValue().get("DOCS");
                if (json == null) continue;
                for (Object o : mapper.readValue(json, List.class)) {
                    if (id.equals(String.valueOf(((Map) o).get("id")))) return e.getKey();
                }
            }
            return null;
        });

        service = new EditorService(store, shareRepo, presenceRepo, mapper, jdbcTemplate, mock(com.example.website.module.assets.application.R2ImageClient.class));
    }

    void put(long uid, String coll, List<Object> v) {
        try { mem.computeIfAbsent(uid, k -> new HashMap<>()).put(coll, mapper.writeValueAsString(v)); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> get(long uid, String coll) {
        try {
            String json = mem.getOrDefault(uid, new HashMap<>()).get(coll);
            return json == null ? new ArrayList<>() : mapper.readValue(json, List.class);
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
