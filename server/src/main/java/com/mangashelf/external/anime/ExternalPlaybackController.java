package com.mangashelf.external.anime;

import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.OptionalAuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** 外部剧集播放解析与弹幕入口（拆自原 ExternalController）。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class ExternalPlaybackController {

    private final ExternalService externals;

    public ExternalPlaybackController(ExternalService externals) {
        this.externals = externals;
    }

    // ── 播放解析（M7）──

    @PostMapping("/external-episodes/{id}/resolve")
    public ExternalService.ResolveStatus resolve(@OptionalAuthUser CurrentUser user,
                                                 @PathVariable UUID id) {
        return externals.resolvePlayback(user, id);
    }

    @GetMapping("/external-episodes/{id}/resolve")
    public ExternalService.ResolveStatus resolveStatus(@OptionalAuthUser CurrentUser user,
                                                       @PathVariable UUID id) {
        return externals.resolveStatus(user, id);
    }

    // ── 弹幕（M13）──

    @GetMapping("/danmaku")
    public List<DanmakuRepository.Danmaku> listDanmaku(@OptionalAuthUser CurrentUser user,
                                                       @RequestParam UUID workId,
                                                       @RequestParam int ordinal) {
        return externals.listDanmaku(user, workId, ordinal);
    }

    public record DanmakuRequest(@NotNull UUID workId, int ordinal, UUID episodeId,
                                 long timeMs, @NotBlank @Size(max = 200) String content,
                                 String color) {}

    @PostMapping("/danmaku")
    public DanmakuRepository.Danmaku sendDanmaku(@AuthUser CurrentUser user,
                                                 @Valid @RequestBody DanmakuRequest request) {
        return externals.sendDanmaku(user, request.workId(), request.ordinal(),
                request.episodeId(), request.timeMs(), request.content(), request.color());
    }
}
