package com.mangashelf.config;

import org.slf4j.MDC;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 标准 W3C Trace Context（traceparent）轻量工具（Wave 2-B）：
 * - 格式：00-{32位小写十六进制 trace-id}-{16位小写十六进制 span-id}-{2位 flags}；
 * - 拒绝畸形或全零 trace-id / span-id，保障与 OpenTelemetry / Grafana Tempo / Jaeger 互通；
 * - 提供同步 HTTP 与异步 RabbitMQ 消费端 MDC 绑定/清理助手。
 */
public final class TraceContext {

    public static final String HEADER_TRACEPARENT = "traceparent";
    public static final String MDC_TRACE_ID = "trace_id";
    public static final String MDC_SPAN_ID = "span_id";

    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^[0-9a-f]{32}$");
    private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ZERO_SPAN_ID = "0000000000000000";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    public record Span(String traceId, String spanId, String flags) {
        public String toTraceparent() {
            return "00-" + traceId + "-" + spanId + "-" + flags;
        }
    }

    private TraceContext() {}

    /** 解析上游 traceparent（若合法则沿用 traceId 并派生新子 spanId）；否则新建根追踪上下文。 */
    public static Span fromIncomingOrNew(String incomingTraceparent) {
        String spanId = randomHex(8);
        if (incomingTraceparent != null && !incomingTraceparent.isBlank()) {
            Matcher m = TRACEPARENT_PATTERN.matcher(incomingTraceparent.trim().toLowerCase());
            if (m.matches()) {
                String traceId = m.group(1);
                String parentSpanId = m.group(2);
                String flags = m.group(3);
                if (!ZERO_TRACE_ID.equals(traceId) && !ZERO_SPAN_ID.equals(parentSpanId)) {
                    return new Span(traceId, spanId, flags);
                }
            }
        }
        return new Span(randomHex(16), spanId, "01");
    }

    public static boolean isValidTraceId(String traceId) {
        return traceId != null && TRACE_ID_PATTERN.matcher(traceId).matches() && !ZERO_TRACE_ID.equals(traceId);
    }

    public static String currentTraceId() {
        return MDC.get(MDC_TRACE_ID);
    }

    public static String newSpanId() {
        return randomHex(8);
    }

    private static String randomHex(int numBytes) {
        byte[] bytes = new byte[numBytes];
        RANDOM.nextBytes(bytes);
        String hex = HEX.formatHex(bytes);
        if (hex.chars().allMatch(c -> c == '0')) {
            bytes[numBytes - 1] = 1;
            hex = HEX.formatHex(bytes);
        }
        return hex;
    }
}
