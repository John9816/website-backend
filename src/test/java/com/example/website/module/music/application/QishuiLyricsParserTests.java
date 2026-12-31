package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.LyricInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QishuiLyricsParserTests {
    @Test
    void krcSkipsMetadataAndUntimedRowsAndUsesAbsoluteWordTimes() {
        ObjectNode snapshot = new ObjectMapper().createObjectNode();
        snapshot.putObject("display_info").putObject("lyric_info").putObject("lyric_entity")
                .put("type", "krc")
                .put("content", "[id:1]\r\n[59999,320]<1,80,9>甲<81,239,0>乙\r\n"
                        + "[60000,5]ignored\n[61002,99]<0,99,1>丙");
        LyricInfo lyric = QishuiLyricsParser.parse(snapshot);
        assertEquals("[00:59.999]甲乙\n[01:01.002]丙", lyric.getLineLyrics());
        assertEquals("[59999,320](60000,80,0)甲(60080,239,0)乙\n[61002,99](61002,99,0)丙",
                lyric.getKaraokeLyrics());
    }

    @Test
    void krcWithoutWordTextReturnsNullForBothFormats() {
        LyricInfo lyric = QishuiMusicClient.krc("[0,10]<0,10,0>\n[10,20]ignored");
        assertNull(lyric.getLineLyrics());
        assertNull(lyric.getKaraokeLyrics());
    }
}
