package com.mangashelf.library;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.config.ApiException;
import com.mangashelf.identity.CurrentUser;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** 统一收藏：本地作品、外部漫画、外部番剧目录条目（separate-favorites-and-history）。 */
@Service
public class FavoritesService {

    private static final int MAX_TITLE = 200;
    private static final int MAX_KEY_LEN = 64;
    private static final int MAX_COVER_LEN = 1000;

    private final FavoriteRepository favorites;
    private final CatalogService catalog;

    public FavoritesService(FavoriteRepository favorites, CatalogService catalog) {
        this.favorites = favorites;
        this.catalog = catalog;
    }

    public List<FavoriteRepository.FavoriteRow> list(CurrentUser user, String type) {
        String normalized = type == null || type.isBlank() || "all".equals(type) ? null : type;
        if (normalized != null && !List.of("work", "manga", "catalog", "cinema").contains(normalized)) {
            throw new ApiException(400, "INVALID_ARGUMENT", "未知收藏类型：" + type);
        }
        return favorites.list(user.id(), normalized);
    }

    public void addWork(CurrentUser user, UUID workId) {
        catalog.requireVisibleWork(user, workId);
        favorites.addWork(user.id(), workId);
    }

    public void removeWork(CurrentUser user, UUID workId) {
        favorites.removeWork(user.id(), workId);
    }

    public void addManga(CurrentUser user, String source, String mangaId, String title) {
        if (source == null || source.isBlank() || mangaId == null || mangaId.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "缺少 source 或 mangaId。");
        }
        String safeTitle = title == null || title.isBlank() ? null : title.trim();
        if (safeTitle != null && safeTitle.length() > MAX_TITLE) {
            safeTitle = safeTitle.substring(0, MAX_TITLE);
        }
        favorites.addManga(user.id(), source.trim(), mangaId.trim(), safeTitle);
    }

    public void removeManga(CurrentUser user, String source, String mangaId) {
        if (source == null || source.isBlank() || mangaId == null || mangaId.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "缺少 source 或 mangaId。");
        }
        favorites.removeManga(user.id(), source.trim(), mangaId.trim());
    }

    public void addCatalog(CurrentUser user, UUID itemId) {
        if (!favorites.catalogItemExists(itemId)) {
            throw new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。");
        }
        favorites.addCatalog(user.id(), itemId);
    }

    public void removeCatalog(CurrentUser user, UUID itemId) {
        favorites.removeCatalog(user.id(), itemId);
    }

    public void addCinema(CurrentUser user, String sourceKey, String vodId, String title, String coverUrl) {
        String key = requireCinemaKey(sourceKey, "sourceKey");
        String id = requireCinemaKey(vodId, "vodId");
        favorites.addCinema(user.id(), key, id, normalizeTitle(title), sanitizeCoverUrl(coverUrl));
    }

    public void removeCinema(CurrentUser user, String sourceKey, String vodId) {
        String key = requireCinemaKey(sourceKey, "sourceKey");
        String id = requireCinemaKey(vodId, "vodId");
        favorites.removeCinema(user.id(), key, id);
    }

    public String setCinemaStatus(CurrentUser user, String sourceKey, String vodId,
                                  String title, String coverUrl, String rawStatus) {
        String status = normalizeStatus(rawStatus);
        String key = requireCinemaKey(sourceKey, "sourceKey");
        String id = requireCinemaKey(vodId, "vodId");
        favorites.setCinemaStatus(user.id(), key, id, normalizeTitle(title), sanitizeCoverUrl(coverUrl), status);
        return status;
    }

    public String setWorkStatus(CurrentUser user, UUID workId, String rawStatus) {
        String status = normalizeStatus(rawStatus);
        catalog.requireVisibleWork(user, workId);
        favorites.setWorkStatus(user.id(), workId, status);
        return status;
    }

    public String setMangaStatus(CurrentUser user, String source, String mangaId, String title, String rawStatus) {
        String status = normalizeStatus(rawStatus);
        if (source == null || source.isBlank() || mangaId == null || mangaId.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "缺少 source 或 mangaId。");
        }
        String safeTitle = title == null || title.isBlank() ? null : title.trim();
        if (safeTitle != null && safeTitle.length() > MAX_TITLE) {
            safeTitle = safeTitle.substring(0, MAX_TITLE);
        }
        favorites.setMangaStatus(user.id(), source.trim(), mangaId.trim(), safeTitle, status);
        return status;
    }

    public String setCatalogStatus(CurrentUser user, UUID itemId, String rawStatus) {
        String status = normalizeStatus(rawStatus);
        if (!favorites.catalogItemExists(itemId)) {
            throw new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。");
        }
        favorites.setCatalogStatus(user.id(), itemId, status);
        return status;
    }

    private static String normalizeStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "缺少状态参数 status（WATCHING 或 COMPLETED）。");
        }
        String up = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!FavoriteRepository.STATUS_WATCHING.equals(up) && !FavoriteRepository.STATUS_COMPLETED.equals(up)) {
            throw new ApiException(400, "INVALID_ARGUMENT", "不支持的收藏状态：" + raw);
        }
        return up;
    }

    private static String requireCinemaKey(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "缺少 " + field + "。");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_KEY_LEN) {
            throw new ApiException(400, "INVALID_ARGUMENT", field + " 长度不能超过 " + MAX_KEY_LEN + " 字符。");
        }
        return trimmed;
    }

    private static String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        String trimmed = title.trim();
        return trimmed.length() > MAX_TITLE ? trimmed.substring(0, MAX_TITLE) : trimmed;
    }

    private static String sanitizeCoverUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_COVER_LEN) {
            throw new ApiException(400, "INVALID_ARGUMENT", "coverUrl 长度超过限制。");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isWhitespace(c)) {
                throw new ApiException(400, "INVALID_ARGUMENT", "coverUrl 包含非法字符。");
            }
        }
        if (trimmed.contains("..") || trimmed.contains("\\")) {
            throw new ApiException(400, "INVALID_ARGUMENT", "coverUrl 包含非法路径字符。");
        }
        if (trimmed.startsWith("/api/v1/cinema/douban-poster?")
                || trimmed.startsWith("/api/v1/cinema/tmdb-poster?")) {
            return trimmed;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return trimmed;
        }
        throw new ApiException(400, "INVALID_ARGUMENT", "coverUrl 仅允许 http/https 或站内影视海报代理路径。");
    }
}
