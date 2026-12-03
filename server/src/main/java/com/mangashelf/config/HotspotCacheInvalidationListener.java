package com.mangashelf.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.AnonymousQueue;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("api")
@ConditionalOnProperty(name = "mangashelf.hotspot-cache.broadcast-enabled", havingValue = "true", matchIfMissing = true)
public class HotspotCacheInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(HotspotCacheInvalidationListener.class);

    private final HotspotCache cache;
    private final JsonMapper jsonMapper;

    public HotspotCacheInvalidationListener(HotspotCache cache, JsonMapper jsonMapper) {
        this.cache = cache;
        this.jsonMapper = jsonMapper;
    }

    @Bean
    static AnonymousQueue hotspotCacheInvalidationQueue() {
        return new AnonymousQueue();
    }

    @Bean
    static Binding hotspotCacheInvalidationBinding(TopicExchange domainEventsExchange,
                                                    AnonymousQueue hotspotCacheInvalidationQueue) {
        return BindingBuilder.bind(hotspotCacheInvalidationQueue).to(domainEventsExchange)
                .with(RabbitTopologyConfig.ROUTING_CACHE_INVALIDATE);
    }

    @RabbitListener(queues = "#{hotspotCacheInvalidationQueue.name}", ackMode = "AUTO")
    public void onInvalidation(Message message) {
        HotspotCacheInvalidationMessage decoded;
        try {
            decoded = jsonMapper.readValue(message.getBody(), HotspotCacheInvalidationMessage.class);
        } catch (Exception e) {
            log.warn("忽略无法解析的缓存失效广播消息（{}）", e.getClass().getSimpleName());
            cache.recordInvalidRemoteMessage();
            return;
        }
        String prevTrace = MDC.get(TraceContext.MDC_TRACE_ID);
        boolean boundTrace = decoded != null && TraceContext.isValidTraceId(decoded.traceId());
        if (boundTrace) {
            MDC.put(TraceContext.MDC_TRACE_ID, decoded.traceId());
        }
        try {
            cache.applyRemoteInvalidation(decoded);
        } finally {
            if (boundTrace) {
                if (prevTrace != null) MDC.put(TraceContext.MDC_TRACE_ID, prevTrace);
                else MDC.remove(TraceContext.MDC_TRACE_ID);
            }
        }
    }
}
