package com.mangashelf.external.discovery;

import com.mangashelf.config.ApiException;
import com.mangashelf.external.provider.MangaSource;
import com.mangashelf.external.provider.MangaSourceRegistry;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.TokenAuthentication;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@Profile("api")
@RequestMapping("/api/v1")
public class CatalogLinkController {

    public record RegisterLinkRequest(@NotBlank String source, @NotBlank String mangaId,
                                      @NotBlank @Size(max = 500) String evidenceNote) {}

    private final CatalogLinkRepository links;
    private final MangaSourceRegistry mangaSources;

    public CatalogLinkController(CatalogLinkRepository links, MangaSourceRegistry mangaSources) {
        this.links = links;
        this.mangaSources = mangaSources;
    }

    @GetMapping("/manga-catalog/related-anime")
    public ResponseEntity<List<CatalogLinkRepository.AnimeLink>> relatedAnime(
            @RequestParam String source, @RequestParam String mangaId) {
        validateMangaKey(source, mangaId);
        var related = canOpenManga(source) ? links.relatedAnime(source, mangaId)
                : List.<CatalogLinkRepository.AnimeLink>of();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(related);
    }

    @GetMapping("/catalog-items/{id}/related-manga")
    public ResponseEntity<List<CatalogLinkRepository.MangaLink>> relatedManga(@PathVariable UUID id) {
        var related = links.relatedManga(id).stream()
                .filter(item -> canOpenManga(item.source()))
                .toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(related);
    }

    @GetMapping("/admin/catalog-items/{id}/manga-links")
    public ResponseEntity<List<CatalogLinkRepository.ManagedMangaLink>> managedManga(
            @AuthUser CurrentUser user, Authentication authentication, @PathVariable UUID id) {
        requireAdminSession(user, authentication);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(links.managedManga(id));
    }

    @PutMapping("/admin/catalog-items/{id}/manga-links")
    public ResponseEntity<Void> register(@AuthUser CurrentUser user, Authentication authentication,
                                         @PathVariable UUID id, @Valid @RequestBody RegisterLinkRequest request) {
        requireAdminSession(user, authentication);
        links.register(id, request.source(), request.mangaId(), request.evidenceNote().strip(), user.id());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/admin/catalog-items/{id}/manga-links")
    public ResponseEntity<Void> remove(@AuthUser CurrentUser user, Authentication authentication,
                                       @PathVariable UUID id, @RequestParam String source,
                                       @RequestParam String mangaId) {
        requireAdminSession(user, authentication);
        validateMangaKey(source, mangaId);
        links.remove(id, source, mangaId);
        return ResponseEntity.noContent().build();
    }

    private boolean canOpenManga(String source) {
        return mangaSources.find(source)
                .filter(entry -> entry.capabilities().contains(MangaSource.Capability.DETAIL))
                .isPresent();
    }

    private static void requireAdminSession(CurrentUser user, Authentication authentication) {
        if (!user.isAdmin() || authentication instanceof TokenAuthentication) {
            throw new ApiException(403, "FORBIDDEN", "需要管理员会话。");
        }
    }

    private static void validateMangaKey(String source, String mangaId) {
        if (source.isBlank() || mangaId.isBlank()) {
            throw new ApiException(400, "INVALID_ARGUMENT", "漫画来源和作品标识不能为空。");
        }
    }
}
