package com.zifang.z.gw.core.filter;

import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.api.ServiceDiscovery;
import com.zifang.z.gw.api.ServiceInstance;
import com.zifang.z.gw.core.filter.proxy.NettyProxyFilter;
import com.zifang.z.gw.core.router.FilterAssembler;
import com.zifang.z.gw.core.service.LbUriResolver;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ServiceDiscoveryWiringTest {

    @Test
    void injectedServiceDiscoveryIsUsedByLbResolver() throws Exception {
        ServiceInstance instance = ServiceInstance.builder()
                .serviceId("order-svc")
                .instanceId("order-svc@10.0.0.1:8080")
                .host("10.0.0.1")
                .port(8080)
                .healthy(true)
                .build();
        ServiceDiscovery discovery = new ServiceDiscovery() {
            @Override
            public List<ServiceInstance> getInstances(String serviceId) {
                return "order-svc".equals(serviceId) ? Collections.singletonList(instance) : Collections.emptyList();
            }
        };

        FilterAssembler assembler = new FilterAssembler();
        new FilterChainBootstrap(assembler, new GatewayFilterFactoryRegistry(),
                new com.zifang.z.gw.core.config.ServerConfig(), null, null, discovery).installDefaults();

        NettyProxyFilter proxy = null;
        for (GatewayFilter f : assembler.getGlobalFilters()) {
            if (f instanceof NettyProxyFilter) {
                proxy = (NettyProxyFilter) f;
            }
        }
        assertNotNull(proxy);
        Field resolverField = NettyProxyFilter.class.getDeclaredField("uriResolver");
        resolverField.setAccessible(true);
        LbUriResolver resolver = (LbUriResolver) resolverField.get(proxy);

        GatewayContext ctx = new GatewayContext();
        ctx.setPath("/orders/1");
        ctx.setMatchedRoute(RouteDefinition.builder().id("r").uri("lb://order-svc").build());
        LbUriResolver.Resolved resolved = resolver.resolve(ctx);
        assertEquals("10.0.0.1", resolved.instance.getHost());
        assertEquals(8080, resolved.instance.getPort());

        // 未注入时回退 StaticServiceDiscovery，lb:// 解析不到实例
        FilterChainBootstrap legacy = new FilterChainBootstrap(assembler, new GatewayFilterFactoryRegistry());
        @SuppressWarnings("unchecked")
        Field sdField = FilterChainBootstrap.class.getDeclaredField("serviceDiscovery");
        sdField.setAccessible(true);
        assertEquals(null, sdField.get(legacy));
    }
}
