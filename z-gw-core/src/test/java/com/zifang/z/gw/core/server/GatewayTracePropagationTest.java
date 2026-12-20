package com.zifang.z.gw.core.server;

import com.zifang.util.core.trace.TraceContextHolder;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.core.config.CorsPolicy;
import com.zifang.z.gw.core.config.ServerConfig;
import com.zifang.z.gw.core.router.RouteMatcher;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关响应侧链路追踪：健康检查 / 404 / 错误 / 代理写回都回传 X-Trace-Id 与 X-Span-Id，
 * 入站合法 traceparent 沿用 traceId 并换新 spanId。
 */
class GatewayTracePropagationTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String UPSTREAM_SPAN = "00f067aa0ba902b7";
    private static final String INBOUND = "00-" + TRACE_ID + "-" + UPSTREAM_SPAN + "-01";

    @AfterEach
    void clean() {
        TraceContextHolder.stop();
    }

    private static EmbeddedChannel newChannel() {
        return new EmbeddedChannel(
                new GatewayHandler(new ServerConfig(), new RouteMatcher(), null, null));
    }

    private static FullHttpRequest request(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }

    private static ChannelHandlerContext ctxOf(EmbeddedChannel ch) {
        return ch.pipeline().firstContext();
    }

    private static EmbeddedChannel newWritableChannel() {
        return new EmbeddedChannel(new io.netty.channel.ChannelInboundHandlerAdapter());
    }

    @Test
    @DisplayName("健康检查：入站 traceparent 续接，响应回传 X-Trace-Id / X-Span-Id")
    void healthCheckEchoesTraceHeaders() {
        EmbeddedChannel ch = newChannel();
        FullHttpRequest req = request("/health");
        req.headers().set("traceparent", INBOUND);
        ch.writeInbound(req);

        FullHttpResponse resp = ch.readOutbound();
        assertNotNull(resp);
        assertEquals(TRACE_ID, resp.headers().get("X-Trace-Id"));
        String spanId = resp.headers().get("X-Span-Id");
        assertNotNull(spanId);
        assertEquals(16, spanId.length());
        assertNotEquals(UPSTREAM_SPAN, spanId);
        // 早返回路径结束后上下文已清理
        assertEquals(null, TraceContextHolder.current());
    }

    @Test
    @DisplayName("404：无 traceparent 时新建 trace，响应仍带 X-Trace-Id")
    void notFoundCarriesTraceHeaders() {
        EmbeddedChannel ch = newChannel();
        ch.writeInbound(request("/no-such-route"));

        FullHttpResponse resp = ch.readOutbound();
        assertNotNull(resp);
        assertEquals(HttpResponseStatus.NOT_FOUND, resp.status());
        String traceId = resp.headers().get("X-Trace-Id");
        assertNotNull(traceId);
        assertEquals(32, traceId.length());
        assertEquals(16, resp.headers().get("X-Span-Id").length());
    }

    @Test
    @DisplayName("错误响应与代理写回同样带上当前追踪头")
    void errorAndBackendResponsesCarryTraceHeaders() {
        EmbeddedChannel ch = newWritableChannel();
        ChannelHandlerContext nettyCtx = ctxOf(ch);
        TraceContextHolder.startFromTraceparent(INBOUND);

        GatewayHandler.writeError(nettyCtx, request("/api/orders"),
                new GatewayException.UnauthorizedException("no token"), CorsPolicy.DISABLED);
        FullHttpResponse errorResp = ch.readOutbound();
        assertNotNull(errorResp);
        assertEquals(TRACE_ID, errorResp.headers().get("X-Trace-Id"));
        assertEquals(TraceContextHolder.currentSpanId(), errorResp.headers().get("X-Span-Id"));

        FullHttpResponse backend = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.wrappedBuffer("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
        backend.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        backend.headers().set("X-Trace-Id", "backend-forged-trace");
        GatewayHandler.writeFullResponse(nettyCtx, request("/api/orders"), backend, null, CorsPolicy.DISABLED);
        FullHttpResponse proxyResp = ch.readOutbound();
        assertNotNull(proxyResp);
        assertEquals(TRACE_ID, proxyResp.headers().get("X-Trace-Id"),
                "网关本段 traceId 应覆盖后端自带的同名头");
        assertTrue(proxyResp.headers().get("X-Span-Id").length() == 16);
    }

    @Test
    @DisplayName("writeJson 带上下文时回传追踪头，上下文清理后不再带")
    void writeJsonOnlyUsesCurrentContext() {
        EmbeddedChannel ch = newWritableChannel();
        ChannelHandlerContext nettyCtx = ctxOf(ch);

        TraceContextHolder.startNew();
        String traceId = TraceContextHolder.currentTraceId();
        GatewayHandler.writeJson(nettyCtx, request("/x"), 200, "{\"ok\":true}");
        FullHttpResponse withTrace = ch.readOutbound();
        assertNotNull(withTrace);
        assertEquals(traceId, withTrace.headers().get("X-Trace-Id"));

        TraceContextHolder.stop();
        GatewayHandler.writeJson(nettyCtx, request("/x"), 200, "{\"ok\":true}");
        FullHttpResponse noTrace = ch.readOutbound();
        assertNotNull(noTrace);
        assertEquals(null, noTrace.headers().get("X-Trace-Id"));
    }
}
