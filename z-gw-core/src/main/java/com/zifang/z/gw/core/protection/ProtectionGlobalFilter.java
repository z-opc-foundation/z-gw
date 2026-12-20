package com.zifang.z.gw.core.protection;

import com.zifang.z.gw.api.CircuitBreaker;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.api.RateLimiter;
import com.zifang.z.gw.core.config.ProtectionConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 网关级统一限流+熔断全局过滤器（order=-80，JwtAuth 之前）。
 *
 * <p>对所有路由统一生效，弥补「路由级 RequestRateLimiter/Hystrix 必须每条路由手工配置、
 * 默认路由完全没有防护」的缺口。限流拒绝抛 429（带 Retry-After），熔断打开抛 503；
 * 只把 5xx / 非预期异常记为熔断失败，4xx（400/401/403/429）不计失败。</p>
 */
public class ProtectionGlobalFilter implements GatewayFilter {

    private static final Logger log = LoggerFactory.getLogger(ProtectionGlobalFilter.class);
    public static final String NAME = "Protection";

    private final GatewayProtection protection;

    public ProtectionGlobalFilter(ProtectionConfig config) {
        this(GatewayProtection.from(config));
    }

    public ProtectionGlobalFilter(GatewayProtection protection) {
        if (protection == null) {
            throw new IllegalArgumentException("protection must not be null");
        }
        this.protection = protection;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int order() {
        return -80;
    }

    @Override
    public void filter(GatewayContext ctx, GatewayFilterChain chain) {
        RateLimiter limiter = protection.getRateLimiter();
        if (limiter != null) {
            String key = protection.resolveRateLimitKey(ctx);
            RateLimiter.Result result = limiter.tryAcquire(key);
            if (!result.isAllowed()) {
                throw new GatewayException.RateLimitedException(
                        "Rate limit exceeded for " + key, result.getRetryAfterSeconds());
            }
        }

        CircuitBreaker breaker = protection.getCircuitBreaker();
        if (breaker == null) {
            chain.filter(ctx);
            return;
        }
        String key = protection.resolveCircuitKey(ctx);
        if (!breaker.allowRequest(key)) {
            throw new GatewayException(503, "SERVICE_UNAVAILABLE", "Circuit breaker open: " + key);
        }
        long start = System.nanoTime();
        try {
            chain.filter(ctx);
            breaker.recordSuccess(key, elapsedMs(start));
        } catch (GatewayException ge) {
            long duration = elapsedMs(start);
            if (ge.getHttpStatus() >= 500) {
                breaker.recordFailure(key, duration, ge);
            } else {
                breaker.recordSuccess(key, duration);
            }
            throw ge;
        } catch (RuntimeException e) {
            breaker.recordFailure(key, elapsedMs(start), e);
            throw e;
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
