package com.zifang.z.gw.core.protection;

import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.core.config.ProtectionConfig;
import com.zifang.z.gw.core.filter.FilterChainBootstrap;
import com.zifang.z.gw.core.filter.GatewayFilterFactoryRegistry;
import com.zifang.z.gw.core.router.FilterAssembler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关级统一限流+熔断（{@link ProtectionGlobalFilter}）：
 * 无需逐条路由配 filters，默认路由也受保护；按路由分组互不连坐；4xx 不算熔断失败。
 */
class GatewayProtectionTest {

    private static GatewayContext ctx(String routeId, String ip) {
        GatewayContext c = new GatewayContext();
        c.setRequestId("p-1");
        c.setMethod("GET");
        c.setPath("/api/x");
        c.setClientIp(ip);
        c.setMatchedRoute(RouteDefinition.builder().id(routeId).uri("http://localhost:8888").build());
        return c;
    }

    private static final GatewayFilterChain NOOP = c -> { };

    @Test
    @DisplayName("默认关闭：installDefaults 不注册 ProtectionGlobalFilter，5 个全局过滤器不变")
    void disabledByDefault() {
        FilterAssembler a = new FilterAssembler();
        new FilterChainBootstrap(a, new GatewayFilterFactoryRegistry()).installDefaults();
        List<com.zifang.z.gw.api.GatewayFilter> filters = a.getGlobalFilters();
        assertFalse(filters.stream().anyMatch(f -> ProtectionGlobalFilter.NAME.equals(f.name())),
                "默认关闭时不该注册 Protection");
        assertEquals(5, filters.size());
    }

    @Test
    @DisplayName("开启后 installDefaults 注册 Protection，order=-80 在 JwtAuth 之前")
    void enabledRegistersBeforeJwt() {
        ProtectionConfig pc = new ProtectionConfig();
        pc.setEnabled(true);
        com.zifang.z.gw.core.config.GatewayProperties.SecurityConfig sc =
                new com.zifang.z.gw.core.config.GatewayProperties.SecurityConfig();
        sc.setEnabled(false);

        FilterAssembler a = new FilterAssembler();
        new FilterChainBootstrap(a, new GatewayFilterFactoryRegistry(), null, sc, pc).installDefaults();
        com.zifang.z.gw.api.GatewayFilter p = a.getGlobalFilters().stream()
                .filter(f -> ProtectionGlobalFilter.NAME.equals(f.name())).findFirst().orElse(null);
        assertTrue(p != null, "enabled=true 必须注册 Protection");
        assertEquals(-80, p.order());
        assertEquals(6, a.getGlobalFilters().size());
    }

    @Test
    @DisplayName("限流：replenishRate=1,burstCapacity=2 连打 5 次，至少拒 3 次 429")
    void rateLimitUnified() {
        ProtectionConfig pc = new ProtectionConfig();
        pc.setEnabled(true);
        pc.setReplenishRate(1);
        pc.setBurstCapacity(2);
        ProtectionGlobalFilter f = new ProtectionGlobalFilter(pc);

        int limited = 0;
        for (int i = 0; i < 5; i++) {
            try {
                f.filter(ctx("opc-api", "10.0.0.1"), NOOP);
            } catch (GatewayException.RateLimitedException e) {
                limited++;
                assertTrue(e.getRetryAfterSeconds() >= 0);
            }
        }
        assertTrue(limited >= 3, "burstCapacity=2 应拒 ≥3 次，实测 " + limited);
    }

    @Test
    @DisplayName("限流按路由分组：opc-api 打满不影响 opc-doc 的桶")
    void rateLimitIsolatedPerRoute() {
        ProtectionConfig pc = new ProtectionConfig();
        pc.setEnabled(true);
        pc.setReplenishRate(1);
        pc.setBurstCapacity(1);
        pc.setCircuitBreakerEnabled(false);
        ProtectionGlobalFilter f = new ProtectionGlobalFilter(pc);

        f.filter(ctx("opc-api", "10.0.0.1"), NOOP);
        assertThrows(GatewayException.RateLimitedException.class,
                () -> f.filter(ctx("opc-api", "10.0.0.1"), NOOP));
        // 换一条路由：桶独立，不能连坐
        f.filter(ctx("opc-doc", "10.0.0.1"), NOOP);
    }

    @Test
    @DisplayName("熔断：阈值 1 次失败即开，后续短路 503；另一路由不受影响")
    void circuitBreakerTripsAndIsIsolated() {
        ProtectionConfig pc = new ProtectionConfig();
        pc.setEnabled(true);
        pc.setRateLimitEnabled(false);
        pc.setRequestVolumeThreshold(1);
        pc.setErrorThresholdPercentage(1);
        pc.setSleepWindowMs(60000);
        ProtectionGlobalFilter f = new ProtectionGlobalFilter(pc);

        GatewayFilterChain failing = c -> {
            throw new GatewayException.BadGatewayException("backend down");
        };
        // 第 1 次：记失败并熔断；之后短路 503
        assertThrows(GatewayException.BadGatewayException.class,
                () -> f.filter(ctx("opc-api", "10.0.0.1"), failing));
        GatewayException open = assertThrows(GatewayException.class,
                () -> f.filter(ctx("opc-api", "10.0.0.1"), failing));
        assertEquals(503, open.getHttpStatus());

        // opc-doc 独立窗口，仍可正常放行
        f.filter(ctx("opc-doc", "10.0.0.1"), NOOP);
    }

    @Test
    @DisplayName("4xx 异常不计入熔断失败（客户端错误不该把后端熔断掉）")
    void clientErrorsDoNotTripBreaker() {
        ProtectionConfig pc = new ProtectionConfig();
        pc.setEnabled(true);
        pc.setRateLimitEnabled(false);
        pc.setRequestVolumeThreshold(1);
        pc.setErrorThresholdPercentage(1);
        pc.setSleepWindowMs(60000);
        ProtectionGlobalFilter f = new ProtectionGlobalFilter(pc);

        GatewayFilterChain unauthorized = c -> {
            throw new GatewayException.UnauthorizedException("no token");
        };
        for (int i = 0; i < 5; i++) {
            assertThrows(GatewayException.UnauthorizedException.class,
                    () -> f.filter(ctx("opc-api", "10.0.0.1"), unauthorized));
        }
        // 若把 401 算作失败，第 2 次起就会变 503
        GatewayException ge = assertThrows(GatewayException.class,
                () -> f.filter(ctx("opc-api", "10.0.0.1"), unauthorized));
        assertEquals(401, ge.getHttpStatus());
    }
}
