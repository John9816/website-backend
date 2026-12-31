package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import lombok.RequiredArgsConstructor;

import java.util.*;

import static com.example.website.module.editor.application.EditorValues.*;

@RequiredArgsConstructor
class EditorTemplateService {

    private final EditorStore store;

    // ================================================================== 模板
    List<Object> listTemplates(Long userId) {
        return store.readColl(userId, EditorStore.Coll.TEMPLATES);
    }

    Map<String, Object> getTemplate(Long userId, String id) {
        for (Object o : store.readColl(userId, EditorStore.Coll.TEMPLATES)) {
            Map<String, Object> t = asMap(o);
            if (id.equals(str(t.get("id")))) return t;
        }
        throw new BusinessException(404, "模板不存在");
    }

    Map<String, Object> createTemplate(Long userId, Map<String, Object> body) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.TEMPLATES);
        Map<String, Object> item = new LinkedHashMap<>(body);
        item.put("id", newId());
        if (!item.containsKey("createdAt")) item.put("createdAt", nowISO());
        item.put("updatedAt", nowISO());
        list.add(item);
        store.writeColl(userId, EditorStore.Coll.TEMPLATES, list);
        return item;
    }

    Map<String, Object> updateTemplate(Long userId, String id, Map<String, Object> body) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.TEMPLATES);
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> t = asMap(list.get(i));
            if (id.equals(str(t.get("id")))) {
                Map<String, Object> merged = new LinkedHashMap<>(t);
                merged.putAll(body); merged.put("id", id); merged.put("updatedAt", nowISO());
                list.set(i, merged);
                store.writeColl(userId, EditorStore.Coll.TEMPLATES, list);
                return merged;
            }
        }
        throw new BusinessException(404, "模板不存在");
    }

    Map<String, Object> removeTemplate(Long userId, String id) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.TEMPLATES);
        boolean removed = list.removeIf(t -> id.equals(str(asMap(t).get("id"))));
        if (!removed) throw new BusinessException(404, "模板不存在");
        store.writeColl(userId, EditorStore.Coll.TEMPLATES, list);
        Map<String, Object> r = new LinkedHashMap<>(); r.put("id", id); return r;
    }
}
