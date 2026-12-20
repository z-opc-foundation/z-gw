package com.zifang.z.gw.starter.naming;

import com.zifang.z.config.client.naming.ZNamingService;
import com.zifang.z.config.common.model.ZNamingInstance;
import com.zifang.z.gw.api.ServiceDiscovery;
import com.zifang.z.gw.api.ServiceInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 z-config 命名服务({@link ZNamingService})的 {@link ServiceDiscovery} 适配器。
 *
 * <p>按 serviceId 惰性拉取实例并缓存,后台守护线程按固定间隔刷新;
 * 刷新结果变化时通知通过 {@link #addChangeListener(ChangeListener)} 注册的监听器。
 * 不依赖 z-config 的长轮询监听端口,仅走 {@code getAllInstances} HTTP 查询。</p>
 */
public class ZConfigNamingServiceDiscovery implements ServiceDiscovery, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ZConfigNamingServiceDiscovery.class);

    private final ZNamingService namingService;
    private final long refreshIntervalMs;
    private final Map<String, List<ServiceInstance>> cache = new ConcurrentHashMap<>();
    private final List<ChangeListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public ZConfigNamingServiceDiscovery(ZNamingService namingService) {
        this(namingService, 15000L);
    }

    public ZConfigNamingServiceDiscovery(ZNamingService namingService, long refreshIntervalMs) {
        if (namingService == null) {
            throw new IllegalArgumentException("namingService 不能为空");
        }
        this.namingService = namingService;
        this.refreshIntervalMs = refreshIntervalMs;
    }

    public synchronized void start() {
        if (closed.get() || refreshIntervalMs <= 0 || scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "zgw-naming-refresh");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::refreshAll,
                refreshIntervalMs, refreshIntervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public List<ServiceInstance> getInstances(String serviceId) {
        if (serviceId == null) {
            return Collections.emptyList();
        }
        List<ServiceInstance> cached = cache.get(serviceId);
        if (cached != null) {
            return cached;
        }
        List<ServiceInstance> fetched = fetch(serviceId);
        cache.put(serviceId, fetched);
        return fetched;
    }

    /** 刷新所有已订阅的 serviceId;发现变化时通知监听器。包可见供测试直接触发。 */
    public void refreshAll() {
        for (String serviceId : new ArrayList<>(cache.keySet())) {
            List<ServiceInstance> fresh = fetch(serviceId);
            List<ServiceInstance> old = cache.put(serviceId, fresh);
            if (!sameInstances(old, fresh)) {
                notifyListeners(serviceId, fresh);
            }
        }
    }

    @Override
    public void addChangeListener(ChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    private void notifyListeners(String serviceId, List<ServiceInstance> instances) {
        for (ChangeListener l : listeners) {
            try {
                l.onChange(serviceId, instances);
            } catch (RuntimeException e) {
                log.warn("naming discovery listener failed for {}: {}", serviceId, e.getMessage());
            }
        }
    }

    private List<ServiceInstance> fetch(String serviceId) {
        List<ZNamingInstance> raw;
        try {
            raw = namingService.getAllInstances(serviceId);
        } catch (RuntimeException e) {
            log.warn("z-config naming query failed for {}: {}", serviceId, e.getMessage());
            List<ServiceInstance> previous = cache.get(serviceId);
            return previous == null ? Collections.emptyList() : previous;
        }
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<ServiceInstance> out = new ArrayList<>(raw.size());
        for (ZNamingInstance ni : raw) {
            ServiceInstance si = convert(serviceId, ni);
            if (si != null) {
                out.add(si);
            }
        }
        return Collections.unmodifiableList(out);
    }

    static ServiceInstance convert(String serviceId, ZNamingInstance ni) {
        if (ni == null || ni.getIp() == null || ni.getIp().isEmpty() || ni.getPort() == null) {
            return null;
        }
        boolean healthy = !Boolean.FALSE.equals(ni.getHealthy()) && !Boolean.FALSE.equals(ni.getEnabled());
        int weight = 100;
        if (ni.getWeight() != null && ni.getWeight() > 0) {
            weight = Math.max(1, (int) Math.round(ni.getWeight() * 100));
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        if (ni.getMetadata() != null) {
            metadata.putAll(ni.getMetadata());
        }
        if (ni.getClusterName() != null) metadata.put("clusterName", ni.getClusterName());
        if (ni.getGroup() != null) metadata.put("group", ni.getGroup());
        if (ni.getNamespace() != null) metadata.put("namespace", ni.getNamespace());
        String instanceId = ni.getInstanceId() != null && !ni.getInstanceId().isEmpty()
                ? ni.getInstanceId()
                : ni.getIp() + ":" + ni.getPort();
        return ServiceInstance.builder()
                .serviceId(serviceId)
                .instanceId(instanceId)
                .host(ni.getIp())
                .port(ni.getPort())
                .healthy(healthy)
                .weight(weight)
                .metadata(metadata)
                .build();
    }

    private static boolean sameInstances(List<ServiceInstance> a, List<ServiceInstance> b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            ServiceInstance x = a.get(i);
            ServiceInstance y = b.get(i);
            if (!x.getHost().equals(y.getHost()) || x.getPort() != y.getPort()
                    || x.isHealthy() != y.isHealthy()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            ScheduledExecutorService s = scheduler;
            scheduler = null;
            if (s != null) {
                s.shutdownNow();
            }
        }
    }
}
