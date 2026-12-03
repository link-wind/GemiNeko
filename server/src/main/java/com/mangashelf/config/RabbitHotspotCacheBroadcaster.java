package com.mangashelf.config;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 基于 RabbitMQ 的异步有界 L1 缓存失效广播器：
 * - 业务线程仅执行非阻塞入队（默认队列上限 256），绝不被 RabbitMQ 抖动阻塞；
 * - 后台单线程顺序投递并监听 Broker Publisher Confirm（开启时识别 nack/超时），异常只告警计数不中断业务。
 */
@Component
@ConditionalOnProperty(name = "mangashelf.hotspot-cache.broadcast-enabled", havingValue = "true", matchIfMissing = true)
public class RabbitHotspotCacheBroadcaster implements HotspotCacheBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(RabbitHotspotCacheBroadcaster.class);
    private static final int DEFAULT_QUEUE_CAPACITY = 256;
    private static final long CONFIRM_TIMEOUT_SECONDS = 3;

    private final RabbitTemplate rabbit;
    private final MeterRegistry registry;
    private final ThreadPoolExecutor sender;

    @Autowired
    public RabbitHotspotCacheBroadcaster(RabbitTemplate rabbit, ObjectProvider<MeterRegistry> registry) {
        this(rabbit, registry == null ? null : registry.getIfAvailable(), DEFAULT_QUEUE_CAPACITY);
    }

    RabbitHotspotCacheBroadcaster(RabbitTemplate rabbit, MeterRegistry registry, int queueCapacity) {
        this.rabbit = rabbit;
        this.registry = registry;
        int cap = Math.max(1, queueCapacity);
        this.sender = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(cap),
                r -> {
                    Thread t = new Thread(r, "hotspot-cache-broadcaster");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void publish(HotspotCacheInvalidationMessage message) {
        try {
            sender.execute(() -> sendToBroker(message));
        } catch (RejectedExecutionException full) {
            throw full;
        }
    }

    private void sendToBroker(HotspotCacheInvalidationMessage message) {
        try {
            boolean confirms = rabbit.getConnectionFactory() != null
                    && rabbit.getConnectionFactory().isPublisherConfirms();
            if (confirms) {
                CorrelationData correlation = new CorrelationData("cache-inv-" + UUID.randomUUID());
                rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE,
                        RabbitTopologyConfig.ROUTING_CACHE_INVALIDATE, message, correlation);
                CorrelationData.Confirm confirm = correlation.getFuture()
                        .get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (confirm == null || !confirm.ack()) {
                    log.warn("缓存失效广播被 Broker 拒绝（nack）");
                    recordBroker("nack");
                } else {
                    recordBroker("ack");
                }
            } else {
                rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE,
                        RabbitTopologyConfig.ROUTING_CACHE_INVALIDATE, message);
                recordBroker("ack");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            recordBroker("error");
        } catch (Exception e) {
            log.warn("缓存失效广播后台投递失败（{}）", e.getClass().getSimpleName());
            recordBroker("error");
        }
    }

    private void recordBroker(String result) {
        if (registry == null) return;
        registry.counter("mangashelf.hotspot.cache.broadcast", "direction", "broker", "result", result).increment();
    }

    @PreDestroy
    void shutdown() {
        sender.shutdownNow();
    }
}
