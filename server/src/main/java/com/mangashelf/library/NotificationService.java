package com.mangashelf.library;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.DomainEventMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class NotificationService {

    static final String EPISODES_UPDATED = "external.anime_catalog.episodes_updated";
    static final String CHAPTER_PUBLISHED = "catalog.chapter.published";
    static final String WORK_PUBLISHED = "catalog.work.published";

    public record NotificationItem(UUID id, String kind, String targetType, UUID targetId, String title,
                                   String summary, Instant readAt, Instant createdAt) {}

    public record NotificationPage(long unreadCount, List<NotificationItem> items) {}
    public record UnreadCountResponse(long unreadCount) {}
    public record MarkAllReadResponse(int marked) {}

    private final NotificationRepository notifications;
    private final TransactionTemplate snapshotReadTx;

    @Autowired
    NotificationService(NotificationRepository notifications,
                        ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this.notifications = notifications;
        PlatformTransactionManager txManager = txManagerProvider == null ? null : txManagerProvider.getIfAvailable();
        if (txManager != null) {
            TransactionTemplate tx = new TransactionTemplate(txManager);
            tx.setReadOnly(true);
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            this.snapshotReadTx = tx;
        } else {
            this.snapshotReadTx = null;
        }
    }

    NotificationService(NotificationRepository notifications) {
        this(notifications, null);
    }

    public NotificationPage list(CurrentUser user, boolean unreadOnly, Integer limit) {
        int effectiveLimit = 30;
        if (limit != null) {
            if (limit < 1 || limit > 100) {
                throw new ApiException(400, "INVALID_LIMIT", "limit 必须在 1 到 100 之间。");
            }
            effectiveLimit = limit;
        }
        int finalLimit = effectiveLimit;
        if (snapshotReadTx != null) {
            return snapshotReadTx.execute(status -> new NotificationPage(
                    notifications.countUnread(user.id()),
                    notifications.listForUser(user.id(), unreadOnly, finalLimit)));
        }
        return new NotificationPage(notifications.countUnread(user.id()),
                notifications.listForUser(user.id(), unreadOnly, finalLimit));
    }

    public UnreadCountResponse unreadCount(CurrentUser user) {
        return new UnreadCountResponse(notifications.countUnread(user.id()));
    }

    public void markRead(CurrentUser user, UUID notificationId) {
        if (!notifications.markRead(user.id(), notificationId)) {
            throw new ApiException(404, "NOTIFICATION_NOT_FOUND", "通知不存在。");
        }
    }

    public MarkAllReadResponse markAllRead(CurrentUser user) {
        return new MarkAllReadResponse(notifications.markAllRead(user.id()));
    }

    public int fanOutForEvent(DomainEventMessage event) {
        return switch (event.eventType()) {
            case EPISODES_UPDATED -> notifications.fanOutCatalogEpisodeUpdated(
                    event.aggregateId(),
                    event.milestoneCount() == null ? 0 : event.milestoneCount(),
                    event.eventId());
            case CHAPTER_PUBLISHED -> notifications.fanOutWorkChapterPublished(
                    event.aggregateId(), event.detailId(), event.eventId());
            case WORK_PUBLISHED -> notifications.fanOutWorkPublished(event.aggregateId(), event.eventId());
            default -> throw new IllegalArgumentException("不支持的通知事件类型: " + event.eventType());
        };
    }
}
