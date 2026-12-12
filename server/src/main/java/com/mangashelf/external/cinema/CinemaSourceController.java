package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.TokenAuthentication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 影视片源管理端控制器（全部要求交互式管理员会话，禁止受限 Bearer API Token 越权）。 */
@RestController
@RequestMapping("/api/v1/admin/cinema/sources")
@Validated
public class CinemaSourceController {

    private final CinemaSourceService service;

    public CinemaSourceController(CinemaSourceService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list(@AuthUser CurrentUser user, Authentication authentication) {
        requireAdminSession(user, authentication);
        List<CinemaSource> items = service.listAll();
        return Map.of("items", items);
    }

    @PostMapping
    public ResponseEntity<CinemaSource> create(@AuthUser CurrentUser user,
                                               Authentication authentication,
                                               @RequestBody CinemaSourceService.SourceUpsertRequest req) {
        requireAdminSession(user, authentication);
        return ResponseEntity.status(201).body(service.create(req));
    }

    @PutMapping("/{id}")
    public CinemaSource update(@AuthUser CurrentUser user,
                               Authentication authentication,
                               @PathVariable UUID id,
                               @RequestBody CinemaSourceService.SourceUpsertRequest req) {
        requireAdminSession(user, authentication);
        return service.update(id, req);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthUser CurrentUser user,
                                       Authentication authentication,
                                       @PathVariable UUID id) {
        requireAdminSession(user, authentication);
        service.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/import-moontv")
    public CinemaSourceService.MoonTvImportResult importMoonTv(@AuthUser CurrentUser user,
                                                               Authentication authentication,
                                                               @RequestBody JsonNode body) {
        requireAdminSession(user, authentication);
        return service.importMoonTv(body);
    }

    @PostMapping("/import-subscription")
    public CinemaSourceService.SubscriptionImportResult importSubscription(
            @AuthUser CurrentUser user,
            Authentication authentication,
            @RequestBody CinemaSourceService.SubscriptionImportRequest req) {
        requireAdminSession(user, authentication);
        return service.importSubscription(req);
    }

    @GetMapping("/export-moontv")
    public CinemaSourceService.MoonTvExport exportMoonTv(@AuthUser CurrentUser user,
                                                         Authentication authentication) {
        requireAdminSession(user, authentication);
        return service.exportMoonTv();
    }

    @PostMapping("/{id}/check")
    public CinemaSource checkOne(@AuthUser CurrentUser user,
                                 Authentication authentication,
                                 @PathVariable UUID id) {
        requireAdminSession(user, authentication);
        return service.checkOne(id);
    }

    @PostMapping("/check-all")
    public Map<String, Object> checkAll(@AuthUser CurrentUser user, Authentication authentication) {
        requireAdminSession(user, authentication);
        return Map.of("items", service.checkAllEnabled());
    }

    private static void requireAdminSession(CurrentUser user, Authentication authentication) {
        if (user == null || !user.isAdmin() || authentication instanceof TokenAuthentication) {
            throw new ApiException(403, "FORBIDDEN", "只有管理员会话可以管理影视片源。");
        }
    }
}
