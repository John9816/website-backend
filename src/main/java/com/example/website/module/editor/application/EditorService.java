package com.example.website.module.editor.application;

import com.example.website.module.assets.application.R2ImageClient;
import com.example.website.module.editor.infrastructure.persistence.EditorPresenceRepository;
import com.example.website.module.editor.infrastructure.persistence.EditorShareRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 学城文档门面，保留控制器依赖的入口和文件配置。 */
@Service
public class EditorService {

    private final EditorDocService docs;
    private final EditorCollabService collab;
    private final EditorPresenceService presence;
    private final EditorTemplateService templates;
    private final EditorFileService files;

    @Value("${app.editor.file-dir:./data/editor/files}")
    private String fileDir;

    @Value("${app.editor.public-base:/api/public/editor}")
    private String publicBase;

    public EditorService(EditorStore store, EditorShareRepository shareRepo,
                         EditorPresenceRepository presenceRepo, ObjectMapper mapper,
                         JdbcTemplate jdbcTemplate, R2ImageClient r2ImageClient) {
        this.collab = new EditorCollabService(store, jdbcTemplate);
        this.docs = new EditorDocService(store, shareRepo, collab);
        this.presence = new EditorPresenceService(presenceRepo);
        this.templates = new EditorTemplateService(store);
        this.files = new EditorFileService(r2ImageClient);
    }

    public List<Object> listDocs(Long userId) {
        return docs.listDocs(userId);
    }

    public Map<String, Object> createDoc(Long userId, Map<String, Object> body) {
        return docs.createDoc(userId, body);
    }

    public Map<String, Object> getDoc(Long userId, String id) {
        return docs.getDoc(userId, id);
    }

    public Map<String, Object> updateDoc(Long userId, String id, Map<String, Object> body) {
        return docs.updateDoc(userId, id, body);
    }

    public Map<String, Object> deleteDoc(Long userId, String id, String fileDirForShare) {
        return docs.deleteDoc(userId, id, fileDirForShare);
    }

    public Map<String, Object> getShareState(Long userId, String id) {
        return docs.getShareState(userId, id);
    }

    public Map<String, Object> enableShare(Long userId, String id) {
        return docs.enableShare(userId, id);
    }

    public Map<String, Object> disableShare(Long userId, String id) {
        return docs.disableShare(userId, id);
    }

    public Map<String, Object> readShared(String token) {
        return docs.readShared(token);
    }

    public List<Object> listTrash(Long userId) {
        return docs.listTrash(userId);
    }

    public Map<String, Object> restoreTrash(Long userId, String batchId) {
        return docs.restoreTrash(userId, batchId);
    }

    public Map<String, Object> purgeTrash(Long userId, String batchId) {
        return docs.purgeTrash(userId, batchId);
    }

    public List<Object> listNotifications(Long userId, boolean unreadOnly) {
        return collab.listNotifications(userId, unreadOnly);
    }

    public Map<String, Object> readAllNotifications(Long userId, List<String> ids) {
        return collab.readAllNotifications(userId, ids);
    }

    public List<Object> listComments(Long userId, String docId) {
        return collab.listComments(userId, docId);
    }

    public Map<String, Object> addComment(Long userId, String docId, String text, String username) {
        return collab.addComment(userId, docId, text, username);
    }

    public Map<String, Object> replyComment(Long userId, String commentId, String text, String username) {
        return collab.replyComment(userId, commentId, text, username);
    }

    public Map<String, Object> deleteComment(Long userId, String commentId) {
        return collab.deleteComment(userId, commentId);
    }

    public List<Object> listMentions(Long userId, boolean unreadOnly) {
        return collab.listMentions(userId, unreadOnly);
    }

    public Map<String, Object> addMention(Long userId, Map<String, Object> body, String username) {
        return collab.addMention(userId, body, username);
    }

    public Map<String, Object> readAllMentions(Long userId, List<String> ids) {
        return collab.readAllMentions(userId, ids);
    }

    public List<Object> listAccessRequests(Long userId, boolean inbox) {
        return collab.listAccessRequests(userId, inbox);
    }

    public List<Object> listMyAccessRequests(Long userId) {
        return collab.listMyAccessRequests(userId);
    }

    public Map<String, Object> docMeta(String docId) {
        return collab.docMeta(docId);
    }

    public Map<String, Object> addAccessRequest(Long userId, Map<String, Object> body, String username) {
        return collab.addAccessRequest(userId, body, username);
    }

    public Map<String, Object> decideAccessRequest(Long userId, String id, boolean approve, String username) {
        return collab.decideAccessRequest(userId, id, approve, username);
    }

    public Map<String, Object> revokeAccess(Long userId, String grantOrDocId, String applicantIdStr) {
        return collab.revokeAccess(userId, grantOrDocId, applicantIdStr);
    }

    public Map<String, Object> presence() {
        return presence.presence();
    }

    public Map<String, Object> heartbeat(Long userId, String username, String docId) {
        return presence.heartbeat(userId, username, docId);
    }

    public Map<String, Object> stats(Long userId) {
        return docs.stats(userId);
    }

    public List<Object> listTemplates(Long userId) {
        return templates.listTemplates(userId);
    }

    public Map<String, Object> getTemplate(Long userId, String id) {
        return templates.getTemplate(userId, id);
    }

    public Map<String, Object> createTemplate(Long userId, Map<String, Object> body) {
        return templates.createTemplate(userId, body);
    }

    public Map<String, Object> updateTemplate(Long userId, String id, Map<String, Object> body) {
        return templates.updateTemplate(userId, id, body);
    }

    public Map<String, Object> removeTemplate(Long userId, String id) {
        return templates.removeTemplate(userId, id);
    }

    public Map<String, Object> upload(Long userId, String dataUrl, boolean audio) {
        return files.upload(userId, dataUrl, audio, fileDir, publicBase);
    }

    public byte[] readFile(String name) {
        return files.readFile(name, fileDir);
    }

    public String fileContentType(String name) {
        return files.fileContentType(name);
    }
}
