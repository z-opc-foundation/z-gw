package com.zifang.z.gw.core.filter.global;

import com.zifang.util.core.gray.GrayContext;
import com.zifang.util.core.trace.TraceContextHolder;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.core.http.BackendHttpClient;
import io.netty.handler.codec.http.FullHttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TracingPropagationTest {

    private static GatewayContext ctx() {
        GatewayContext ctx = new GatewayContext();
        ctx.setMethod("GET");
        ctx.setPath("/api/orders");
        ctx.setRequestId("req-1");
        ctx.setAttribute("trace.start.ms", System.currentTimeMillis());
        return ctx;
    }

    @Test
    @DisplayName("入站合法 traceparent：沿用 traceId、换新 spanId，链内可见，结束后清理")
    void inboundTraceparentContinuesTrace() {
        String inbound = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        GatewayContext ctx = ctx();
        ctx.setAttribute("req.header.traceparent", inbound);

        AtomicReference<String> traceIdInChain = new AtomicReference<>();
        AtomicReference<String> spanIdInChain = new AtomicReference<>();
        AtomicReference<String> mdcTrace = new AtomicReference<>();
        GatewayFilterChain chain = c -> {
            traceIdInChain.set(c.getAttribute("trace.traceid", String.class));
            spanIdInChain.set(c.getAttribute("trace.spanid", String.class));
            mdcTrace.set(TraceContextHolder.currentTraceId());
        };
        new TracingGlobalFilter().filter(ctx, chain);

        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", traceIdInChain.get());
        assertNotEquals("00f067aa0ba902b7", spanIdInChain.get());
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", mdcTrace.get());
        assertTrue(ctx.getAttribute("trace.traceparent", String.class).startsWith(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-"));
        // 请求结束必须清理 thread-local / MDC，避免污染业务线程池下一请求
        assertNull(TraceContextHolder.current());
        assertEquals("no-trace", TraceContextHolder.currentTraceId());
        assertNull(GrayContext.current());
    }

    @Test
    @DisplayName("无/非法 traceparent：新建 32 位 traceId，格式化为合法 traceparent")
    void invalidTraceparentStartsNewTrace() {
        GatewayContext ctx = ctx();
        ctx.setAttribute("req.header.traceparent", "not-a-valid-header");
        new TracingGlobalFilter().filter(ctx, c -> { });

        String traceId = ctx.getAttribute("trace.traceid", String.class);
        assertEquals(32, traceId.length());
        String formatted = ctx.getAttribute("trace.traceparent", String.class);
        assertTrue(formatted.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"), formatted);
    }

    @Test
    @DisplayName("X-Gray-Tag 入站写入 GrayContext（链内 MDC 可见），出站 buildRequest 自动透传并覆盖伪造值")
    void grayTagPropagatesInboundToOutbound() throws Exception {
        GatewayContext ctx = ctx();
        ctx.setAttribute("req.header.x-gray-tag", "blue");
        AtomicReference<String> grayInChain = new AtomicReference<>();
        GatewayFilterChain chain = c -> {
            grayInChain.set(GrayContext.current());
            Map<String, String> rawHeaders = new HashMap<>();
            rawHeaders.put("traceparent", "00-00000000000000000000000000000000-0000000000000000-00");
            rawHeaders.put("X-Gray-Tag", "forged");
            c.setAttribute("req.headers", rawHeaders);
            FullHttpRequest out;
            try {
                out = invokeBuild(c);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertEquals(c.getAttribute("trace.traceparent", String.class), out.headers().get("traceparent"));
            assertEquals("blue", out.headers().get("X-Gray-Tag"));
        };
        new TracingGlobalFilter().filter(ctx, chain);
        assertEquals("blue", grayInChain.get());
    }

    private static FullHttpRequest invokeBuild(GatewayContext ctx) throws Exception {
        java.lang.reflect.Method m = BackendHttpClient.class.getDeclaredMethod(
                "buildRequest", GatewayContext.class, String.class);
        m.setAccessible(true);
        return (FullHttpRequest) m.invoke(null, ctx, "http://backend.internal:8080/api");
    }
}
