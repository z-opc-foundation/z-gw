package com.zifang.z.gw.core.filter.global;

import com.zifang.z.gw.api.FilterDefinition;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.core.config.ServerConfig;
import com.zifang.z.gw.core.filter.GatewayFilterFactoryRegistry;
import com.zifang.z.gw.core.filter.factory.HystrixFilterFactory;
import com.zifang.z.gw.core.filter.factory.RetryFilterFactory;
import com.zifang.z.gw.core.router.FilterAssembler;
import com.zifang.z.gw.core.router.RouteMatcher;
import com.zifang.z.gw.core.server.GatewayHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * ErrorHandling(900) 位于 Hystrix(500)/Retry(600) 内层时，不能吞掉下游异常：
 * 修复前它 catch 后直接写响应并吞掉异常 ⇒ 熔断器永远记成功、重试永远不触发。
 * 修复后它只标注 resp.status 并重抛，异常穿过 Hystrix/Retry，
 * 最终由 GatewayHandler.runFilterChain 只写一次响应。
 */
class ErrorHandlingOuterChainTest {

    private static FullHttpRequest get(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }

    private static FullHttpResponse awaitOutbound(EmbeddedChannel ch) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            FullHttpResponse r = ch.readOutbound();
            if (r != null) return r;
            Thread.sleep(10);
        }
        return null;
    }

    /** 模拟下游代理：记录尝试次数，前 N-1 次抛 502，第 N 次成功（写 200）。 */
    private static GatewayFilter flakyProxy(AtomicInteger attempts, int failTimes) {
        return new GatewayFilter() {
            @Override public String name() { return "FlakyProxy"; }
            @Override public int order() { return 999; }
            @Override public void filter(GatewayContext ctx, GatewayFilterChain chain) {
                int n = attempts.incrementAndGet();
                if (n <= failTimes) {
                    throw new GatewayException.BadGatewayException("backend down attempt " + n);
                }
                GatewayHandler.claimResponse(ctx);
                io.netty.channel.ChannelHandlerContext nc =
                        ctx.getAttribute("netty.ctx", io.netty.channel.ChannelHandlerContext.class);
                FullHttpRequest req = ctx.getAttribute("req.original", FullHttpRequest.class);
                GatewayHandler.writeJson(nc, req, 200, "{\"ok\":true}");
            }
        };
    }

    private static EmbeddedChannel channel(RouteDefinition route, GatewayFilter... orderFilters) {
        FilterAssembler assembler = new FilterAssembler();
        assembler.addGlobalFilter(new ErrorHandlingGlobalFilter());
        for (GatewayFilter f : orderFilters) {
            assembler.addGlobalFilter(f);
        }
        RouteMatcher matcher = new RouteMatcher();
        matcher.refresh(Collections.singletonList(route));
        return new EmbeddedChannel(new GatewayHandler(new ServerConfig(), matcher, assembler, null));
    }

    @Test
    @DisplayName("Retry(600) 在 ErrorHandling(900) 外层：前两次 502 会被重试，第 3 次成功返回 200")
    void retrySeesDownstreamFailureAndRetries() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RouteDefinition route = RouteDefinition.builder()
                .id("r-retry").uri("http://127.0.0.1:1").order(0)
                .filters(Collections.singletonList(FilterDefinition.of("Retry", "retries=3,backoffMs=0")))
                .build();

        GatewayFilterFactoryRegistry reg = GatewayFilterFactoryRegistry.getInstance();
        reg.register(new RetryFilterFactory());

        // 顺序：ErrorHandling(900) 在链尾，Retry(600) 在外层，FlakyProxy(999) 在 ErrorHandling 之后
        // 但 NettyProxy(999) 必须在 ErrorHandling(900) 之后，所以这里手动把 FlakyProxy 挂在 999
        FilterAssembler assembler = new FilterAssembler();
        assembler.addGlobalFilter(new ErrorHandlingGlobalFilter());
        assembler.addGlobalFilter(flakyProxy(attempts, 2));
        RouteMatcher matcher = new RouteMatcher();
        matcher.refresh(Collections.singletonList(route));
        EmbeddedChannel ch = new EmbeddedChannel(
                new GatewayHandler(new ServerConfig(), matcher, assembler, null));

        ch.writeInbound(get("/x"));
        FullHttpResponse resp = awaitOutbound(ch);
        assertNotNull(resp, "重试成功后应写出 200 响应");
        assertEquals(HttpResponseStatus.OK, resp.status(),
                "前两次 502 应被 Retry 重试，第 3 次成功；实际 " + resp.status());
        assertEquals(3, attempts.get(), "retries=3 应共尝试 3 次才成功，实际尝试 " + attempts.get()
                + " 次 —— 若 ErrorHandling 吞掉 502，Retry 永远看不到异常只会试 1 次");
    }

    @Test
    @DisplayName("Hystrix(500) 在 ErrorHandling(900) 外层：连续 502 会记失败并最终短路 503")
    void hystrixSeesDownstreamFailureAndOpens() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RouteDefinition route = RouteDefinition.builder()
                .id("r-cb").uri("http://127.0.0.1:1").order(0)
                .filters(Collections.singletonList(FilterDefinition.of("Hystrix",
                        "errorThresholdPercentage=1,requestVolumeThreshold=1,sleepWindowMs=60000")))
                .build();

        GatewayFilterFactoryRegistry reg = GatewayFilterFactoryRegistry.getInstance();
        reg.register(new HystrixFilterFactory());

        FilterAssembler assembler = new FilterAssembler();
        assembler.addGlobalFilter(new ErrorHandlingGlobalFilter());
        assembler.addGlobalFilter(flakyProxy(attempts, 100));
        RouteMatcher matcher = new RouteMatcher();
        matcher.refresh(Collections.singletonList(route));
        EmbeddedChannel ch = new EmbeddedChannel(
                new GatewayHandler(new ServerConfig(), matcher, assembler, null));

        // 第 1 次：真实尝试 → 502（失败计数 1，达到阈值后熔断）
        ch.writeInbound(get("/x"));
        FullHttpResponse first = awaitOutbound(ch);
        assertNotNull(first);
        assertEquals(HttpResponseStatus.BAD_GATEWAY, first.status(), "第 1 次应是真实后端 502");

        // 第 2 次：熔断打开 → Hystrix 短路 503，不再打到下游
        ch.writeInbound(get("/x"));
        FullHttpResponse second = awaitOutbound(ch);
        assertNotNull(second, "熔断打开后应写出 503 响应");
        assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, second.status(),
                "第 2 次应被熔断器短路成 503；实际 " + second.status()
                        + " —— 若 ErrorHandling 吞掉异常，熔断器永远记成功不会打开");
        assertEquals(1, attempts.get(), "熔断打开后不得再打到下游，实际下游尝试 " + attempts.get());
    }

    @Test
    @DisplayName("ErrorHandling 只标注 resp.status 后重新抛出（不吞异常）")
    void errorHandlingRethrowsWithStatusAttribute() {
        ErrorHandlingGlobalFilter f = new ErrorHandlingGlobalFilter();
        GatewayContext ctx = new GatewayContext();
        ctx.setRequestId("e-1");

        try {
            f.filter(ctx, c -> {
                throw new GatewayException.RateLimitedException("slow down", 7);
            });
            throw new AssertionError("必须重新抛出 GatewayException");
        } catch (GatewayException.RateLimitedException expected) {
            assertEquals("429", ctx.getAttribute("resp.status"));
            assertEquals(expected, ctx.getAttribute("resp.gateway.exception"));
        }
    }
}
