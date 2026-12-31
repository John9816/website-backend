package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import com.example.website.module.editor.domain.EditorShare;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EditorServiceRegressionTests extends EditorServiceTestSupport {

    @Test
    void updateAndRestoreDocumentTree() {
        Map<String, Object> root = service.createDoc(APPLICANT, Collections.emptyMap());
        String id = (String) root.get("id");
        assertEquals("未命名文档", root.get("title"));
        Map<String, Object> patch = new HashMap<>();
        patch.put("title", "制作记录");
        patch.put("content", "车架  焊接");
        patch.put("favorite", true);
        service.updateDoc(APPLICANT, id, patch);
        List<Object> cards = service.listDocs(APPLICANT);
        assertEquals(1, cards.size());
        Map<?, ?> card = (Map<?, ?>) cards.get(0);
        assertEquals(id, card.get("id"));
        assertEquals("制作记录", card.get("title"));
        assertEquals("车架 焊接", card.get("excerpt"));
        assertEquals("owner", card.get("permission"));
        assertEquals(true, card.get("favorite"));
        assertFalse(card.containsKey("content"));
        assertEquals(6L, service.stats(APPLICANT).get("totalChars"));

        String child = (String) service.createDoc(APPLICANT, Collections.singletonMap("parentId", id)).get("id");
        Map<String, Object> deletion = service.deleteDoc(APPLICANT, id, null);
        String batchId = (String) deletion.get("trashId");
        assertEquals(2, deletion.get("count"));
        assertTrue(service.listDocs(APPLICANT).isEmpty());
        assertEquals(404, assertThrows(BusinessException.class, () -> service.getDoc(APPLICANT, child)).getCode());
        Map<?, ?> batch = (Map<?, ?>) service.listTrash(APPLICANT).get(0);
        assertEquals(batchId, batch.get("id"));
        assertEquals("delete", batch.get("reason"));
        assertEquals(2, ((List<?>) batch.get("docs")).size());

        assertEquals(2, service.restoreTrash(APPLICANT, batchId).get("restored"));
        assertTrue(service.listTrash(APPLICANT).isEmpty());
        assertEquals("车架  焊接", service.getDoc(APPLICANT, id).get("content"));
        assertEquals(id, service.getDoc(APPLICANT, child).get("parentId"));
    }

    @Test
    void shareReusesTokenAndCountsOnlySuccessfulReads() {
        assertEquals(false, service.getShareState(OWNER, DOC_ID).get("enabled"));
        Map<String, Object> enabled = service.enableShare(OWNER, DOC_ID);
        String token = (String) enabled.get("token");
        assertTrue(token.matches("[A-Za-z0-9_-]{16}"));
        assertEquals("#/s/" + token, enabled.get("path"));
        ArgumentCaptor<EditorShare> saved = ArgumentCaptor.forClass(EditorShare.class);
        verify(shareRepo).save(saved.capture());
        assertEquals(token, saved.getValue().getToken());
        assertEquals(DOC_ID, saved.getValue().getDocId());
        assertEquals(Long.valueOf(OWNER), saved.getValue().getUserId());
        when(shareRepo.findByToken(token)).thenReturn(Optional.of(saved.getValue()));

        Map<String, Object> shared = service.readShared(token);
        assertEquals("内容正文", shared.get("content"));
        assertEquals(1L, shared.get("views"));
        assertEquals(token, service.disableShare(OWNER, DOC_ID).get("token"));
        BusinessException closed = assertThrows(BusinessException.class, () -> service.readShared(token));
        assertEquals(404, closed.getCode());
        assertEquals("分享链接不存在或已被关闭", closed.getMessage());
        assertEquals(token, service.enableShare(OWNER, DOC_ID).get("token"));
        assertEquals(2L, service.readShared(token).get("views"));
        assertEquals(2, service.getShareState(OWNER, DOC_ID).get("views"));
        service.deleteDoc(OWNER, DOC_ID, null);
        verify(shareRepo).deleteByToken(token);
    }

    @Test
    void commentThreadIsFilteredByDocumentAndCanBeDeleted() {
        String id = (String) service.addComment(OWNER, DOC_ID, "问题", "作者").get("id");
        service.replyComment(OWNER, id, "答复", "作者");
        assertTrue(service.listComments(OWNER, "other").isEmpty());
        Map<?, ?> thread = (Map<?, ?>) service.listComments(OWNER, DOC_ID).get(0);
        assertEquals("问题", thread.get("text"));
        List<?> replies = (List<?>) thread.get("replies");
        assertEquals("答复", ((Map<?, ?>) replies.get(0)).get("text"));
        assertEquals("comment", get(OWNER, "NOTIFICATIONS").get(0).get("type"));
        service.deleteComment(OWNER, id);
        assertTrue(service.listComments(OWNER, DOC_ID).isEmpty());
    }

    @Test
    void mentionsAndNotificationsHaveIndependentReadStates() {
        Map<String, Object> body = Collections.singletonMap("docId", DOC_ID);
        String first = (String) service.addMention(OWNER, body, "甲").get("id");
        service.addMention(OWNER, body, "乙");
        service.readAllMentions(OWNER, Collections.singletonList(first));
        List<Object> unread = service.listMentions(OWNER, true);
        assertEquals(1, unread.size());
        assertEquals("乙", ((Map<?, ?>) unread.get(0)).get("by"));
        assertEquals(2, service.listMentions(OWNER, false).size());
        List<Object> notes = service.listNotifications(OWNER, true);
        assertEquals(2, notes.size());
        assertEquals("mention", ((Map<?, ?>) notes.get(0)).get("type"));
        service.readAllNotifications(OWNER, null);
        assertTrue(service.listNotifications(OWNER, true).isEmpty());
        assertEquals(1, service.listMentions(OWNER, true).size());
    }
}
