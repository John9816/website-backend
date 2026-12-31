package com.example.website.module.ai.application;

final class AiText {

    private AiText() {
    }

    static String trimToNull(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static boolean hasText(String text) {
        return trimToNull(text) != null;
    }
}
