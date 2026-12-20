package com.zifang.z.gw.starter.naming;

import com.zifang.z.config.client.naming.ZNamingService;
import com.zifang.z.config.client.naming.listener.ZNamingListener;
import com.zifang.z.config.common.model.ZNamingInstance;
import com.zifang.z.gw.api.ServiceInstance;
import com.zifang.z.gw.starter.ZGatewayProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZConfigNamingServiceDiscoveryTest {

    private static ZNamingInstance inst(String service, String ip, int port, boolean healthy, double weight) {
        ZNamingInstance n = new ZNamingInstance();
        n.setServiceName(service);
        n.setInstanceId(service + "@" + ip + ":" + port);
        n.setIp(ip);
        n.setPort(port);
        n.setHealthy(healthy);
        n.setEnabled(true);
        n.setWeight(weight);
        n.setClusterName("DEFAULT");
        n.setMetadata(Collections.singletonMap("zone", "a"));
        return n;
    }

    private static ZNamingService stub(Map<String, List<ZNamingInstance>> data) {
        return new ZNamingService() {
            @Override public void registerInstance(String s, String ip, int port) { }
            @Override public void registerInstance(String s, String ip, int port, String c) { }
            @Override public void deregisterInstance(String s, String ip, int port) { }
            @Override public void deregisterInstance(String s, String ip, int port, String c) { }
            @Override public List<ZNamingInstance> getAllInstances(String s) {
                return data.getOrDefault(s, Collections.emptyList());
            }
            @Override public List<ZNamingInstance> selectInstances(String s, boolean healthy) {
                return getAllInstances(s);
            }
            @Override public List<ZNamingInstance> selectInstances(String s, String c, boolean healthy) {
                return getAllInstances(s);
            }
            @Override public ZNamingInstance selectOneHealthyInstance(String s) {
                List<ZNamingInstance> all = getAllInstances(s);
                return all.isEmpty() ? null : all.get(0);
            }
            @Override public void addListener(String s, ZNamingListener l) { }
            @Override public void removeListener(String s, ZNamingListener l) { }
        };
    }

    @Test
    @DisplayName("z-config 实例映射为网关 ServiceInstance：健康/权重/元数据/地址")
    void mapsNamingInstanceToServiceInstance() {
        Map<String, List<ZNamingInstance>> data = new ConcurrentHashMap<>();
        data.put("order-svc", Collections.singletonList(inst("order-svc", "10.0.0.1", 8080, true, 2.5)));
        ZConfigNamingServiceDiscovery d = new ZConfigNamingServiceDiscovery(stub(data), 0);

        List<ServiceInstance> all = d.getInstances("order-svc");
        assertEquals(1, all.size());
        ServiceInstance si = all.get(0);
        assertEquals("10.0.0.1", si.getHost());
        assertEquals(8080, si.getPort());
        assertEquals("10.0.0.1:8080", si.address());
        assertEquals(250, si.getWeight());
        assertEquals("a", si.getMetadata().get("zone"));
        assertTrue(d.getHealthyInstances("order-svc").size() == 1);
        assertTrue(d.getInstances("missing").isEmpty());
    }

    @Test
    @DisplayName("不健康/禁用实例被标记 healthy=false 并在 getHealthyInstances 过滤掉")
    void unhealthyInstancesAreFiltered() {
        Map<String, List<ZNamingInstance>> data = new ConcurrentHashMap<>();
        List<ZNamingInstance> list = new ArrayList<>();
        list.add(inst("svc", "10.0.0.1", 8080, true, 1.0));
        list.add(inst("svc", "10.0.0.2", 8080, false, 1.0));
        data.put("svc", list);
        ZConfigNamingServiceDiscovery d = new ZConfigNamingServiceDiscovery(stub(data), 0);
        assertEquals(2, d.getInstances("svc").size());
        List<ServiceInstance> healthy = d.getHealthyInstances("svc");
        assertEquals(1, healthy.size());
        assertEquals("10.0.0.1", healthy.get(0).getHost());
    }

    @Test
    @DisplayName("refreshAll 发现变化时通知 ChangeListener，无变化不重复通知")
    void refreshNotifiesListenerOnChange() {
        Map<String, List<ZNamingInstance>> data = new ConcurrentHashMap<>();
        data.put("svc", Collections.singletonList(inst("svc", "10.0.0.1", 8080, true, 1.0)));
        ZConfigNamingServiceDiscovery d = new ZConfigNamingServiceDiscovery(stub(data), 0);
        List<String> events = new CopyOnWriteArrayList<>();
        d.addChangeListener((serviceId, instances) -> events.add(serviceId + ":" + instances.size()));
        d.getInstances("svc");
        d.refreshAll();
        assertTrue(events.isEmpty());

        data.put("svc", java.util.Arrays.asList(
                inst("svc", "10.0.0.1", 8080, true, 1.0),
                inst("svc", "10.0.0.2", 8080, true, 1.0)));
        d.refreshAll();
        assertEquals(Collections.singletonList("svc:2"), events);
        assertEquals(2, d.getInstances("svc").size());
        d.close();
    }

    @Test
    @DisplayName("查询失败时保留上次缓存，不把已有健康实例清空")
    void queryFailureKeepsPreviousCache() {
        Map<String, List<ZNamingInstance>> data = new ConcurrentHashMap<>();
        data.put("svc", Collections.singletonList(inst("svc", "10.0.0.1", 8080, true, 1.0)));
        ZNamingService base = stub(data);
        ZNamingService flaky = new ZNamingService() {
            @Override public void registerInstance(String s, String ip, int port) { }
            @Override public void registerInstance(String s, String ip, int port, String c) { }
            @Override public void deregisterInstance(String s, String ip, int port) { }
            @Override public void deregisterInstance(String s, String ip, int port, String c) { }
            @Override public List<ZNamingInstance> getAllInstances(String s) {
                throw new IllegalStateException("server down");
            }
            @Override public List<ZNamingInstance> selectInstances(String s, boolean healthy) { return Collections.emptyList(); }
            @Override public List<ZNamingInstance> selectInstances(String s, String c, boolean healthy) { return Collections.emptyList(); }
            @Override public ZNamingInstance selectOneHealthyInstance(String s) { return null; }
            @Override public void addListener(String s, ZNamingListener l) { }
            @Override public void removeListener(String s, ZNamingListener l) { }
        };
        ZConfigNamingServiceDiscovery d = new ZConfigNamingServiceDiscovery(base, 0);
        assertEquals(1, d.getInstances("svc").size());
        d.close();
        ZConfigNamingServiceDiscovery failing = new ZConfigNamingServiceDiscovery(flaky, 0);
        assertTrue(failing.getInstances("svc").isEmpty());
    }

    @Test
    @DisplayName("Naming 配置默认关闭、命名空间默认 public、刷新间隔默认 15000ms")
    void namingDefaults() {
        ZGatewayProperties.Naming naming = new ZGatewayProperties().getNaming();
        assertFalse(naming.isEnabled());
        assertEquals("public", naming.getNamespace());
        assertEquals(15000L, naming.getRefreshIntervalMs());
    }
}
