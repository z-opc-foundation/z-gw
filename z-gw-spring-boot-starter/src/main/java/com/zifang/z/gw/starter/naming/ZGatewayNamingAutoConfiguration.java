package com.zifang.z.gw.starter.naming;

import com.zifang.z.config.client.naming.ZNamingService;
import com.zifang.z.gw.api.ServiceDiscovery;
import com.zifang.z.gw.starter.ZGatewayProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 可选的服务发现自动装配:classpath 存在 z-config-client 且 {@code zgw.naming.enabled=true} 时,
 * 把 {@link ZNamingService} 适配为 {@link ServiceDiscovery} 供 {@code lb://} 路由使用。
 */
@AutoConfiguration
@ConditionalOnClass(name = "com.zifang.z.config.client.naming.ZNamingService")
@ConditionalOnProperty(prefix = "zgw.naming", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ZGatewayProperties.class)
public class ZGatewayNamingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ZNamingService.class)
    public ZNamingService zGatewayNamingClientService(ZGatewayProperties props) {
        ZGatewayProperties.Naming naming = props.getNaming();
        return new com.zifang.z.config.client.naming.ZNamingServiceImpl(
                naming.getServerAddr(), naming.getNamespace(), naming.getInternalToken());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ServiceDiscovery.class)
    public ZConfigNamingServiceDiscovery zGatewayNamingServiceDiscovery(ZNamingService namingService,
                                                                        ZGatewayProperties props) {
        ZConfigNamingServiceDiscovery discovery =
                new ZConfigNamingServiceDiscovery(namingService, props.getNaming().getRefreshIntervalMs());
        discovery.start();
        return discovery;
    }
}
