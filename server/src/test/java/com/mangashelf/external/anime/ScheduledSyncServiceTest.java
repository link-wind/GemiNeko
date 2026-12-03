package com.mangashelf.external.anime;

import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.SharedCacheHelper;
import com.mangashelf.config.SharedCacheHelper.LockAttempt;
import com.mangashelf.config.SharedCacheHelper.LockStatus;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobCreationService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduledSyncServiceTest {

    private static final Duration TTL = Duration.ofSeconds(90);
    private static final UUID OWNER = UUID.randomUUID();
    private final ExternalCatalogRepository catalog = mock(ExternalCatalogRepository.class);
    private final ExternalRepository externals = mock(ExternalRepository.class);
    private final JobCreationService jobs = mock(JobCreationService.class);
    private final SharedCacheHelper shared = mock(SharedCacheHelper.class);
    private final ScheduledSyncService service = new ScheduledSyncService(catalog, externals, jobs,
            new MangaShelfProperties(OWNER, null, null, null, null, null, null, null, null),
            new ObjectProvider<SharedCacheHelper>() {
                @Override
                public SharedCacheHelper getIfAvailable() {
                    return shared;
                }
            });

    @ParameterizedTest
    @EnumSource(LockStatus.class)
    void catalogSyncUsesLockWithoutLosingDatabaseFallback(LockStatus status) {
        String key = "ms:v1:lock:sched:catalog-sync";
        setLock(key, status);
        var source = new ExternalSource(UUID.randomUUID(), "样本来源", "https://example.test",
                "{}", true, null, Instant.EPOCH, Instant.EPOCH);
        when(externals.listSources(true)).thenReturn(List.of(source));

        service.syncCatalogIfStale();

        if (status == LockStatus.HELD_BY_OTHER) {
            verifyNoInteractions(catalog, externals, jobs);
        } else {
            var order = inOrder(catalog, jobs, shared);
            order.verify(catalog).findLatestSyncJob(source.id());
            order.verify(jobs).create(eq(Job.KIND_CATALOG_SYNC), eq(OWNER), isNull(), isNull(),
                    isNull(), isNull(), isNull(), eq(source.id()), contains("incremental"),
                    startsWith("catalog.auto:" + source.id() + ":"));
            if (status == LockStatus.ACQUIRED) {
                order.verify(shared).unlock(key, "token");
            }
        }
        if (status != LockStatus.ACQUIRED) verify(shared, never()).unlock(anyString(), anyString());
    }

    @ParameterizedTest
    @EnumSource(LockStatus.class)
    void bangumiSyncUsesLockWithoutLosingDatabaseFallback(LockStatus status) {
        String key = "ms:v1:lock:sched:bangumi-sync";
        setLock(key, status);

        service.syncBangumiIfStale();

        if (status == LockStatus.HELD_BY_OTHER) {
            verifyNoInteractions(catalog, jobs);
        } else {
            var order = inOrder(catalog, jobs, shared);
            order.verify(catalog).findLatestBangumiSyncJob();
            order.verify(jobs).create(eq(Job.KIND_BANGUMI_SYNC), eq(OWNER), isNull(), isNull(),
                    isNull(), isNull(), isNull(), isNull(), isNull(), startsWith("bangumi.auto:"));
            if (status == LockStatus.ACQUIRED) {
                order.verify(shared).unlock(key, "token");
            }
        }
        if (status != LockStatus.ACQUIRED) verify(shared, never()).unlock(anyString(), anyString());
    }

    private void setLock(String key, LockStatus status) {
        when(shared.tryLockWithStatus(key, TTL))
                .thenReturn(new LockAttempt(status, status == LockStatus.ACQUIRED ? "token" : null));
    }
}
