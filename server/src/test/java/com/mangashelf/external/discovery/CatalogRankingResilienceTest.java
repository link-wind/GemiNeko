package com.mangashelf.external.discovery;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.HotspotCache;
import com.mangashelf.config.ProviderResilienceGuard;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证 CatalogRankingService 在外部同步断路器开启时快速中止且绝不误标 enriched_at。 */
class CatalogRankingResilienceTest {

    @Test
    @SuppressWarnings("unchecked")
    void catalogRankingEnrichAbortsFastWithoutStampingEnrichedAtWhenCircuitsOpen() throws Exception {
        var guard = new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 4, 1, 30, 500);
        assertThrows(java.io.IOException.class, () -> guard.execute("sync:bangumi", "init", () -> {
            throw new java.io.IOException("down");
        }));
        assertThrows(java.io.IOException.class, () -> guard.execute("sync:anilist", "init", () -> {
            throw new java.io.IOException("down");
        }));

        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("FROM bangumi_subjects"), any(RowMapper.class), any()))
                .thenReturn(List.of());
        when(jdbc.query(contains("FROM external_catalog_items"), any(RowMapper.class), any()))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("id", UUID.class)).thenReturn(UUID.randomUUID());
                    when(rs.getString("name")).thenReturn("测试番剧标题");
                    when(rs.getString("region")).thenReturn("UNKNOWN");
                    when(rs.getInt("region_confidence")).thenReturn(0);
                    when(rs.getObject("bangumi_subject_id", Long.class)).thenReturn(null);
                    return List.of(
                            mapper.mapRow(rs, 0), mapper.mapRow(rs, 1), mapper.mapRow(rs, 2),
                            mapper.mapRow(rs, 3), mapper.mapRow(rs, 4));
                });

        try (var httpClients = new ExternalHttpClients()) {
            var ranking = new CatalogRankingService(jdbc, new ObjectMapper(), mock(HotspotCache.class),
                    null, null,
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NORMAL), guard);

            var stats = assertTimeout(Duration.ofMillis(400), () -> ranking.enrichAnimeRatingsAndRegions(5));
            assertEquals(1, stats.checked());
            verify(jdbc, never()).update(contains("enriched_at"), any(Object[].class));
        }
    }
}
