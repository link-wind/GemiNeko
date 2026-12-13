package com.mangashelf.external.anime;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.config.HotspotCache;
import com.mangashelf.external.provider.RuleEngine;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.JobCreationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证已挂载的 HTML 高清备用线（如七色番）在连载更新后可手动增量刷新与后台自动追更。 */
class ExternalCatalogExtraLineSyncTest {

    private static final String HTML_RULES = """
            {"searchMode":"html","episodeListSelector":"a.ep"}
            """;

    @Test
    void attachExtraLinesRefreshesExistingBackupLineAndCountsNewlyAdded() throws Exception {
        ExternalCatalogRepository catalogRepo = mock(ExternalCatalogRepository.class);
        ExternalRepository extRepo = mock(ExternalRepository.class);
        RuleEngine ruleEngine = mock(RuleEngine.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper();

        UUID itemId = UUID.randomUUID();
        UUID primarySourceId = UUID.randomUUID();
        UUID backupSourceId = UUID.randomUUID();
        String playGroups = """
                [{"from":"lzm3u8","raw":"第01集$https://p.test/1.m3u8#第02集$https://p.test/2.m3u8#第03集$https://p.test/3.m3u8"}]
                """;
        ExternalCatalogItem item = new ExternalCatalogItem(
                itemId, primarySourceId, 100L, "乱马1/2第三季", "", "更新至第03集",
                30, "日韩动漫", "lzm3u8", playGroups, 3, null, null, Instant.now(), Instant.now());
        ExternalSource backup = new ExternalSource(
                backupSourceId, "七色番 (7sefun)", "https://www.7sefun.top", HTML_RULES,
                true, null, Instant.now(), Instant.now());

        List<ExternalEpisode> stored = new ArrayList<>();
        stored.add(ep(itemId, primarySourceId, "第01集", "https://p.test/1.m3u8", 1, "lzm3u8", 0));
        stored.add(ep(itemId, primarySourceId, "第02集", "https://p.test/2.m3u8", 2, "lzm3u8", 0));
        stored.add(ep(itemId, primarySourceId, "第03集", "https://p.test/3.m3u8", 3, "lzm3u8", 0));
        // 备用线旧数据停留在第 1 集（rank=10）
        stored.add(ep(itemId, backupSourceId, "第01集", "https://www.7sefun.top/vodplay/1-1-1.html", 1, "7sefun_mp4", 10));

        when(catalogRepo.findItem(itemId)).thenReturn(Optional.of(item));
        when(extRepo.listSources(true)).thenReturn(List.of(backup));
        when(extRepo.listEpisodesByCatalogItem(itemId)).thenAnswer(inv -> List.copyOf(stored));
        doAnswer(inv -> {
            UUID id = inv.getArgument(0);
            UUID cid = inv.getArgument(1);
            UUID sid = inv.getArgument(2);
            String title = inv.getArgument(3);
            String url = inv.getArgument(4);
            int ord = inv.getArgument(5);
            String line = inv.getArgument(6);
            int rank = inv.getArgument(7);
            String type = inv.getArgument(8);
            stored.removeIf(e -> e.sourceId().equals(sid) && e.lineName().equals(line) && e.ordinal() == ord);
            stored.add(new ExternalEpisode(id, null, cid, sid, title, url, ord, Instant.now(), null, null, null, line, rank, type));
            return null;
        }).when(extRepo).insertCatalogEpisode(any(), any(), any(), anyString(), anyString(), anyInt(), anyString(), anyInt(), anyString());

        when(ruleEngine.search(eq(HTML_RULES), eq("https://www.7sefun.top"), anyString()))
                .thenReturn(List.of(new RuleEngine.SearchResultItem("乱马1/2第三季", "https://www.7sefun.top/voddetail/999.html")));
        when(ruleEngine.parseEpisodes(HTML_RULES, "https://www.7sefun.top", "https://www.7sefun.top/voddetail/999.html"))
                .thenReturn(List.of(
                        new RuleEngine.EpisodeItem("第01集", "https://www.7sefun.top/vodplay/1-1-1.html"),
                        new RuleEngine.EpisodeItem("第02集", "https://www.7sefun.top/vodplay/1-1-2.html"),
                        new RuleEngine.EpisodeItem("第03集", "https://www.7sefun.top/vodplay/1-1-3.html")
                ));

        ExternalCatalogService svc = new ExternalCatalogService(
                catalogRepo, extRepo, mock(CatalogService.class), mock(JobCreationService.class),
                null, null, mapper, jdbc, mock(HotspotCache.class), null, ruleEngine);

        CurrentUser user = new CurrentUser(UUID.randomUUID(), "viewer", "VIEWER");
        var res = svc.attachExtraLines(user, itemId);

        assertTrue(res.added());
        assertEquals(2, res.addedEpisodes());
        assertEquals("7sefun_mp4", res.lineName());
        assertTrue(res.message().contains("新增 2 集"));
        long backupCount = stored.stream().filter(e -> backupSourceId.equals(e.sourceId())).count();
        assertEquals(3, backupCount);
        assertTrue(stored.stream().filter(e -> backupSourceId.equals(e.sourceId())).allMatch(e -> e.lineRank() == 10));
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshLaggingExtraLinesUpdatesLaggingAndSkipsRepeatedNoChangeWithinCooldown() throws Exception {
        ExternalCatalogRepository catalogRepo = mock(ExternalCatalogRepository.class);
        ExternalRepository extRepo = mock(ExternalRepository.class);
        RuleEngine ruleEngine = mock(RuleEngine.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper();

        UUID itemId = UUID.randomUUID();
        UUID primarySourceId = UUID.randomUUID();
        UUID backupSourceId = UUID.randomUUID();
        ExternalCatalogItem item = new ExternalCatalogItem(
                itemId, primarySourceId, 200L, "学生会也有洞！", "", "更新至第10集",
                30, "日韩动漫", "lzm3u8", "[]", 10, null, null, Instant.now(), Instant.now());
        ExternalSource backup = new ExternalSource(
                backupSourceId, "七色番 (7sefun)", "https://www.7sefun.top", HTML_RULES,
                true, null, Instant.now(), Instant.now());

        List<ExternalEpisode> stored = new ArrayList<>();
        stored.add(ep(itemId, backupSourceId, "第01集", "https://www.7sefun.top/vodplay/2-1-1.html", 1, "7sefun_mp4", 10));

        when(extRepo.listSources(true)).thenReturn(List.of(backup));
        when(jdbc.query(anyString(), any(RowMapper.class), anyInt())).thenReturn(List.of(itemId));
        when(catalogRepo.findItem(itemId)).thenReturn(Optional.of(item));
        when(extRepo.listEpisodesByCatalogItem(itemId)).thenAnswer(inv -> List.copyOf(stored));
        when(ruleEngine.search(eq(HTML_RULES), eq("https://www.7sefun.top"), anyString()))
                .thenReturn(List.of(new RuleEngine.SearchResultItem("学生会也有洞！", "https://www.7sefun.top/voddetail/888.html")));
        when(ruleEngine.parseEpisodes(HTML_RULES, "https://www.7sefun.top", "https://www.7sefun.top/voddetail/888.html"))
                .thenReturn(List.of(
                        new RuleEngine.EpisodeItem("第01集", "https://www.7sefun.top/vodplay/2-1-1.html"),
                        new RuleEngine.EpisodeItem("第02集", "https://www.7sefun.top/vodplay/2-1-2.html")
                ));

        ExternalCatalogService svc = new ExternalCatalogService(
                catalogRepo, extRepo, mock(CatalogService.class), mock(JobCreationService.class),
                null, null, mapper, jdbc, mock(HotspotCache.class), null, ruleEngine);

        int firstAdded = svc.refreshLaggingExtraLines(4);
        assertEquals(1, firstAdded); // ordinal=2 新增
        int secondAdded = svc.refreshLaggingExtraLines(4);
        assertEquals(0, secondAdded);
        // 第二次应命中同 episodeCount 的 6 小时冷却，不再重复打七色番
        verify(ruleEngine, times(1)).parseEpisodes(anyString(), anyString(), anyString());

        // 当主源更新到第 11 集时，立即解除同集数冷却并重新拉取
        ExternalCatalogItem updatedItem = new ExternalCatalogItem(
                itemId, primarySourceId, 200L, "学生会也有洞！", "", "更新至第11集",
                30, "日韩动漫", "lzm3u8", "[]", 11, null, null, Instant.now(), Instant.now());
        when(catalogRepo.findItem(itemId)).thenReturn(Optional.of(updatedItem));
        int thirdAdded = svc.refreshLaggingExtraLines(4);
        assertEquals(1, thirdAdded);
        verify(ruleEngine, times(2)).parseEpisodes(anyString(), anyString(), anyString());
    }

    private static ExternalEpisode ep(UUID itemId, UUID sourceId, String title, String url,
                                      int ordinal, String lineName, int rank) {
        return new ExternalEpisode(UUID.randomUUID(), null, itemId, sourceId, title, url, ordinal,
                Instant.now(), null, null, null, lineName, rank, "MAIN");
    }
}
