package com.mangashelf.external.provider;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MangaSectionsServiceTest {

    @Test
    void invalidateRemovesAllSizesForOnlyTheRequestedSource() throws Exception {
        var service = new MangaSectionsService();
        var source = source("demo");
        var other = source("demo-other");
        service.get(source, 1);
        service.get(source, 2);
        service.get(other, 1);

        service.invalidate("demo");
        service.get(source, 1);
        service.get(source, 2);
        service.get(other, 1);

        verify(source, times(2)).sections(1);
        verify(source, times(2)).sections(2);
        verify(other).sections(1);
    }

    @Test
    void sectionsCacheRetainsAtMost128Of129DistinctKeys() throws Exception {
        var service = new MangaSectionsService();
        var cache = (BoundedTtlCache<?>) ReflectionTestUtils.getField(service, "cache");
        for (int i = 0; i < 129; i++) {
            service.get(source("source-" + i), 1);
        }
        int hits = 0;
        for (int i = 0; i < 129; i++) {
            if (cache.get("ms:v1:sections:source-" + i + ":1") != null) hits++;
        }
        assertEquals(128, hits);
    }

    @Test
    void removesExpiredEntriesBeforeEvictingEarliestExpiry() throws Exception {
        var cache = new BoundedTtlCache<String>(2);
        cache.put("long", "keep", 60_000);
        cache.put("expired", "expired", 10);
        Thread.sleep(25);
        cache.put("short", "soon", 30_000);
        assertEquals("keep", cache.get("long"));
        assertEquals("soon", cache.get("short"));
        assertNull(cache.get("expired"));

        cache.put("new", "new", 60_000);
        assertNull(cache.get("short"));
        assertEquals("keep", cache.get("long"));
        assertEquals("new", cache.get("new"));
    }

    @Test
    void rejectsInvalidCapacityAndPreservesLiveEntriesOnInvalidPut() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedTtlCache<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedTtlCache<>(-1));

        var cache = new BoundedTtlCache<String>(1);
        cache.put("live", "v1", 60_000);
        assertThrows(NullPointerException.class, () -> cache.put(null, "v2", 60_000));
        assertThrows(NullPointerException.class, () -> cache.put("k2", null, 60_000));
        cache.put("k2", "v2", 0);
        cache.put("k2", "v2", -5);
        assertEquals("v1", cache.get("live"), "非法写入或非正 TTL 不得驱逐既有有效条目");
    }

    private static MangaSource source(String id) {
        var source = mock(MangaSource.class);
        when(source.id()).thenReturn(id);
        return source;
    }
}
