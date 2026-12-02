package com.mangashelf.external.manga;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 外部漫画阅读进度（M18）：服务端保存，跨设备续读；版本号防覆盖。 */
@RestController
@RequestMapping("/api/v1/me")
public class MangaProgressController {

    private final MangaProgressRepository progressRepo;

    public MangaProgressController(MangaProgressRepository progressRepo) {
        this.progressRepo = progressRepo;
    }

    public record SaveRequest(String source, String mangaId, String chapterId, String chapterLabel,
                              int page, Integer totalPages, String title, String coverUrl,
                              Integer expectedVersion) {}

    public record ProgressSnapshot(String source, String mangaId, String chapterId, String chapterLabel,
                                   int page, Integer totalPages, String title, String coverUrl,
                                   int version, Instant updatedAt) {}

    public record ProgressRow(String source, String mangaId, String chapterId, String chapterLabel,
                              int page, Integer totalPages, String title, String coverUrl,
                              int version, Instant updatedAt) {}

    @PutMapping("/manga-progress")
    public ProgressSnapshot save(@AuthUser CurrentUser user, @RequestBody SaveRequest req) {
        if (req.source() == null || req.source().isBlank()
                || req.mangaId() == null || req.mangaId().isBlank()) {
            throw new ApiException(400, "PROGRESS_INVALID", "缺少 source 或 mangaId。");
        }
        if (req.expectedVersion() == null) {
            throw new ApiException(400, "PROGRESS_INVALID", "缺少 expectedVersion（首次写入传 0）。");
        }
        String title = req.title() == null || req.title().isBlank() ? "未命名" : req.title();
        String coverUrl = req.coverUrl() == null || req.coverUrl().isBlank()
                ? progressRepo.resolveCatalogCover(req.source(), req.mangaId(), title)
                : req.coverUrl().trim();
        String chapterLabel = req.chapterLabel() == null || req.chapterLabel().isBlank()
                ? null : req.chapterLabel().trim();
        int page = Math.max(0, req.page());
        int expected = req.expectedVersion();

        Optional<Integer> updatedVersion = expected == 0
                ? progressRepo.insertFirstVersion(user.id(), req.source(), req.mangaId(),
                        req.chapterId(), chapterLabel, page, req.totalPages(), title, coverUrl)
                : progressRepo.updateVersioned(user.id(), req.source(), req.mangaId(), expected,
                        req.chapterId(), chapterLabel, page, req.totalPages(), title, coverUrl);

        if (updatedVersion.isEmpty()) {
            throw new ApiException(409, "PROGRESS_CONFLICT", "进度已被其他设备更新，请刷新。",
                    Map.of("current", progressRepo.findSnapshot(user.id(), req.source(), req.mangaId())
                            .orElse(new ProgressSnapshot(req.source(), req.mangaId(), null, null,
                                    page, req.totalPages(), title, req.coverUrl(), 0, null))));
        }
        return progressRepo.findSnapshot(user.id(), req.source(), req.mangaId()).orElseThrow();
    }

    @GetMapping("/manga-progress")
    public List<ProgressRow> recent(@AuthUser CurrentUser user,
                                    @RequestParam(defaultValue = "20") int limit) {
        return progressRepo.listRecent(user.id(), Math.min(Math.max(limit, 1), 100));
    }
}
