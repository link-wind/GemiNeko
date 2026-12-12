package com.mangashelf.external.cinema;

import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 影视观看进度控制器（全部要求登录会话；采用 expectedVersion 乐观锁防跨设备覆盖）。 */
@RestController
@RequestMapping("/api/v1/me/cinema-progress")
@Validated
public class CinemaProgressController {

    private final CinemaProgressService service;

    public CinemaProgressController(CinemaProgressService service) {
        this.service = service;
    }

    @PutMapping
    public CinemaProgressRepository.ProgressSnapshot save(@AuthUser CurrentUser user,
                                                          @RequestBody CinemaProgressService.SaveRequest req) {
        return service.save(user, req);
    }

    @GetMapping
    public List<CinemaProgressRepository.ProgressSnapshot> listRecent(
            @AuthUser CurrentUser user,
            @RequestParam(defaultValue = "20") int limit) {
        return service.listRecent(user, limit);
    }

    @GetMapping("/item")
    public ResponseEntity<CinemaProgressRepository.ProgressSnapshot> getItem(
            @AuthUser CurrentUser user,
            @RequestParam String sourceKey,
            @RequestParam String vodId) {
        return service.findOne(user, sourceKey, vodId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @DeleteMapping("/item")
    public ResponseEntity<Void> deleteItem(@AuthUser CurrentUser user,
                                           @RequestParam String sourceKey,
                                           @RequestParam String vodId) {
        service.deleteOne(user, sourceKey, vodId);
        return ResponseEntity.noContent().build();
    }
}
