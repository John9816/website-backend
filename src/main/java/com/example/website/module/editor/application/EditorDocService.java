package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import com.example.website.module.editor.domain.EditorShare;
import com.example.website.module.editor.infrastructure.persistence.EditorShareRepository;
import lombok.RequiredArgsConstructor;

import java.util.*;
import java.util.stream.Collectors;

import static com.example.website.module.editor.application.EditorValues.*;

@RequiredArgsConstructor
class EditorDocService {

    private static final int MAX_DOCS = 2000;

    private final EditorStore store;
    private final EditorShareRepository shareRepo;
    private final EditorCollabService collab;

    // ================================================================== 文档

    /** 按授权记录，从所有者行里取出原文档；文档被删或授权失效返回 null。 */
    private Map<String, Object> grantedDoc(Map<String, Object> grant) {
        Long owner = parseLong(grant.get("ownerId"));
        String docId = str(grant.get("docId"));
        if (owner == null || docId == null) return null;
        for (Object o : store.readColl(owner, EditorStore.Coll.DOCS)) {
            Map<String, Object> d = asMap(o);
            if (docId.equals(str(d.get("id")))) return d;
        }
        return null;
    }

    /** 列表：返回摘要卡片（自己的文档 + 别人授权给我的只读文档） */
    List<Object> listDocs(Long userId) {
        List<Object> docs = store.readColl(userId, EditorStore.Coll.DOCS);
        List<Object> out = new ArrayList<>();
        for (Object o : docs) {
            Map<String, Object> d = asMap(o);
            Map<String, Object> item = docCard(d);
            item.put("permission", "owner");
            out.add(item);
        }
        // 被授权给我的文档
        for (Map<String, Object> grant : collab.myActiveGrants(userId)) {
            Map<String, Object> d = grantedDoc(grant);
            if (d == null) continue;
            Map<String, Object> item = docCard(d);
            String role = str(grant.get("role"));
            item.put("permission", role == null ? "viewer" : role);
            item.put("readOnly", !"editor".equals(role));
            item.put("granted", true);
            item.put("ownerName", str(grant.get("ownerName")));
            out.add(item);
        }
        return out;
    }

    /** 单篇文档 -> 列表摘要卡片 */
    private Map<String, Object> docCard(Map<String, Object> d) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", d.get("id"));
        item.put("title", d.get("title"));
        item.put("parentId", d.get("parentId") != null ? d.get("parentId") : null);
        item.put("updatedAt", d.get("updatedAt"));
        item.put("createdAt", d.get("createdAt"));
        item.put("favorite", bool(d.get("favorite")));
        item.put("lastVisitedAt", d.get("lastVisitedAt") != null ? d.get("lastVisitedAt") : null);
        Map<String, Object> share = asMap(d.get("share"));
        item.put("shared", bool(share.get("enabled")));
        item.put("excerpt", excerptOf(d.get("content"), 120));
        return item;
    }

    /** 新建 */
    Map<String, Object> createDoc(Long userId, Map<String, Object> body) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.DOCS);
        String parentId = body.get("parentId") == null ? null : str(body.get("parentId"));
        if (parentId != null && list.stream().noneMatch(d -> parentId.equals(str(asMap(d).get("id"))))) {
            throw new BusinessException(400, "父文档不存在");
        }
        if (list.size() >= MAX_DOCS) throw new BusinessException(400, "文档数量已达上限");
        String title = body.get("title") == null ? "未命名文档" : str(body.get("title"));
        if (title.length() > 120) title = title.substring(0, 120);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", newId());
        doc.put("title", title);
        doc.put("content", body.get("content"));
        doc.put("parentId", parentId);
        doc.put("favorite", false);
        doc.put("lastVisitedAt", null);
        doc.put("share", null);
        doc.put("createdAt", nowISO());
        doc.put("updatedAt", nowISO());
        list.add(doc);
        store.writeColl(userId, EditorStore.Coll.DOCS, list);
        return doc;
    }

    /** 单篇读取：自己的文档，或别人授权给我的文档（只读） */
    Map<String, Object> getDoc(Long userId, String id) {
        for (Object o : store.readColl(userId, EditorStore.Coll.DOCS)) {
            Map<String, Object> d = asMap(o);
            if (id.equals(str(d.get("id")))) {
                Map<String, Object> r = new LinkedHashMap<>(d);
                r.put("permission", "owner");
                return r;
            }
        }
        for (Map<String, Object> grant : collab.myActiveGrants(userId)) {
            if (!id.equals(str(grant.get("docId")))) continue;
            Map<String, Object> d = grantedDoc(grant);
            if (d != null) {
                Map<String, Object> r = new LinkedHashMap<>(d);
                String role = str(grant.get("role"));
                r.put("permission", role == null ? "viewer" : role);
                r.put("readOnly", !"editor".equals(role));
                r.put("granted", true);
                r.put("ownerName", str(grant.get("ownerName")));
                return r;
            }
        }
        throw new BusinessException(404, "文档不存在");
    }

    private Map<String, Object> findDoc(Long userId, String id) {
        for (Object o : store.readColl(userId, EditorStore.Coll.DOCS)) {
            Map<String, Object> d = asMap(o);
            if (id.equals(str(d.get("id")))) return d;
        }
        throw new BusinessException(404, "文档不存在");
    }

    /** 更新（PUT/PATCH）：标题、正文、收藏、最近访问、移动 */
    Map<String, Object> updateDoc(Long userId, String id, Map<String, Object> body) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.DOCS);
        int idx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (id.equals(str(asMap(list.get(i)).get("id")))) { idx = i; break; }
        }
        if (idx < 0) {
            // 文档不在自己名下：若是被授权的只读文档，明确拒绝修改；否则不存在。
            for (Map<String, Object> grant : collab.myActiveGrants(userId)) {
                if (id.equals(str(grant.get("docId"))) && grantedDoc(grant) != null) {
                    throw new BusinessException(403, "这是别人分享给你的只读文档，无法修改");
                }
            }
            throw new BusinessException(404, "文档不存在");
        }
        Map<String, Object> doc = asMap(list.get(idx));
        boolean edited = false;
        if (body.get("title") instanceof String) {
            String t = (String) body.get("title");
            doc.put("title", t.length() > 120 ? t.substring(0, 120) : t);
            edited = true;
        }
        if (body.containsKey("content")) { doc.put("content", body.get("content")); edited = true; }
        if (body.get("favorite") instanceof Boolean) doc.put("favorite", body.get("favorite"));
        if (body.containsKey("lastVisitedAt")) doc.put("lastVisitedAt", body.get("lastVisitedAt"));
        if (body.containsKey("parentId")) {
            String pid = body.get("parentId") == null ? null : str(body.get("parentId"));
            if (pid != null) {
                if (pid.equals(id)) throw new BusinessException(400, "不能移动到自身之下");
                // 防环：目标不能是自身后代
                String cur = pid;
                Set<String> seen = new HashSet<>();
                while (cur != null) {
                    if (id.equals(cur)) throw new BusinessException(400, "不能移动到自身或其子文档下");
                    if (seen.contains(cur)) break;
                    seen.add(cur);
                    String finalCur = cur;
                    Optional<Object> parent = list.stream().filter(d -> finalCur.equals(str(asMap(d).get("id")))).findFirst();
                    cur = parent.map(d -> str(asMap(d).get("parentId"))).orElse(null);
                }
            }
            doc.put("parentId", pid);
        }
        if (edited) doc.put("updatedAt", nowISO());
        list.set(idx, doc);
        store.writeColl(userId, EditorStore.Coll.DOCS, list);
        return doc;
    }

    /** 删除：级联删除自身及所有子孙，写入回收站，清理分享映射 */
    Map<String, Object> deleteDoc(Long userId, String id, String fileDirForShare) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.DOCS);
        Set<String> toDelete = new LinkedHashSet<>();
        toDelete.add(id);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Object o : list) {
                Map<String, Object> d = asMap(o);
                String pid = str(d.get("parentId"));
                String did = str(d.get("id"));
                if (pid != null && toDelete.contains(pid) && !toDelete.contains(did)) {
                    toDelete.add(did); changed = true;
                }
            }
        }
        List<Object> removed = list.stream().filter(o -> toDelete.contains(str(asMap(o).get("id")))).collect(Collectors.toList());
        List<Object> remaining = list.stream().filter(o -> !toDelete.contains(str(asMap(o).get("id")))).collect(Collectors.toList());

        List<String> tokens = new ArrayList<>();
        for (Object o : removed) {
            String t = str(asMap(asMap(o).get("share")).get("token"));
            if (t != null) tokens.add(t);
        }
        // 回收站快照
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("id", newId());
        batch.put("at", nowISO());
        batch.put("reason", "delete");
        batch.put("docs", removed);
        batch.put("shareTokens", tokens);
        pushTrash(userId, batch);

        store.writeColl(userId, EditorStore.Coll.DOCS, remaining);
        for (String t : tokens) shareRepo.deleteByToken(t);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("count", removed.size());
        r.put("trashId", batch.get("id"));
        return r;
    }

    // ================================================================== 分享
    Map<String, Object> getShareState(Long userId, String id) {
        Map<String, Object> doc = findDoc(userId, id);
        Map<String, Object> cur = asMap(doc.get("share"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("enabled", bool(cur.get("enabled")));
        r.put("token", cur.get("token") != null ? cur.get("token") : null);
        r.put("views", cur.get("views") != null ? cur.get("views") : 0);
        r.put("createdAt", cur.get("createdAt"));
        r.put("path", cur.get("token") != null ? "#/s/" + cur.get("token") : null);
        return r;
    }

    Map<String, Object> enableShare(Long userId, String id) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.DOCS);
        int idx = -1;
        for (int i = 0; i < list.size(); i++) if (id.equals(str(asMap(list.get(i)).get("id")))) { idx = i; break; }
        if (idx < 0) throw new BusinessException(404, "文档不存在");
        Map<String, Object> doc = asMap(list.get(idx));
        Map<String, Object> cur = asMap(doc.get("share"));
        String token = cur.get("token") != null ? str(cur.get("token")) : Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(12));
        Map<String, Object> share = new LinkedHashMap<>();
        share.put("token", token);
        share.put("enabled", true);
        share.put("views", cur.get("views") != null ? cur.get("views") : 0);
        share.put("createdAt", cur.get("createdAt") != null ? cur.get("createdAt") : nowISO());
        share.put("updatedAt", nowISO());
        doc.put("share", share);
        list.set(idx, doc);
        store.writeColl(userId, EditorStore.Coll.DOCS, list);
        // 全局 token 映射
        Optional<EditorShare> exist = shareRepo.findByToken(token);
        EditorShare es = exist.orElseGet(EditorShare::new);
        es.setToken(token); es.setUserId(userId); es.setDocId(id);
        if (es.getCreatedAt() == null) es.setCreatedAt(java.time.LocalDateTime.now());
        shareRepo.save(es);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("enabled", true); r.put("token", token);
        r.put("views", share.get("views")); r.put("createdAt", share.get("createdAt"));
        r.put("path", "#/s/" + token);
        return r;
    }

    Map<String, Object> disableShare(Long userId, String id) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.DOCS);
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> doc = asMap(list.get(i));
            if (id.equals(str(doc.get("id")))) {
                Map<String, Object> cur = asMap(doc.get("share"));
                if (!cur.isEmpty()) {
                    cur.put("enabled", false); cur.put("updatedAt", nowISO());
                    doc.put("share", cur);
                    list.set(i, doc);
                    store.writeColl(userId, EditorStore.Coll.DOCS, list);
                }
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("enabled", false); r.put("token", cur.get("token"));
                return r;
            }
        }
        throw new BusinessException(404, "文档不存在");
    }

    /** 公开分享读取（无鉴权，凭 token） */
    Map<String, Object> readShared(String token) {
        Optional<EditorShare> esOpt = shareRepo.findByToken(token);
        if (!esOpt.isPresent()) throw new BusinessException(404, "分享链接不存在或已被关闭");
        Long owner = esOpt.get().getUserId();
        String docId = esOpt.get().getDocId();
        List<Object> list = store.readColl(owner, EditorStore.Coll.DOCS);
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> doc = asMap(list.get(i));
            if (docId != null && docId.equals(str(doc.get("id")))) {
                Map<String, Object> share = asMap(doc.get("share"));
                if (!bool(share.get("enabled")) || !token.equals(str(share.get("token")))) break;
                share.put("views", ((Number) share.getOrDefault("views", 0)).longValue() + 1);
                doc.put("share", share);
                list.set(i, doc);
                store.writeColl(owner, EditorStore.Coll.DOCS, list);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("title", doc.get("title")); r.put("content", doc.get("content"));
                r.put("createdAt", doc.get("createdAt")); r.put("updatedAt", doc.get("updatedAt"));
                r.put("views", share.get("views"));
                return r;
            }
        }
        throw new BusinessException(404, "分享链接不存在或已被关闭");
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new Random(System.nanoTime()).nextBytes(b);
        return b;
    }

    // ================================================================== 回收站
    private void pushTrash(Long userId, Map<String, Object> batch) {
        List<Object> batches = store.readColl(userId, EditorStore.Coll.TRASH);
        batches.add(batch);
        while (batches.size() > 50) batches.remove(0);
        store.writeColl(userId, EditorStore.Coll.TRASH, batches);
    }

    List<Object> listTrash(Long userId) {
        List<Object> batches = store.readColl(userId, EditorStore.Coll.TRASH);
        batches.sort((a, b) -> str(asMap(b).get("at")).compareTo(str(asMap(a).get("at"))));
        return batches;
    }

    Map<String, Object> restoreTrash(Long userId, String batchId) {
        List<Object> batches = store.readColl(userId, EditorStore.Coll.TRASH);
        int idx = -1;
        for (int i = 0; i < batches.size(); i++) if (batchId.equals(str(asMap(batches.get(i)).get("id")))) { idx = i; break; }
        if (idx < 0) throw new BusinessException(404, "回收站记录不存在");
        Map<String, Object> batch = asMap(batches.get(idx));
        List<Object> docs = store.readColl(userId, EditorStore.Coll.DOCS);
        Set<String> existing = docs.stream().map(d -> str(asMap(d).get("id"))).collect(Collectors.toSet());
        Set<String> batchDocIds = ((List<?>) batch.getOrDefault("docs", new ArrayList<>())).stream()
                .map(d -> str(asMap(d).get("id"))).collect(Collectors.toSet());
        int restored = 0;
        for (Object snapO : (List<?>) batch.getOrDefault("docs", new ArrayList<>())) {
            Map<String, Object> snap = new LinkedHashMap<>(asMap(snapO));
            String sid = str(snap.get("id"));
            if (existing.contains(sid)) continue;
            String pid = str(snap.get("parentId"));
            boolean parentOk = pid == null || existing.contains(pid) || batchDocIds.contains(pid);
            snap.put("parentId", parentOk ? pid : null);
            docs.add(snap);
            existing.add(sid);
            restored++;
        }
        store.writeColl(userId, EditorStore.Coll.DOCS, docs);
        // 恢复分享 token 映射
        for (Object t : (List<?>) batch.getOrDefault("shareTokens", new ArrayList<>())) {
            String token = str(t);
            if (token == null || shareRepo.findByToken(token).isPresent()) continue;
            EditorShare es = new EditorShare();
            es.setToken(token); es.setUserId(userId);
            es.setCreatedAt(java.time.LocalDateTime.now());
            shareRepo.save(es);
        }
        batches.remove(idx);
        store.writeColl(userId, EditorStore.Coll.TRASH, batches);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("restored", restored);
        return r;
    }

    Map<String, Object> purgeTrash(Long userId, String batchId) {
        List<Object> batches = store.readColl(userId, EditorStore.Coll.TRASH);
        boolean removed = batches.removeIf(b -> batchId.equals(str(asMap(b).get("id"))));
        if (!removed) throw new BusinessException(404, "回收站记录不存在");
        store.writeColl(userId, EditorStore.Coll.TRASH, batches);
        Map<String, Object> r = new LinkedHashMap<>(); r.put("id", batchId); return r;
    }

    // ================================================================== 统计
    Map<String, Object> stats(Long userId) {
        List<Object> docs = store.readColl(userId, EditorStore.Coll.DOCS);
        long chars = 0;
        for (Object d : docs) {
            Object c = asMap(d).get("content");
            chars += c == null ? 0 : String.valueOf(c).length();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("docs", docs.size());
        r.put("favorites", docs.stream().filter(d -> bool(asMap(d).get("favorite"))).count());
        r.put("shared", docs.stream().filter(d -> bool(asMap(asMap(d).get("share")).get("enabled"))).count());
        r.put("comments", store.readColl(userId, EditorStore.Coll.COMMENTS).size());
        r.put("notifications", store.readColl(userId, EditorStore.Coll.NOTIFICATIONS).size());
        r.put("trashBatches", store.readColl(userId, EditorStore.Coll.TRASH).size());
        r.put("totalChars", chars);
        return r;
    }
}
