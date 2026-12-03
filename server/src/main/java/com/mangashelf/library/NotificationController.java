package com.mangashelf.library;

import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.library.NotificationService.MarkAllReadResponse;
import com.mangashelf.library.NotificationService.NotificationPage;
import com.mangashelf.library.NotificationService.UnreadCountResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/me/notifications")
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public NotificationPage list(@AuthUser CurrentUser user,
                                 @RequestParam(defaultValue = "false") boolean unreadOnly,
                                 @RequestParam(required = false) Integer limit) {
        return notifications.list(user, unreadOnly, limit);
    }

    @GetMapping("/unread-count")
    public UnreadCountResponse unreadCount(@AuthUser CurrentUser user) {
        return notifications.unreadCount(user);
    }

    @PostMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@AuthUser CurrentUser user, @PathVariable UUID id) {
        notifications.markRead(user, id);
    }

    @PostMapping("/read-all")
    public MarkAllReadResponse markAllRead(@AuthUser CurrentUser user) {
        return notifications.markAllRead(user);
    }
}
