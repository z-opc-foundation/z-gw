package com.zifang.z.gw.core.router;

import com.zifang.z.gw.api.FilterDefinition;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.core.filter.GatewayFilterFactoryRegistry;
import com.zifang.z.gw.core.filter.factory.HystrixFilterFactory;
import com.zifang.z.gw.core.filter.factory.RateLimitFilterFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 路由级过滤器必须按路由缓存实例。
 *
 * <p>修复前 {@code FilterAssembler.assemble} 每个请求都调 {@code factory.apply}，
 * 有状态的限流桶/熔断窗口每次都被重建（桶恒满、熔断器恒 CLOSED），
 * 限流与熔断在真实请求路径上等于没生效。</p>
 */
class FilterAssemblerRouteCacheTest {

    private static FilterAssembler assembler() {
        GatewayFilterFactoryRegistry reg = new GatewayFilterFactoryRegistry();
        reg.register(new RateLimitFilterFactory());
        reg.register(new HystrixFilterFactory());
        return new FilterAssembler(reg);
    }

    private static RouteDefinition route(String id, FilterDefinition fd) {
        return RouteDefinition.builder()
                .id(id)
                .uri("http://127.0.0.1:1")
                .order(0)
                .filters(Collections.singletonList(fd))
                .build();
    }

    private static GatewayContext ctx(String routeId) {
        GatewayContext c = new GatewayContext();
        c.setRequestId("req-1");
        c.setMethod("GET");
        c.setPath("/api/x");
        c.setClientIp("10.0.0.1");
        c.setMatchedRoute(RouteDefinition.builder().id(routeId).uri("http://x").build());
        return c;
    }

    private static final GatewayFilterChain NOOP = c -> { };

    @Test
    @DisplayName("同一路由多次 assemble：限流器状态跨请求保留，第 3 次被 429 拦住")
    void rateLimiterStatePersistsAcrossRequests() {
        FilterAssembler a = assembler();
        RouteDefinition r = route("r1", FilterDefinition.of("RequestRateLimiter",
                "replenishRate=1,burstCapacity=2"));

        int limited = 0;
        for (int i = 0; i < 6; i++) {
            try {
                a.assemble(ctx("r1"), r).filter(ctx("r1"));
            } catch (GatewayException.RateLimitedException e) {
                limited++;
            }
        }
        // 若每请求新建桶，容量 2 的桶每次都是满的，6 次会全部放行
        assertTrue(limited >= 3,
                "burstCapacity=2 连打 6 次至少应拒 3 次，实测只拒 " + limited + " 次"
                        + " —— 限流器实例被每请求重建，状态丢了");
    }

    @Test
    @DisplayName("同一路由多次 assemble：熔断器状态跨请求保留，失败率越线后 503 短路")
    void circuitBreakerStatePersistsAcrossRequests() {
        FilterAssembler a = assembler();
        // 路由级 Hystrix(500) 之后挂一个必抛 502 的全局过滤器（order 550），模拟后端挂掉
        a.addGlobalFilter(new com.zifang.z.gw.api.GatewayFilter() {
            @Override public String name() { return "AlwaysFail"; }
            @Override public int order() { return 550; }
            @Override public void filter(GatewayContext c, GatewayFilterChain chain) {
                throw new GatewayException.BadGatewayException("backend down");
            }
        });
        RouteDefinition r = route("r2", FilterDefinition.of("Hystrix",
                "errorThresholdPercentage=1,requestVolumeThreshold=1,sleepWindowMs=60000"));

        int opened503 = 0;
        for (int i = 0; i < 4; i++) {
            try {
                a.assemble(ctx("r2"), r).filter(ctx("r2"));
            } catch (GatewayException e) {
                if (e.getHttpStatus() == 503) {
                    opened503++;
                }
            }
        }
        assertTrue(opened503 >= 1,
                "requestVolumeThreshold=1 失败一次就应熔断，后续应短路 503；实测 " + opened503
                        + " —— 熔断器实例被每请求重建，状态丢了");
    }

    @Test
    @DisplayName("路由 filters 配置变化时重建实例（旧限流状态不残留）")
    void filterConfigChangeInvalidatesCachedInstance() {
        FilterAssembler a = assembler();
        RouteDefinition tight = route("r3", FilterDefinition.of("RequestRateLimiter",
                "replenishRate=1,burstCapacity=1"));
        RouteDefinition loose = route("r3", FilterDefinition.of("RequestRateLimiter",
                "replenishRate=1000,burstCapacity=1000"));

        // 先在 tight 配置下打满桶：第 2 次起应被限
        int limitedTight = 0;
        for (int i = 0; i < 3; i++) {
            try {
                a.assemble(ctx("r3"), tight).filter(ctx("r3"));
            } catch (GatewayException.RateLimitedException e) {
                limitedTight++;
            }
        }
        assertTrue(limitedTight >= 1, "tight 配置 3 次连打必被限，实测 " + limitedTight);

        // 放开配置后应重建新桶，立即能放行
        int scopedLimited = 0;
        for (int i = 0; i < 3; i++) {
            try {
                a.assemble(ctx("r3"), loose).filter(ctx("r3"));
            } catch (GatewayException.RateLimitedException e) {
                scopedLimited++;
            }
        }
        assertEquals(0, scopedLimited,
                "改成 burstCapacity=1000 后应重建限流器、3 次全部放行，实测被拒 " + scopedLimited
                        + " —— 缓存没有随配置变化失效");
    }

    @Test
    @DisplayName("不同路由缓存彼此独立，互不共享限流桶")
    void distinctRoutesHaveSeparateFilters() {
        FilterAssembler a = assembler();
        RouteDefinition r1 = route("r4", FilterDefinition.of("RequestRateLimiter",
                "replenishRate=1,burstCapacity=1"));
        RouteDefinition r2 = route("r5", FilterDefinition.of("RequestRateLimiter",
                "replenishRate=1,burstCapacity=1"));

        boolean r1Limited = false;
        for (int i = 0; i < 2; i++) {
            try {
                a.assemble(ctx("r4"), r1).filter(ctx("r4"));
            } catch (GatewayException.RateLimitedException e) {
                r1Limited = true;
            }
        }
        assertTrue(r1Limited, "r4 第 2 次应被限");

        int r2Limited = 0;
        try {
            a.assemble(ctx("r5"), r2).filter(ctx("r5"));
        } catch (GatewayException.RateLimitedException e) {
            r2Limited++;
        }
        assertEquals(0, r2Limited, "r5 不受 r4 桶耗尽影响");
    }
}
