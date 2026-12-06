package com.mangashelf.external.cinema;

import java.time.Instant;
import java.util.UUID;

/** 影视 MacCMS V10 / MoonTV 兼容片源持久化模型。 */
public record CinemaSource(
        UUID id,
        String sourceKey,
        String name,
        String apiUrl,
        String detailUrl,
        boolean isAdult,
        boolean enabled,
        int priority,
        Instant lastCheckedAt,
        String lastStatus,
        Integer lastLatencyMs,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {

    public CinemaSourcePublic toPublicSummary() {
        return new CinemaSourcePublic(sourceKey, name, priority, lastStatus, lastLatencyMs);
    }

    public record CinemaSourcePublic(
            String sourceKey,
            String name,
            int priority,
            String lastStatus,
            Integer lastLatencyMs) {
    }
}
