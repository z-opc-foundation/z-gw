package com.zifang.z.gw.core.router;

import com.zifang.z.gw.api.FilterDefinition;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.core.filter.DefaultGatewayFilterChain;
import com.zifang.z.gw.core.filter.GatewayFilterFactoryRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 过滤器组装器 — 把全局过滤器 + 路由级过滤器合并,按 order 排序,构造本次请求的 filter chain。
 *
 * <p>设计参考 SCG 的 {@code FilteringWebHandler}:
 * <ul>
 *   <li>全局过滤器通过 {@link #addGlobalFilter} 注册</li>
 *   <li>路由级过滤器从 {@link FilterDefinition} 通过工厂生成</li>
 *   <li>合并后按 order 升序排</li>
 * </ul>
 *
 * <p><b>路由级过滤器按路由缓存</b>：{@code RequestRateLimiter} 的限流桶、
 * {@code Hystrix} 的熔断窗口都是有状态对象，若每个请求都调 {@code factory.apply} 重建，
 * 桶每次都是满的、熔断器永远 CLOSED —— 限流与熔断实际都不会生效。
 * 因此按路由 id 缓存已构建的过滤器实例；路由的 filters 配置变化（指纹比对）时重建，
 * 其余请求复用同一批实例，状态才能跨请求保留。
 */
public class FilterAssembler {

    private static final Logger log = LoggerFactory.getLogger(FilterAssembler.class);

    private final List<GatewayFilter> globalFilters = new CopyOnWriteArrayList<>();
    private final GatewayFilterFactoryRegistry factoryRegistry;
    /** routeId → 该路由最近一次构建的过滤器实例 + 配置指纹 */
    private final ConcurrentHashMap<String, RouteFilterCache> routeFilterCache = new ConcurrentHashMap<>();

    public FilterAssembler() {
        this(GatewayFilterFactoryRegistry.getInstance());
    }

    public FilterAssembler(GatewayFilterFactoryRegistry factoryRegistry) {
        this.factoryRegistry = factoryRegistry;
    }

    public FilterAssembler addGlobalFilter(GatewayFilter filter) {
        if (filter != null) {
            globalFilters.add(filter);
            // 重排序
            globalFilters.sort(Comparator.comparingInt(GatewayFilter::order));
        }
        return this;
    }

    /**
     * 组装针对本次请求的过滤器链(全局 + 路由级)。
     */
    public GatewayFilterChain assemble(GatewayContext ctx, RouteDefinition route) {
        List<GatewayFilter> all = new ArrayList<>(globalFilters.size() + 8);
        all.addAll(globalFilters);

        // 路由级过滤器（同路由同配置复用实例，保留限流/熔断等有状态过滤器的状态）
        if (route != null && route.getFilters() != null && !route.getFilters().isEmpty()) {
            all.addAll(routeFiltersFor(route));
        }
        // 按 order 排序
        all.sort(Comparator.comparingInt(GatewayFilter::order));
        if (log.isTraceEnabled()) {
            log.trace("Assembled {} filters for route {}", all.size(), route == null ? "(none)" : route.getId());
        }
        return new DefaultGatewayFilterChain(Collections.unmodifiableList(all));
    }

    private List<GatewayFilter> routeFiltersFor(RouteDefinition route) {
        String routeId = route.getId();
        String fingerprint = fingerprint(route.getFilters());
        RouteFilterCache cache = routeFilterCache.compute(routeId, (id, existing) -> {
            if (existing != null && existing.fingerprint.equals(fingerprint)) {
                return existing;
            }
            List<GatewayFilter> built = new ArrayList<>(route.getFilters().size());
            for (FilterDefinition fd : route.getFilters()) {
                GatewayFilter filter = buildFilter(fd);
                if (filter != null) {
                    built.add(filter);
                }
            }
            return new RouteFilterCache(fingerprint, Collections.unmodifiableList(built));
        });
        return cache.filters;
    }

    /** 路由 filters 配置指纹：名字 + 参数按序遍历拼出；任何配置变化都会触发重建 */
    private static String fingerprint(List<FilterDefinition> filters) {
        StringBuilder sb = new StringBuilder();
        for (FilterDefinition fd : filters) {
            sb.append(fd.getName()).append('{');
            for (Map.Entry<String, String> e : fd.getArgs().entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
            }
            sb.append("}|");
        }
        return sb.toString();
    }

    private GatewayFilter buildFilter(FilterDefinition fd) {
        try {
            GatewayFilterFactoryRegistry reg = factoryRegistry;
            // 如果工厂表里没有,尝试按需加载该工厂类
            if (!reg.contains(fd.getName())) {
                tryLoadFactory(fd.getName());
            }
            com.zifang.z.gw.api.GatewayFilterFactory factory = reg.get(fd.getName());
            if (factory == null) {
                log.warn("Unknown filter factory: {}, skip", fd.getName());
                return null;
            }
            return factory.apply(fd.getArgs());
        } catch (Exception e) {
            log.error("Build filter {} failed", fd.getName(), e);
            return null;
        }
    }

    /**
     * 反射加载自定义过滤器工厂 — yml 可写 {@code class=...} 形式动态加载。
     */
    private void tryLoadFactory(String name) {
        // 简化:仅支持已注册的 name;如需 SPI 扩展自行实现
    }

    public List<GatewayFilter> getGlobalFilters() {
        return Collections.unmodifiableList(globalFilters);
    }

    private static final class RouteFilterCache {
        final String fingerprint;
        final List<GatewayFilter> filters;

        RouteFilterCache(String fingerprint, List<GatewayFilter> filters) {
            this.fingerprint = fingerprint;
            this.filters = filters;
        }
    }
}
