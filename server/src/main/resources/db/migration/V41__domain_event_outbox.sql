-- Wave 2-A：通用领域事件 Outbox 增量扩展与消费者幂等收件箱（expand-only，100% 兼容既有任务 Outbox）

-- 1) 扩展 outbox_events 支持 DOMAIN 领域事件，同时保留 JOB 既有语义与约束
ALTER TABLE outbox_events
    ALTER COLUMN job_id DROP NOT NULL;

ALTER TABLE outbox_events
    ADD COLUMN event_kind        text   NOT NULL DEFAULT 'JOB' CHECK (event_kind IN ('JOB', 'DOMAIN')),
    ADD COLUMN event_id          uuid,
    ADD COLUMN event_type        text,
    ADD COLUMN schema_version    int    NOT NULL DEFAULT 1,
    ADD COLUMN aggregate_type    text,
    ADD COLUMN aggregate_id      uuid,
    ADD COLUMN aggregate_version bigint NOT NULL DEFAULT 0;

ALTER TABLE outbox_events
    ADD CONSTRAINT chk_outbox_event_kind_target CHECK (
        (event_kind = 'JOB' AND job_id IS NOT NULL)
     OR (event_kind = 'DOMAIN'
         AND event_id IS NOT NULL
         AND event_type IS NOT NULL
         AND aggregate_type IS NOT NULL
         AND aggregate_id IS NOT NULL)
    );

CREATE UNIQUE INDEX uq_outbox_domain_event_id
    ON outbox_events (event_id)
    WHERE event_id IS NOT NULL;

-- 2) 消费者幂等去重与乱序版本检查表（数据库事务提交后才 ACK RabbitMQ）
CREATE TABLE consumed_domain_events (
    consumer_group    text        NOT NULL,
    event_id          uuid        NOT NULL,
    aggregate_type    text        NOT NULL,
    aggregate_id      uuid        NOT NULL,
    aggregate_version bigint      NOT NULL DEFAULT 0,
    processed_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_group, event_id)
);

CREATE INDEX idx_consumed_domain_events_agg_version
    ON consumed_domain_events (consumer_group, aggregate_type, aggregate_id, aggregate_version DESC);
