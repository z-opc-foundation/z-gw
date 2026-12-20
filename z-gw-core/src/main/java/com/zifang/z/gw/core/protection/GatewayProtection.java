package com.zifang.z.gw.core.protection;

import com.zifang.z.gw.api.CircuitBreaker;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.RateLimiter;
import com.zifang.z.gw.core.circuitbreaker.SlidingWindowCircuitBreaker;
import com.zifang.z.gw.core.config.ProtectionConfig;
import com.zifang.z.gw.core.ratelimit.FixedWindowRateLimiter;
import com.zifang.z.gw.core.ratelimit.SlidingWindowRateLimiter;
import com.zifang.z.gw.core.ratelimit.TokenBucketRateLimiter;

/**
 * 网关级统一防护状态 — 持有跨请求复用的限流器与熔断器实例。
 *
 * <p>这两个 SPI 都是有状态对象（令牌桶、滑动窗口熔断状态），必须由 {@link ProtectionGlobalFilter}
 * 在过滤器链中复用同一实例，不能每请求重建。</p>
 */
public class GatewayProtection {

    private final RateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final String keyResolver;

    private GatewayProtection(RateLimiter rateLimiter, CircuitBreaker circuitBreaker, String keyResolver) {
        this.rateLimiter = rateLimiter;
        this.circuitBreaker = circuitBreaker;
        this.keyResolver = keyResolver == null ? "route" : keyResolver;
    }

    public static GatewayProtection from(ProtectionConfig cfg) {
        RateLimiter limiter = null;
        if (cfg.isRateLimitEnabled()) {
            String algorithm = cfg.getAlgorithm() == null ? "tokenBucket" : cfg.getAlgorithm().toLowerCase();
            int rate = Math.max(1, cfg.getReplenishRate());
            int capacity = Math.max(1, cfg.getBurstCapacity());
            switch (algorithm) {
                case "slidingwindow":
                    limiter = new SlidingWindowRateLimiter(rate);
                    break;
                case "fixedwindow":
                    limiter = new FixedWindowRateLimiter(rate);
                    break;
                case "tokenbucket":
                default:
                    limiter = new TokenBucketRateLimiter(capacity, rate);
                    break;
            }
        }
        CircuitBreaker breaker = null;
        if (cfg.isCircuitBreakerEnabled()) {
            breaker = new SlidingWindowCircuitBreaker("gateway-global",
                    cfg.getErrorThresholdPercentage(), cfg.getRequestVolumeThreshold(), cfg.getSleepWindowMs(),
                    cfg.getWindowSize(), cfg.getWindowDurationMs());
        }
        return new GatewayProtection(limiter, breaker, cfg.getKeyResolver());
    }

    public RateLimiter getRateLimiter() { return rateLimiter; }

    public CircuitBreaker getCircuitBreaker() { return circuitBreaker; }

    public String resolveRateLimitKey(GatewayContext ctx) {
        String routeId = ctx.getMatchedRoute() != null ? ctx.getMatchedRoute().getId() : "_default";
        String resolver = keyResolver;
        if (resolver == null || resolver.equalsIgnoreCase("route")) {
            return routeId;
        }
        if (resolver.equalsIgnoreCase("ip")) {
            return ctx.getClientIp() == null ? "unknown" : ctx.getClientIp();
        }
        if (resolver.startsWith("header:")) {
            String h = resolver.substring("header:".length());
            String v = (String) ctx.getAttribute("req.header." + h.toLowerCase());
            return v == null ? "anonymous" : routeId + ":" + v;
        }
        return resolver;
    }

    /** 熔断按路由分组：每条路由独立窗口，互不连坐 */
    public String resolveCircuitKey(GatewayContext ctx) {
        return ctx.getMatchedRoute() != null ? ctx.getMatchedRoute().getId() : "_default";
    }
}
