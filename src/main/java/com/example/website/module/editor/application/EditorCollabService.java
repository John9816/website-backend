package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.stream.Collectors;

import static com.example.website.module.editor.application.EditorValues.*;

@RequiredArgsConstructor
@Slf4j
class EditorCollabService {

    private final EditorStore store;
    private final JdbcTemplate jdbcTemplate;

    // ================================================================== 通知
    private void addNotification(Long userId, Map<String, Object> note) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.NOTIFICATIONS);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", newId());
        item.put("type", note.get("type") != null ? note.get("type") : "system");
        item.put("docId", note.get("docId"));
        item.put("docTitle", note.get("docTitle") != null ? note.get("docTitle") : "");
        item.put("actor", note.get("actor") != null ? note.get("actor") : "");
        String text = str(note.get("text"));
        item.put("text", text == null ? "" : (text.length() > 300 ? text.substring(0, 300) : text));
        item.put("read", false);
        item.put("createdAt", nowISO());
        list.add(item);
        while (list.size() > 500) list.remove(0);
        store.writeColl(userId, EditorStore.Coll.NOTIFICATIONS, list);
    }

    List<Object> listNotifications(Long userId, boolean unreadOnly) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.NOTIFICATIONS);
        if (unreadOnly) list = list.stream().filter(n -> !bool(asMap(n).get("read"))).collect(Collectors.toList());
        list.sort((a, b) -> str(asMap(b).get("createdAt")).compareTo(str(asMap(a).get("createdAt"))));
        return list;
    }

    Map<String, Object> readAllNotifications(Long userId, List<String> ids) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.NOTIFICATIONS);
        Set<String> set = (ids != null && !ids.isEmpty()) ? new HashSet<>(ids) : null;
        boolean changed = false;
        for (Object o : list) {
            Map<String, Object> n = asMap(o);
            if ((set == null || set.contains(str(n.get("id")))) && !bool(n.get("read"))) {
                n.put("read", true); changed = true;
            }
        }
        if (changed) store.writeColl(userId, EditorStore.Coll.NOTIFICATIONS, list);
        long read = list.stream().filter(n -> bool(asMap(n).get("read"))).count();
        Map<String, Object> r = new LinkedHashMap<>(); r.put("read", read); return r;
    }

    // ================================================================== 评论
    List<Object> listComments(Long userId, String docId) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.COMMENTS);
        if (docId != null) list = list.stream().filter(c -> docId.equals(str(asMap(c).get("docId")))).collect(Collectors.toList());
        return list;
    }

    Map<String, Object> addComment(Long userId, String docId, String text, String username) {
        if (docId == null) throw new BusinessException(400, "缺少文档 id");
        if (text == null || text.trim().isEmpty()) throw new BusinessException(400, "评论内容不能为空");
        List<Object> list = store.readColl(userId, EditorStore.Coll.COMMENTS);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", newId()); item.put("docId", docId);
        item.put("author", username != null ? username : ""); item.put("authorId", userId);
        String t = text.length() > 2000 ? text.substring(0, 2000) : text;
        item.put("text", t); item.put("createdAt", nowISO()); item.put("replies", new ArrayList<>());
        list.add(item);
        store.writeColl(userId, EditorStore.Coll.COMMENTS, list);
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("type", "comment"); note.put("docId", docId);
        note.put("actor", username); note.put("text", "你发表了一条评论");
        addNotification(userId, note);
        return item;
    }

    Map<String, Object> replyComment(Long userId, String commentId, String text, String username) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.COMMENTS);
        for (Object o : list) {
            Map<String, Object> c = asMap(o);
            if (commentId.equals(str(c.get("id")))) {
                List<Object> replies = new ArrayList<>(c.get("replies") instanceof List ? (List<Object>) c.get("replies") : new ArrayList<>());
                Map<String, Object> rp = new LinkedHashMap<>();
                rp.put("id", newId()); rp.put("author", username != null ? username : ""); rp.put("authorId", userId);
                String t = text == null ? "" : (text.length() > 2000 ? text.substring(0, 2000) : text);
                rp.put("text", t); rp.put("createdAt", nowISO());
                replies.add(rp); c.put("replies", replies);
                store.writeColl(userId, EditorStore.Coll.COMMENTS, list);
                return c;
            }
        }
        throw new BusinessException(404, "评论不存在");
    }

    Map<String, Object> deleteComment(Long userId, String commentId) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.COMMENTS);
        boolean removed = list.removeIf(c -> commentId.equals(str(asMap(c).get("id"))));
        if (!removed) throw new BusinessException(404, "评论不存在或无权限");
        store.writeColl(userId, EditorStore.Coll.COMMENTS, list);
        Map<String, Object> r = new LinkedHashMap<>(); r.put("id", commentId); return r;
    }

    // ================================================================== 提及
    List<Object> listMentions(Long userId, boolean unreadOnly) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.MENTIONS);
        if (unreadOnly) list = list.stream().filter(m -> !bool(asMap(m).get("read"))).collect(Collectors.toList());
        list.sort((a, b) -> str(asMap(b).get("createdAt")).compareTo(str(asMap(a).get("createdAt"))));
        return list;
    }

    Map<String, Object> addMention(Long userId, Map<String, Object> body, String username) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.MENTIONS);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", newId()); item.put("docId", body.get("docId"));
        item.put("docTitle", body.get("docTitle") != null ? body.get("docTitle") : "");
        item.put("by", username != null ? username : ""); item.put("byId", userId);
        String text = str(body.get("text"));
        item.put("text", text == null ? "" : (text.length() > 200 ? text.substring(0, 200) : text));
        item.put("read", false); item.put("createdAt", nowISO());
        list.add(item);
        store.writeColl(userId, EditorStore.Coll.MENTIONS, list);
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("type", "mention"); note.put("docId", body.get("docId"));
        note.put("docTitle", body.get("docTitle")); note.put("actor", username);
        note.put("text", "有人在文档中提到了你");
        addNotification(userId, note);
        return item;
    }

    Map<String, Object> readAllMentions(Long userId, List<String> ids) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.MENTIONS);
        Set<String> set = (ids != null && !ids.isEmpty()) ? new HashSet<>(ids) : null;
        boolean changed = false;
        for (Object o : list) {
            Map<String, Object> m = asMap(o);
            if ((set == null || set.contains(str(m.get("id")))) && !bool(m.get("read"))) { m.put("read", true); changed = true; }
        }
        if (changed) store.writeColl(userId, EditorStore.Coll.MENTIONS, list);
        Map<String, Object> r = new LinkedHashMap<>(); r.put("ok", true); r.put("total", list.size()); return r;
    }

    // ================================================================== 权限申请 / 审批（跨用户）
    /**
     * 我当前持有的有效授权记录（kind=grant 且 status=active）。
     * 授权记录写在被授权者自己的 access_requests 集合里，随用户隔离。
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> myActiveGrants(Long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : store.readColl(userId, EditorStore.Coll.ACCESS_REQUESTS)) {
            Map<String, Object> r = asMap(o);
            if ("grant".equals(str(r.get("kind"))) && "active".equals(str(r.get("status")))) out.add(r);
        }
        return out;
    }

    /**
     * 收件箱：我收到的访问申请（别人发给我、待我审批的）。
     * 授权记录（kind=grant）不在这里展示；申请人查自己的状态走「我的申请」。
     */
    List<Object> listAccessRequests(Long userId, boolean inbox) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.ACCESS_REQUESTS);
        List<Object> out = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> r = asMap(o);
            if ("request".equals(str(r.get("kind")))) {
                // owner 视角：别人发给我的申请
                out.add(r);
            }
        }
        out.sort((a, b) -> str(asMap(b).get("createdAt")).compareTo(str(asMap(a).get("createdAt"))));
        return out;
    }

    /** 我发起的申请及其状态（含通过/拒绝/已授权），供申请者查看进度。 */
    List<Object> listMyAccessRequests(Long userId) {
        List<Object> out = new ArrayList<>();
        for (Object o : store.readColl(userId, EditorStore.Coll.ACCESS_REQUESTS)) {
            Map<String, Object> r = asMap(o);
            if ("my_request".equals(str(r.get("kind")))) out.add(r);
        }
        out.sort((a, b) -> str(asMap(b).get("createdAt")).compareTo(str(asMap(a).get("createdAt"))));
        return out;
    }

    /** 文档元信息（供申请页展示标题与所有者；不含正文，不判断是否已授权）。 */
    Map<String, Object> docMeta(String docId) {
        if (docId == null) throw new BusinessException(400, "缺少文档 id");
        Long owner = store.findOwnerOfDoc(docId);
        if (owner == null) throw new BusinessException(404, "文档不存在或链接已失效");
        String title = "";
        for (Object o : store.readColl(owner, EditorStore.Coll.DOCS)) {
            Map<String, Object> d = asMap(o);
            if (docId.equals(str(d.get("id")))) { title = str(d.get("title")) == null ? "" : str(d.get("title")); break; }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", docId); r.put("title", title); r.put("ownerId", owner);
        return r;
    }

    /**
     * 发起访问申请：按 docId 全局定位文档所有者，把申请写进所有者的收件箱。
     * 同时给申请者写一条 my_request 便于跟踪状态。
     */
    Map<String, Object> addAccessRequest(Long userId, Map<String, Object> body, String username) {
        String docId = str(body.get("docId"));
        if (docId == null) throw new BusinessException(400, "缺少文档 id");
        Long owner = store.findOwnerOfDoc(docId);
        if (owner == null) throw new BusinessException(404, "文档不存在或链接已失效");
        if (owner.longValue() == userId.longValue()) throw new BusinessException(400, "这是你自己的文档，无需申请");

        // 已经拥有访问权限（自己是 owner 或已有 grant）则无需申请
        for (Map<String, Object> grant : myActiveGrants(userId)) {
            if (docId.equals(str(grant.get("docId")))) throw new BusinessException(400, "你已拥有该文档的访问权限");
        }

        // 取文档标题
        String docTitle = "";
        for (Object o : store.readColl(owner, EditorStore.Coll.DOCS)) {
            Map<String, Object> d = asMap(o);
            if (docId.equals(str(d.get("id")))) { docTitle = str(d.get("title")) == null ? "" : str(d.get("title")); break; }
        }
        String role = body.get("role") != null ? str(body.get("role")) : "viewer";
        if (!"editor".equals(role)) role = "viewer";
        String msg = str(body.get("message"));
        msg = msg == null ? "" : (msg.length() > 300 ? msg.substring(0, 300) : msg);

        // 防重复：所有者收件箱里是否已有该申请人对该文档的待处理申请
        String applicantKey = String.valueOf(userId);
        for (Object o : store.readColl(owner, EditorStore.Coll.ACCESS_REQUESTS)) {
            Map<String, Object> r = asMap(o);
            if ("request".equals(str(r.get("kind"))) && docId.equals(str(r.get("docId")))
                    && applicantKey.equals(str(r.get("applicantId"))) && "pending".equals(str(r.get("status")))) {
                throw new BusinessException(400, "你已申请过，请等待文档所有者审批");
            }
        }

        String reqId = newId();
        String now = nowISO();
        String ownerName = ownerName(owner);

        // 1) 写进所有者的收件箱
        List<Object> ownerReqs = store.readColl(owner, EditorStore.Coll.ACCESS_REQUESTS);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kind", "request");
        item.put("id", reqId); item.put("docId", docId); item.put("docTitle", docTitle);
        item.put("applicant", username != null ? username : applicantKey);
        item.put("applicantId", userId); item.put("ownerId", owner); item.put("ownerName", ownerName);
        item.put("role", role); item.put("message", msg);
        item.put("status", "pending"); item.put("handledBy", null); item.put("handledAt", null);
        item.put("createdAt", now);
        ownerReqs.add(item);
        store.writeColl(owner, EditorStore.Coll.ACCESS_REQUESTS, ownerReqs);

        // 2) 给申请者写一条状态跟踪记录
        List<Object> myReqs = store.readColl(userId, EditorStore.Coll.ACCESS_REQUESTS);
        Map<String, Object> mine = new LinkedHashMap<>();
        mine.put("kind", "my_request");
        mine.put("id", reqId); mine.put("docId", docId); mine.put("docTitle", docTitle);
        mine.put("ownerId", owner); mine.put("ownerName", ownerName);
        mine.put("applicantId", userId); mine.put("applicant", username != null ? username : applicantKey);
        mine.put("role", role); mine.put("message", msg);
        mine.put("status", "pending"); mine.put("createdAt", now);
        myReqs.add(mine);
        store.writeColl(userId, EditorStore.Coll.ACCESS_REQUESTS, myReqs);

        // 3) 通知所有者
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("type", "access_request"); note.put("docId", docId);
        note.put("docTitle", docTitle); note.put("actor", username);
        note.put("text", (username != null ? username : "有人") + " 申请访问《" + docTitle + "》");
        addNotification(owner, note);

        return item;
    }

    /** 从 users 表取用户名（尽力而为，取不到回退为 id 字符串）。 */
    private String ownerName(Long ownerId) {
        try {
            org.springframework.jdbc.core.JdbcTemplate jdbc = jdbcTemplate;
            if (jdbc != null) {
                List<String> names = jdbc.queryForList(
                        "SELECT username FROM users WHERE id=?", String.class, ownerId);
                if (!names.isEmpty()) return names.get(0);
            }
        } catch (DataAccessException ignore) {
            log.debug("Owner name lookup failed, using ID: {}", ignore.getClass().getSimpleName());
        }
        return String.valueOf(ownerId);
    }

    /**
     * 审批：只有文档所有者（收到申请的一方）能处理。
     * 通过时给申请者写入授权记录（kind=grant，status=active），此后申请者可读写守门内的文档。
     */
    Map<String, Object> decideAccessRequest(Long userId, String id, boolean approve, String username) {
        List<Object> list = store.readColl(userId, EditorStore.Coll.ACCESS_REQUESTS);
        Map<String, Object> target = null;
        for (Object o : list) {
            Map<String, Object> r = asMap(o);
            if (id.equals(str(r.get("id"))) && "request".equals(str(r.get("kind")))
                    && "pending".equals(str(r.get("status")))) { target = r; break; }
        }
        if (target == null) throw new BusinessException(404, "申请不存在或已处理");

        String decision = approve ? "approved" : "rejected";
        String now = nowISO();
        target.put("status", decision);
        target.put("handledBy", username); target.put("handledAt", now);
        store.writeColl(userId, EditorStore.Coll.ACCESS_REQUESTS, list);

        Long applicantId = parseLong(target.get("applicantId"));
        String docId = str(target.get("docId"));
        String docTitle = str(target.get("docTitle"));
        String role = str(target.get("role"));
        if (role == null) role = "viewer";

        if (applicantId != null) {
            List<Object> applicantReqs = store.readColl(applicantId, EditorStore.Coll.ACCESS_REQUESTS);

            // 同步申请者的状态跟踪记录
            for (Object o : applicantReqs) {
                Map<String, Object> mine = asMap(o);
                if ("my_request".equals(str(mine.get("kind"))) && id.equals(str(mine.get("id")))) {
                    mine.put("status", decision); mine.put("handledAt", now); mine.put("handledBy", username);
                    break;
                }
            }

            if (approve) {
                // 写入授权记录：申请者可用此记录读取所有者的文档
                Map<String, Object> grant = new LinkedHashMap<>();
                grant.put("kind", "grant");
                grant.put("id", newId());
                grant.put("docId", docId); grant.put("docTitle", docTitle);
                grant.put("ownerId", userId); grant.put("ownerName", username != null ? username : String.valueOf(userId));
                grant.put("granteeId", applicantId);
                grant.put("role", role);
                grant.put("status", "active");
                grant.put("grantedAt", now); grant.put("requestId", id);
                applicantReqs.add(grant);
            }
            store.writeColl(applicantId, EditorStore.Coll.ACCESS_REQUESTS, applicantReqs);

            // 通知申请者
            Map<String, Object> note = new LinkedHashMap<>();
            note.put("type", "access_decision"); note.put("docId", docId); note.put("docTitle", docTitle);
            note.put("actor", username);
            note.put("text", approve ? "你申请访问的《" + docTitle + "》已获批准" : "你申请访问的《" + docTitle + "》被拒绝");
            addNotification(applicantId, note);
        }

        return target;
    }

    /** 所有者撤销授权：清理自己收件箱里的申请 + 申请者名下的 grant。 */
    Map<String, Object> revokeAccess(Long userId, String grantOrDocId, String applicantIdStr) {
        Long applicantId = parseLong(applicantIdStr);
        if (applicantId == null) throw new BusinessException(400, "缺少被授权用户");
        List<Object> applicantReqs = store.readColl(applicantId, EditorStore.Coll.ACCESS_REQUESTS);
        boolean changed = false;
        Iterator<Object> it = applicantReqs.iterator();
        while (it.hasNext()) {
            Map<String, Object> r = asMap(it.next());
            if ("grant".equals(str(r.get("kind"))) && userId.longValue() == parseLongDefault(r.get("ownerId"))
                    && (grantOrDocId.equals(str(r.get("id"))) || grantOrDocId.equals(str(r.get("docId"))))) {
                it.remove(); changed = true;
            }
        }
        if (changed) store.writeColl(applicantId, EditorStore.Coll.ACCESS_REQUESTS, applicantReqs);
        Map<String, Object> r = new LinkedHashMap<>(); r.put("ok", true); r.put("revoked", changed); return r;
    }
}
