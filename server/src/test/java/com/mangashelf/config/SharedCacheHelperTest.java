package com.mangashelf.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.UUID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SharedCacheHelperTest {

    @Test
    void lockDistinguishesAcquiredContendedAndNullRedisReply() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        var registry = new SimpleMeterRegistry();
        var helper = new SharedCacheHelper(redis, registry);
        var ttl = Duration.ofSeconds(90);
        when(redis.opsForValue().setIfAbsent(eq("lock"), any(String.class), eq(ttl)))
                .thenReturn(true, false, null, true, false);

        var acquired = helper.tryLockWithStatus("lock", ttl);
        assertEquals(SharedCacheHelper.LockStatus.ACQUIRED, acquired.status());
        UUID.fromString(acquired.token());
        verify(redis.opsForValue()).setIfAbsent("lock", acquired.token(), ttl);
        assertEquals(new SharedCacheHelper.LockAttempt(SharedCacheHelper.LockStatus.HELD_BY_OTHER, null),
                helper.tryLockWithStatus("lock", ttl));
        assertEquals(0.0, registry.counter("mangashelf.redis.failures").count(), "正常锁竞争不应计入失败指标");
        assertEquals(new SharedCacheHelper.LockAttempt(SharedCacheHelper.LockStatus.DEGRADED, null),
                helper.tryLockWithStatus("lock", ttl));
        assertEquals(1.0, registry.counter("mangashelf.redis.failures").count(), "null 响应降级应计入失败指标");
        assertTrue(helper.tryLock("lock", ttl).isPresent());
        assertTrue(helper.tryLock("lock", ttl).isEmpty());
    }

    @Test
    void lockDegradesOnExceptionOrMissingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        var registry = new SimpleMeterRegistry();
        var helper = new SharedCacheHelper(redis, registry);
        var ttl = Duration.ofSeconds(90);
        when(redis.opsForValue().setIfAbsent(eq("lock"), any(String.class), eq(ttl)))
                .thenThrow(new IllegalStateException("redis down"));

        var degraded = new SharedCacheHelper.LockAttempt(SharedCacheHelper.LockStatus.DEGRADED, null);
        assertEquals(degraded, helper.tryLockWithStatus("lock", ttl));
        assertEquals(1.0, registry.counter("mangashelf.redis.failures").count());
        assertEquals(degraded, new SharedCacheHelper(null, registry).tryLockWithStatus("lock", ttl));
        assertEquals(2.0, registry.counter("mangashelf.redis.failures").count());
    }

    @Test
    void unlockUsesAtomicCasLuaScriptWithKeyAndToken() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SharedCacheHelper helper = new SharedCacheHelper(redis, registry);
        when(redis.execute(eq(SharedCacheHelper.UNLOCK_SCRIPT), eq(List.of("lock:sync:1")), eq("tok-abc")))
                .thenReturn(1L);

        helper.unlock("lock:sync:1", "tok-abc");

        verify(redis).execute(eq(SharedCacheHelper.UNLOCK_SCRIPT), eq(List.of("lock:sync:1")), eq("tok-abc"));
        verify(redis, never()).delete("lock:sync:1");
        assertTrue(SharedCacheHelper.UNLOCK_SCRIPT.getScriptAsString().contains("redis.call('get', KEYS[1]) == ARGV[1]"));
        assertEquals(0.0, registry.counter("mangashelf.redis.failures").count());
    }

    @Test
    void unlockIgnoresMissingKeyOrBlankTokenWithoutCallingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SharedCacheHelper helper = new SharedCacheHelper(redis, null);

        helper.unlock("lock:sync:1", null);
        helper.unlock("lock:sync:1", "   ");
        helper.unlock(null, "tok-abc");
        helper.unlock("", "tok-abc");

        verifyNoInteractions(redis);
    }

    @Test
    void unlockDegradesGracefullyWhenRedisThrows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SharedCacheHelper helper = new SharedCacheHelper(redis, registry);
        when(redis.execute(any(), anyList(), any())).thenThrow(new RuntimeException("redis down"));

        helper.unlock("lock:sync:1", "tok-abc");

        assertEquals(1.0, registry.counter("mangashelf.redis.failures").count());
    }
}
