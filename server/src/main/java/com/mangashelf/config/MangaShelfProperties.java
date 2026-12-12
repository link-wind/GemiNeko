package com.mangashelf.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.UUID;

/** M0 配置（对齐根目录 .env.example）；M1 引入身份、配额后扩展。 */
@ConfigurationProperties(prefix = "mangashelf")
public record MangaShelfProperties(
        UUID demoOwnerId,
        String platformId,
        String adminPassword,
        Storage storage,
        Jobs jobs,
        Processing processing,
        Embedding embedding,
        Bangumi bangumi,
        Redis redis,
        Cinema cinema) {

    @ConstructorBinding
    public MangaShelfProperties {
    }

    /** 兼容既有 9 参测试构造器。 */
    public MangaShelfProperties(
            UUID demoOwnerId,
            String platformId,
            String adminPassword,
            Storage storage,
            Jobs jobs,
            Processing processing,
            Embedding embedding,
            Bangumi bangumi,
            Redis redis) {
        this(demoOwnerId, platformId, adminPassword, storage, jobs, processing, embedding, bangumi, redis, null);
    }

    /** 影视专区配置：豆瓣/TMDB 可选代理与密钥、MacCMS 并发与超时预算、HLS 子清单签名密钥。 */
    public record Cinema(
            String doubanProxy,
            String tmdbApiKey,
            String tmdbProxy,
            int sourceTimeoutMs,
            int searchTimeoutMs,
            int maxConcurrency,
            String hlsTokenSecret) {

        @ConstructorBinding
        public Cinema {
        }

        /** 兼容既有 6 参构造器。 */
        public Cinema(
                String doubanProxy,
                String tmdbApiKey,
                String tmdbProxy,
                int sourceTimeoutMs,
                int searchTimeoutMs,
                int maxConcurrency) {
            this(doubanProxy, tmdbApiKey, tmdbProxy, sourceTimeoutMs, searchTimeoutMs, maxConcurrency, "");
        }

        public static Cinema defaults() {
            return new Cinema("", "", "", 3500, 6000, 24, "");
        }

        public int effectiveSourceTimeoutMs() {
            return sourceTimeoutMs > 0 ? sourceTimeoutMs : 3500;
        }

        public int effectiveSearchTimeoutMs() {
            return searchTimeoutMs > 0 ? searchTimeoutMs : 6000;
        }

        public int effectiveMaxConcurrency() {
            return maxConcurrency > 0 ? Math.min(maxConcurrency, 32) : 24;
        }

        public boolean hasTmdbApiKey() {
            return tmdbApiKey != null && !tmdbApiKey.isBlank();
        }
    }

    public Cinema effectiveCinema() {
        return cinema != null ? cinema : Cinema.defaults();
    }

    /** Bangumi 元数据源（M9）：api.bgm.tv 官方接口；proxy 供网络受限环境选配。 */
    public record Bangumi(boolean enabled, String proxy) {
    }

    /** 共享缓存（redis-shared-cache-and-storage）：可开关；故障时降级为无缓存。 */
    public record Redis(boolean enabled, String address, int commandTimeoutMs, int connectTimeoutMs) {
    }

    public record Embedding(boolean enabled, String modelName, String modelPath, String tokenizerPath) {
        public String resolvedModelName() {
            return (modelName == null || modelName.isBlank()) ? "multilingual-e5-small" : modelName.trim();
        }
    }

    public record Storage(
            String endpoint,
            String region,
            String bucket,
            String accessKey,
            String secretKey,
            boolean pathStyle,
            int presignTtlSeconds) {
    }

    public record Jobs(
            long leaseSeconds,
            long heartbeatSeconds,
            long dispatchIntervalMs,
            int maxDispatchAttempts) {
    }

    public record Processing(
            String pythonBinary,
            String packageRoot,
            String workRoot,
            int taskTimeoutSeconds,
            int archiveMaxEntries,
            long archiveMaxTotalBytes,
            long archiveMaxFileBytes) {
    }
}
