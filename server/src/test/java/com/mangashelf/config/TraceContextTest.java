package com.mangashelf.config;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TraceContextTest {

    @Test
    void preservesValidIncomingTraceIdAndMintsChildSpanId() {
        String incoming = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        TraceContext.Span span = TraceContext.fromIncomingOrNew(incoming);

        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId());
        assertNotEquals("00f067aa0ba902b7", span.spanId());
        assertEquals(16, span.spanId().length());
        assertTrue(span.toTraceparent().startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-"));
    }

    @Test
    void rejectsMalformedOrAllZeroTraceparentAndGeneratesValidRootSpan() {
        TraceContext.Span fromZero = TraceContext.fromIncomingOrNew(
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01");
        assertTrue(TraceContext.isValidTraceId(fromZero.traceId()));
        assertNotEquals("00000000000000000000000000000000", fromZero.traceId());

        TraceContext.Span fromGarbage = TraceContext.fromIncomingOrNew("not-a-traceparent");
        assertTrue(TraceContext.isValidTraceId(fromGarbage.traceId()));
        assertTrue(fromGarbage.toTraceparent().matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$"));
    }

    @Test
    void observabilityFilterPropagatesTraceparentToMdcAndResponseHeaderAndCleansUp() throws Exception {
        RequestObservabilityFilter filter = new RequestObservabilityFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/works");
        req.addHeader(TraceContext.HEADER_TRACEPARENT,
                "00-abcdef0123456789abcdef0123456789-1234567890abcdef-01");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<String> seenTraceId = new AtomicReference<>();
        AtomicReference<String> seenRequestId = new AtomicReference<>();
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
                seenTraceId.set(MDC.get(TraceContext.MDC_TRACE_ID));
                seenRequestId.set(MDC.get("request_id"));
            }
        };

        filter.doFilter(req, resp, chain);

        assertEquals("abcdef0123456789abcdef0123456789", seenTraceId.get());
        assertNotNull(seenRequestId.get());
        assertTrue(resp.getHeader(TraceContext.HEADER_TRACEPARENT)
                .startsWith("00-abcdef0123456789abcdef0123456789-"));
        assertNull(MDC.get(TraceContext.MDC_TRACE_ID), "过滤器退出后应清理 trace_id MDC");
        assertNull(MDC.get("request_id"), "过滤器退出后应清理 request_id MDC");
    }
}
