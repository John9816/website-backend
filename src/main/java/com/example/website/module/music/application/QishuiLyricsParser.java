package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.LyricInfo;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class QishuiLyricsParser {
    private QishuiLyricsParser() {}

    static LyricInfo parse(JsonNode snapshot) {
        JsonNode entity = snapshot.path("display_info").path("lyric_info").path("lyric_entity");
        String content = entity.path("content").asText("");
        if ("krc".equals(entity.path("type").asText())) return krc(content);
        return new LyricInfo(content.isEmpty() ? null : content, null);
    }

    static LyricInfo krc(String content) {
        try {
            return parseKrc(content);
        } catch (NumberFormatException | ArithmeticException ex) {
            throw QishuiHttpClient.failure();
        }
    }

    private static LyricInfo parseKrc(String content) {
        StringBuilder lrc = new StringBuilder(), yrc = new StringBuilder();
        Pattern line = Pattern.compile("^\\[(\\d+),(\\d+)\\](.*)$"),
                word = Pattern.compile("<(\\d+),(\\d+),\\d+>([^<]*)");
        for (String row : content.split("\\r?\\n")) {
            Matcher lm = line.matcher(row);
            if (!lm.matches()) continue;
            long start = Long.parseLong(lm.group(1));
            long duration = Long.parseLong(lm.group(2));
            StringBuilder text = new StringBuilder(), timed = new StringBuilder();
            Matcher wm = word.matcher(lm.group(3));
            while (wm.find()) {
                text.append(wm.group(3));
                timed.append('(')
                        .append(Math.addExact(start, Long.parseLong(wm.group(1))))
                        .append(',')
                        .append(Long.parseLong(wm.group(2)))
                        .append(",0)")
                        .append(wm.group(3));
            }
            if (text.length() == 0) continue;
            if (lrc.length() > 0) {
                lrc.append('\n');
                yrc.append('\n');
            }
            lrc.append(
                            String.format(
                                    Locale.ROOT,
                                    "[%02d:%02d.%03d]",
                                    start / 60000,
                                    start / 1000 % 60,
                                    start % 1000))
                    .append(text);
            yrc.append('[').append(start).append(',').append(duration).append(']').append(timed);
        }
        return new LyricInfo(
                lrc.length() == 0 ? null : lrc.toString(),
                yrc.length() == 0 ? null : yrc.toString());
    }
}
