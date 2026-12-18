package com.zifang.z.gw.admin.controller;

import com.zifang.z.gw.api.RouteDefinition;
import com.zifang.z.gw.core.predicate.PredicateFactoryRegistry;
import com.zifang.z.gw.core.router.InMemoryRouteRepository;
import com.zifang.z.gw.core.server.GatewayServer;
import com.zifang.z.meta.api.annotation.BizApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关元数据 API — 提供 SPI 列表、过滤器列表、状态信息等"字典"。
 *
 * <p>前端管理面板用这些数据构建下拉选项 / 表单字段。
 */
@RestController
@RequestMapping("/gw/admin/meta")
public class MetaController {

    private final PredicateFactoryRegistry predicateRegistry;
    private final InMemoryRouteRepository routeRepository;
    private final GatewayServer server;

    @Autowired
    public MetaController(PredicateFactoryRegistry predicateRegistry,
                          InMemoryRouteRepository routeRepository,
                          GatewayServer server) {
        this.predicateRegistry = predicateRegistry;
        this.routeRepository = routeRepository;
        this.server = server;
    }

    @GetMapping("/predicates")
    @BizApi(summary = "predicates", description = "", tags = { "z-gw" })
    public List<Map<String, String>> predicates() {
        List<Map<String, String>> list = new ArrayList<>();
        predicateRegistry.all().forEach(p -> list.add(Collections.singletonMap("name", p.name())));
        return list;
    }

    @GetMapping("/status")
    @BizApi(summary = "status", description = "", tags = { "z-gw" })
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("started", server != null && server.isStarted());
        out.put("routes", routeRepository.size());
        return out;
    }

    @GetMapping("/routes")
    @BizApi(summary = "routes", description = "", tags = { "z-gw" })
    public List<RouteDefinition> routes() {
        return routeRepository.getRouteDefinitions();
    }
}



