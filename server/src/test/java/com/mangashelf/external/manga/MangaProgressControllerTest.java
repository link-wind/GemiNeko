package com.mangashelf.external.manga;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.CurrentUser;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MangaProgressControllerTest {

    private final MangaProgressRepository repo = mock(MangaProgressRepository.class);
    private final MangaProgressController controller = new MangaProgressController(repo);
    private final CurrentUser user = new CurrentUser(UUID.randomUUID(), "reader", "USER");

    @Test
    void saveResolvesFallbackCoverAndInsertsVersionOne() {
        Instant now = Instant.now();
        when(repo.resolveCatalogCover("copymanga", "onepiece", "海贼王")).thenReturn("https://img/cover.jpg");
        when(repo.insertFirstVersion(user.id(), "copymanga", "onepiece", "ch1", "第1话",
                3, 24, "海贼王", "https://img/cover.jpg")).thenReturn(Optional.of(1));
        when(repo.findSnapshot(user.id(), "copymanga", "onepiece"))
                .thenReturn(Optional.of(new MangaProgressController.ProgressSnapshot(
                        "copymanga", "onepiece", "ch1", "第1话", 3, 24,
                        "海贼王", "https://img/cover.jpg", 1, now)));

        var snap = controller.save(user, new MangaProgressController.SaveRequest(
                "copymanga", "onepiece", "ch1", " 第1话 ", 3, 24, "海贼王", "", 0));

        assertThat(snap.version()).isEqualTo(1);
        assertThat(snap.coverUrl()).isEqualTo("https://img/cover.jpg");
    }

    @Test
    void saveReturns409WithCurrentSnapshotOnVersionConflict() {
        Instant now = Instant.now();
        when(repo.updateVersioned(eq(user.id()), eq("bilibili"), eq("mc123"), eq(2),
                eq("ch5"), eq("第5话"), eq(0), eq(18), eq("测试漫"), eq("https://img/a.jpg")))
                .thenReturn(Optional.empty());
        var current = new MangaProgressController.ProgressSnapshot(
                "bilibili", "mc123", "ch6", "第6话", 10, 20, "测试漫", "https://img/a.jpg", 3, now);
        when(repo.findSnapshot(user.id(), "bilibili", "mc123")).thenReturn(Optional.of(current));

        assertThatThrownBy(() -> controller.save(user, new MangaProgressController.SaveRequest(
                "bilibili", "mc123", "ch5", "第5话", -2, 18, "测试漫", "https://img/a.jpg", 2)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("PROGRESS_CONFLICT");
                    assertThat(api.getDetails()).containsEntry("current", current);
                });
    }

    @Test
    void recentClampsLimitBounds() {
        when(repo.listRecent(any(), anyInt())).thenReturn(List.of());

        controller.recent(user, 500);
        verify(repo).listRecent(user.id(), 100);

        controller.recent(user, 0);
        verify(repo).listRecent(user.id(), 1);
    }
}
