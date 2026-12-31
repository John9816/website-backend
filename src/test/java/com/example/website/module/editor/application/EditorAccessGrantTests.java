package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class EditorAccessGrantTests extends EditorServiceTestSupport {

    @Test
    void fullFlow_request_approve_readonly() {
        // 1) 申请者发起申请
        Map<String, Object> body = new HashMap<>();
        body.put("docId", DOC_ID);
        body.put("message", "想学习卡丁车制作");
        body.put("role", "viewer");
        service.addAccessRequest(APPLICANT, body, "3268252305");

        // 申请应写进所有者的收件箱（不是申请者自己）
        List<Map<String, Object>> ownerInbox = get(OWNER, "ACCESS_REQUESTS");
        assertEquals(1, ownerInbox.size(), "所有者应收到 1 条申请");
        assertEquals("request", ownerInbox.get(0).get("kind"));
        assertEquals("pending", ownerInbox.get(0).get("status"));
        assertEquals(APPLICANT, ((Number) ownerInbox.get(0).get("applicantId")).longValue());
        assertTrue(get(APPLICANT, "ACCESS_REQUESTS").stream().anyMatch(r -> "my_request".equals(r.get("kind"))),
                "申请者应有状态跟踪记录");

        // 2) 审批前：申请者读不到文档
        assertThrows(BusinessException.class, () -> service.getDoc(APPLICANT, DOC_ID));

        // 3) 所有者通过
        String reqId = String.valueOf(ownerInbox.get(0).get("id"));
        service.decideAccessRequest(OWNER, reqId, true, "1255542159");

        // 4) 审批后：申请者名下有 grant 授权
        List<Map<String, Object>> applicantReqs = get(APPLICANT, "ACCESS_REQUESTS");
        assertTrue(applicantReqs.stream().anyMatch(r -> "grant".equals(r.get("kind")) && "active".equals(r.get("status"))),
                "审批通过应给申请者写入 grant 授权");

        // 5) 申请者能读到文档，且被标记为只读
        Map<String, Object> doc = service.getDoc(APPLICANT, DOC_ID);
        assertEquals("自制卡丁车", doc.get("title"));
        assertEquals("viewer", doc.get("permission"));
        assertEquals(Boolean.TRUE, doc.get("readOnly"));
        assertEquals(Boolean.TRUE, doc.get("granted"));

        // 6) listDocs 里也应出现这篇授权文档
        assertTrue(service.listDocs(APPLICANT).stream().anyMatch(o -> DOC_ID.equals(String.valueOf(((Map) o).get("id")))));

        // 7) 只读文档拒绝修改
        Map<String, Object> patch = new HashMap<>();
        patch.put("title", "篡改标题");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.updateDoc(APPLICANT, DOC_ID, patch));
        assertEquals(403, ex.getCode());
    }

    @Test
    void reject_doesNotGrant() {
        Map<String, Object> body = new HashMap<>();
        body.put("docId", DOC_ID);
        service.addAccessRequest(APPLICANT, body, "3268252305");
        String reqId = String.valueOf(get(OWNER, "ACCESS_REQUESTS").get(0).get("id"));

        service.decideAccessRequest(OWNER, reqId, false, "1255542159");

        assertTrue(get(APPLICANT, "ACCESS_REQUESTS").stream().noneMatch(r -> "grant".equals(r.get("kind"))),
                "拒绝不应产生授权");
        assertThrows(BusinessException.class, () -> service.getDoc(APPLICANT, DOC_ID));
    }

    @Test
    void ownerCannotApplyToOwnDoc() {
        Map<String, Object> body = new HashMap<>();
        body.put("docId", DOC_ID);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.addAccessRequest(OWNER, body, "1255542159"));
        assertEquals(400, ex.getCode());
    }

    @Test
    void duplicatePendingRejected() {
        Map<String, Object> body = new HashMap<>();
        body.put("docId", DOC_ID);
        service.addAccessRequest(APPLICANT, body, "3268252305");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.addAccessRequest(APPLICANT, body, "3268252305"));
        assertEquals(400, ex.getCode());
    }

    @Test
    void approvalUpdatesBothUsersAndRevocationRemovesAccess() {
        Map<String, Object> request = service.addAccessRequest(APPLICANT,
                Collections.singletonMap("docId", DOC_ID), "申请人");
        String id = (String) request.get("id");
        assertEquals(id, ((Map<?, ?>) service.listAccessRequests(OWNER, true).get(0)).get("id"));
        assertEquals("access_request", get(OWNER, "NOTIFICATIONS").get(0).get("type"));

        service.decideAccessRequest(OWNER, id, true, "所有者");
        assertEquals("approved", ((Map<?, ?>) service.listMyAccessRequests(APPLICANT).get(0)).get("status"));
        assertEquals("approved", get(OWNER, "ACCESS_REQUESTS").get(0).get("status"));
        assertEquals("access_decision", get(APPLICANT, "NOTIFICATIONS").get(0).get("type"));
        assertEquals(true, service.getDoc(APPLICANT, DOC_ID).get("readOnly"));
        BusinessException processed = assertThrows(BusinessException.class,
                () -> service.decideAccessRequest(OWNER, id, false, "所有者"));
        assertEquals(404, processed.getCode());
        assertEquals("申请不存在或已处理", processed.getMessage());

        assertEquals(true, service.revokeAccess(OWNER, DOC_ID, String.valueOf(APPLICANT)).get("revoked"));
        assertTrue(service.listDocs(APPLICANT).isEmpty());
        assertEquals(404, assertThrows(BusinessException.class, () -> service.getDoc(APPLICANT, DOC_ID)).getCode());
    }
}
