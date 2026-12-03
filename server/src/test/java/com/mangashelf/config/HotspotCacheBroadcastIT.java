package com.mangashelf.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HotspotCacheBroadcastIT {

    @Configuration(proxyBeanMethods = false)
    @EnableRabbit
    static class ListenerConfig {}

    @Test
    void propagatesInvalidationToAnotherApiInstanceAndSkipsTheOrigin() throws Exception {
        try (var broker = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"))) {
            broker.start();
            try (var apiA = startApi(broker); var apiB = startApi(broker)) {
                HotspotCache a = apiA.getBean(HotspotCache.class);
                HotspotCache b = apiB.getBean(HotspotCache.class);
                assertNotEquals(a.instanceId(), b.instanceId());
                String key = "catalog-page:1";
                a.getOrLoad("catalog", key, Duration.ofMinutes(1), () -> "old");
                b.getOrLoad("catalog", key, Duration.ofMinutes(1), () -> "old");

                long start = System.nanoTime();
                a.invalidatePrefix("catalog-");
                assertEquals(0, a.size());
                // 先专心观测对端 B 的本地失效完成时间，避免把 A 的重新回填混入延迟测量
                long deadline = start + Duration.ofSeconds(2).toNanos();
                while (b.size() != 0 && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                long elapsedMicros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
                System.out.printf("HotspotCache broadcast staleness upper bound: %.3f ms%n", elapsedMicros / 1000.0);
                assertEquals(0, b.size(), "对端 API 实例应在 2s 内完成 L1 失效");
                assertTrue(elapsedMicros < 500_000, () -> "缓存广播传播耗时偏高: " + elapsedMicros + " μs");

                awaitMetric(apiA, "broker", "ack");
                awaitMetric(apiA, "receive", "self_skip");
                awaitMetric(apiB, "receive", "ok");

                // 验证发送端 A 重新装载后不受回环消息误清
                a.getOrLoad("catalog", key, Duration.ofMinutes(1), () -> "fresh");
                assertEquals("fresh", a.getOrLoad("catalog", key, Duration.ofMinutes(1), () -> "unexpected"));
            }
        }
    }

    private static AnnotationConfigApplicationContext startApi(RabbitMQContainer broker) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("api");
        context.register(ListenerConfig.class, RabbitTopologyConfig.class, HotspotCache.class,
                RabbitHotspotCacheBroadcaster.class, HotspotCacheInvalidationListener.class);
        context.registerBean(SimpleMeterRegistry.class);
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        context.registerBean(CachingConnectionFactory.class, () -> {
            var cf = new CachingConnectionFactory(broker.getHost(), broker.getAmqpPort());
            cf.setUsername(broker.getAdminUsername());
            cf.setPassword(broker.getAdminPassword());
            cf.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
            return cf;
        });
        context.registerBean(RabbitAdmin.class, () -> new RabbitAdmin(context.getBean(CachingConnectionFactory.class)));
        context.registerBean("rabbitListenerContainerFactory", SimpleRabbitListenerContainerFactory.class, () -> {
            var factory = new SimpleRabbitListenerContainerFactory();
            factory.setConnectionFactory(context.getBean(CachingConnectionFactory.class));
            return factory;
        });
        context.refresh();
        return context;
    }

    private static void awaitMetric(AnnotationConfigApplicationContext api, String direction, String result)
            throws InterruptedException {
        var counter = api.getBean(SimpleMeterRegistry.class)
                .counter("mangashelf.hotspot.cache.broadcast", "direction", direction, "result", result);
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (counter.count() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(1, counter.count(), () -> "预期指标 " + direction + "/" + result + " 为 1");
    }
}
