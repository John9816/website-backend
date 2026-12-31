package com.example.website.module.editor.application;

import java.time.Instant;
import java.util.*;

final class EditorValues {

    private EditorValues() {}

    static String nowISO() { return Instant.now().toString(); }
    static String newId() { return UUID.randomUUID().toString().replace("-", "").substring(0, 12); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }

    static String str(Object o) { return o == null ? null : String.valueOf(o); }

    static boolean bool(Object o) { return Boolean.TRUE.equals(o) || "true".equalsIgnoreCase(str(o)); }

    /** ProseMirror JSON 提取纯文本摘要 */
    static String excerptOf(Object content, int max) {
        if (content == null) return "";
        StringBuilder sb = new StringBuilder();
        walk(content, sb, max);
        return sb.toString().replaceAll("\\s+", " ").trim().substring(0, Math.min(max, sb.toString().replaceAll("\\s+", " ").trim().length()));
    }

    private static void walk(Object nd, StringBuilder sb, int max) {
        if (nd == null || sb.length() >= max) return;
        if (nd instanceof String) { sb.append(nd); return; }
        if (nd instanceof List) { for (Object x : (List<?>) nd) walk(x, sb, max); return; }
        if (nd instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) nd;
            Object type = m.get("type");
            if ("text".equals(type)) sb.append(str(m.get("text")) == null ? "" : m.get("text"));
            else if (m.get("content") != null) walk(m.get("content"), sb, max);
        }
    }

    static Long parseLong(Object v) {
        if (v == null) return null;
        try {
            return Long.valueOf(String.valueOf(v));
        } catch (NumberFormatException e) {
            // Treat malformed optional IDs like missing values.
            return null;
        }
    }

    static long parseLongDefault(Object v) {
        Long l = parseLong(v); return l == null ? -1L : l;
    }
}
