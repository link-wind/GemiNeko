package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.CurrentUser;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** 服务端影视观看进度服务：统一 expectedVersion 乐观锁与安全字段校验。 */
@Service
public class CinemaProgressService {

    private static final int MAX_KEY_LEN = 64;
    private static final int MAX_TITLE_LEN = 200;
    private static final int MAX_LABEL_LEN = 120;
    private static final int MAX_COVER_LEN = 1000;

    public record SaveRequest(
            String sourceKey,
            String vodId,
            String title,
            String coverUrl,
            Integer lineIndex,
            String lineName,
            Integer ordinal,
            String episodeLabel,
            Long positionMs,
            Long durationMs,
            Integer expectedVersion) {
    }

    private final CinemaProgressRepository repository;

    public CinemaProgressService(CinemaProgressRepository repository) {
        this.repository = repository;
    }

    public CinemaProgressRepository.ProgressSnapshot save(CurrentUser user, SaveRequest req) {
        if (req == null) {
            throw new ApiException(400, "PROGRESS_INVALID", "请求体不能为空。");
        }
        String sourceKey = requireKey(req.sourceKey(), "sourceKey");
        String vodId = requireKey(req.vodId(), "vodId");
        if (req.expectedVersion() == null || req.expectedVersion() < 0) {
            throw new ApiException(400, "PROGRESS_INVALID", "缺少有效的 expectedVersion（首次写入传 0）。");
        }
        int lineIndex = req.lineIndex() == null ? 0 : req.lineIndex();
        int ordinal = req.ordinal() == null ? 1 : req.ordinal();
        long positionMs = req.positionMs() == null ? 0L : req.positionMs();
        Long durationMs = req.durationMs();
        if (lineIndex < 0 || ordinal < 1 || positionMs < 0 || (durationMs != null && durationMs < 0)) {
            throw new ApiException(400, "PROGRESS_INVALID", "线路、集号或播放位置参数非法。");
        }
        String title = normalizeRequiredTitle(req.title());
        String coverUrl = sanitizeCoverUrl(req.coverUrl());
        String lineName = trimToMax(req.lineName(), MAX_LABEL_LEN);
        String episodeLabel = trimToMax(req.episodeLabel(), MAX_LABEL_LEN);
        int expected = req.expectedVersion();

        Optional<CinemaProgressRepository.ProgressSnapshot> saved = expected == 0
                ? repository.insertFirstVersion(user.id(), sourceKey, vodId, title, coverUrl,
                        lineIndex, lineName, ordinal, episodeLabel, positionMs, durationMs)
                : repository.updateVersioned(user.id(), sourceKey, vodId, expected, title, coverUrl,
                        lineIndex, lineName, ordinal, episodeLabel, positionMs, durationMs);

        if (saved.isEmpty()) {
            CinemaProgressRepository.ProgressSnapshot current = repository.findSnapshot(user.id(), sourceKey, vodId)
                    .orElse(new CinemaProgressRepository.ProgressSnapshot(
                            sourceKey, vodId, title, coverUrl, lineIndex, lineName,
                            ordinal, episodeLabel, positionMs, durationMs, 0, null));
            throw new ApiException(409, "PROGRESS_CONFLICT", "影视观看进度已被其他设备更新，请刷新。",
                    Map.of("current", current));
        }
        return saved.get();
    }

    public List<CinemaProgressRepository.ProgressSnapshot> listRecent(CurrentUser user, int limit) {
        return repository.listRecent(user.id(), Math.min(Math.max(limit, 1), 100));
    }

    public Optional<CinemaProgressRepository.ProgressSnapshot> findOne(CurrentUser user, String sourceKey, String vodId) {
        return repository.findSnapshot(user.id(), requireKey(sourceKey, "sourceKey"), requireKey(vodId, "vodId"));
    }

    public void deleteOne(CurrentUser user, String sourceKey, String vodId) {
        repository.deleteItem(user.id(), requireKey(sourceKey, "sourceKey"), requireKey(vodId, "vodId"));
    }

    private static String requireKey(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ApiException(400, "PROGRESS_INVALID", "缺少 " + field + "。");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_KEY_LEN) {
            throw new ApiException(400, "PROGRESS_INVALID", field + " 长度超过限制。");
        }
        return trimmed;
    }

    private static String normalizeRequiredTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未命名影视";
        }
        String trimmed = raw.trim();
        return trimmed.length() > MAX_TITLE_LEN ? trimmed.substring(0, MAX_TITLE_LEN) : trimmed;
    }

    private static String trimToMax(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static String sanitizeCoverUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_COVER_LEN) {
            throw new ApiException(400, "PROGRESS_INVALID", "coverUrl 长度超过限制。");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isWhitespace(c)) {
                throw new ApiException(400, "PROGRESS_INVALID", "coverUrl 包含非法字符。");
            }
        }
        if (trimmed.contains("..") || trimmed.contains("\\")) {
            throw new ApiException(400, "PROGRESS_INVALID", "coverUrl 包含非法路径字符。");
        }
        if (trimmed.startsWith("/api/v1/cinema/douban-poster?")
                || trimmed.startsWith("/api/v1/cinema/tmdb-poster?")) {
            return trimmed;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return trimmed;
        }
        throw new ApiException(400, "PROGRESS_INVALID", "coverUrl 仅允许 http/https 或站内影视海报代理路径。");
    }
}
