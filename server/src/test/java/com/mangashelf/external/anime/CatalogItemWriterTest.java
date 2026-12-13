package com.mangashelf.external.anime;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogItemWriterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void prefersPlainTextFromFullSynopsis() {
        var vod = mapper.createObjectNode()
                .put("vod_content", "<p>第一段</p><script>ignored()</script><p>第二段</p>")
                .put("vod_blurb", "简短版本");

        assertEquals("第一段 第二段", CatalogItemWriter.sourceSummary(vod));
    }

    @Test
    void usesBlurbWhenFullSynopsisHasNoText() {
        var vod = mapper.createObjectNode()
                .put("vod_content", "<p>&nbsp;</p>")
                .put("vod_blurb", "<strong>简短版本</strong>");

        assertEquals("简短版本", CatalogItemWriter.sourceSummary(vod));
        assertEquals("", CatalogItemWriter.sourceSummary(mapper.createObjectNode()));
    }
}
