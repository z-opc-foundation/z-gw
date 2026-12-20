# z-gw

> 自研高性能 API 网关 —— Netty 4 手写运行时（HTTP/1.1 · **非响应式栈**），融合 Spring Cloud Gateway 的
> Route + Predicate + Filter 模型、ShenYu 式 SPI 扩展与 APISIX 式路由匹配，一行依赖即可嵌入 Spring Boot 应用。

一人公司基座的流量入口：把"路由匹配 → 谓词判定 → 过滤器链（限流/熔断/重试/CORS/改写）→ Netty 出站代理"
这条链路做成可嵌入、可 SPI 扩展、带管理 API 的网关内核，不依赖 Spring Cloud Gateway / WebFlux 运行时，
也不依赖任何外部注册中心才可启动。z-gw 在组织内保持**独立仓库、自研自维护**，不并入其他仓。

---

## 📋 基本信息

| 字段 | 值 |
|------|-----|
| **仓库** | `z-gw`（remote：`github.com/z-opc-foundation/z-gw`） |
| **Maven 坐标** | `io.github.yuku123:z-gw:1.0.8`（根 POM 直接钉 `<version>`，flatten-maven-plugin 1.5.0 `oss` 模式常开） |
| **当前版本** | `1.0.8`（2026-12-20 按 pom 现读订正；此前 README 写的 1.0.5/1.0.6/1.0.7 已过期） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.6`（`<relativePath/>` 留空，parent 在 repo1 不在磁盘） |
| **Maven Central** | 已发布（repo1 实测 HTTP 200）：`z-gw` / `z-gw-api` / `z-gw-core` / `z-gw-spring-boot-starter` / `z-gw-admin` 均到 `1.0.6`（repo1 maven-metadata 实测已发 1.0.1–1.0.6） |
| **默认端口** | `9090` — Netty 网关代理端口（`zgw.server.port`）；`8888` — Spring Web 管理端口（examples 的 `server.port`，承载 admin API / actuator / Knife4j） |
| **运行口径** | Java 17 · Spring Boot 3.3.13（servlet 栈；版本经 `z-boot-parent:1.2.6` 地板下发，2026-10-30 火车） |
| **reactor 模块** | 4 个：`z-gw-api`、`z-gw-core`、`z-gw-spring-boot-starter`、`z-gw-admin`（`z-gw-examples` 已临时移出 `<modules>`，非发布目标） |
| **最近更新** | 2026-09-30 |

近期真实改造（`git log` 实测，README 上次落笔后已 16 个提交）：parent 从悬空的 `com.zifang:z-opc:1.0.0-SNAPSHOT`
统一换到 `z-boot-parent:1.2.6`（见上表「父项目」行）；netty 收敛为地板单一口径 4.1.138.Final（消除同 reactor 双版本）；
`flatten` 从 `central` profile 提到根 build 常开（修掉"本地 install 出的 pom 仍带悬空 parent"）；
Java 8 兼容修复（admin 的 4 处 `Map.of`、`YamlRouteLoader.readAllBytes`）。

---

## 🎯 能力清单（逐条对应代码）

路由与匹配（`z-gw-core`）：

| 能力 | 实现 | 说明 |
|------|------|------|
| 路由仓库 + 热更新 | `InMemoryRouteRepository` + `RouteMatcher` | admin API 增删改后监听器自动 refresh；`POST /gw/admin/routes/reload` 整体重载 |
| URI scheme | `LbUriResolver` | 支持 `http://host:port` 直连、`lb://service` 经 SPI 解析、`forward://` 预留。**`https://` 显式拒绝**（出站客户端无 TLS，此前是静默降级成明文，见下方「已知限制」） |
| 谓词 | `PredicateFactoryRegistry` | 内置 7 个：Path / Method / Header / Host / Weight / Time / Gray，支持 Java `ServiceLoader` 扩展 |
| 灰度分流 | `WeightPredicateFactory` | Weight 分组按权重（examples 演示 90/10） |
| 负载均衡 | `Random` / `RoundRobin` / `Weighted` / `LeastConnections` / `IpHash` | `LoadBalancer` SPI，默认 RoundRobin |
| 路由加载 | `YamlRouteLoader` / `SimpleJsonRouteParser` | yml / JSON 双入口（无 Spring 场景可用） |

过滤器链（`FilterChainBootstrap.installDefaults`，**7 个**全局过滤器，顺序 Tracing → Metrics → Logging →
Protection → JwtAuth → Error → NettyProxy；其中 `ProtectionGlobalFilter` 仅在 `zgw.protection.enabled=true` 时注册（网关级统一限流+熔断），
`JwtAuthGlobalFilter` 仅在 `zgw.security.enabled=true` 时注册（HS256 鉴权）；
**CORS 不在链里**，它由 `GatewayHandler` 在链外处理，见下方「如实边界」）：

| 能力 | 实现 | 说明 |
|------|------|------|
| 限流 | `RateLimitFilterFactory`（`RequestRateLimiter`） | 算法实测三种：`tokenBucket` / `slidingWindow` / `fixedWindow`；`keyResolver: ip` 或 `header:<名称>` |
| 客户端 IP | `GatewayHandler.resolveClientIp` + `zgw.server.trustedProxyHops` | **默认 0 = 不采信任何请求头**，`clientIp` 只取 TCP 远端地址。设成 N（前面有 N 层自有代理）才从 `X-Forwarded-For` 右往左数第 N 段 |
| 熔断 | `HystrixFilterFactory` + `SlidingWindowCircuitBreaker` | errorThresholdPercentage / requestVolumeThreshold / sleepWindowMs 三参 |
| 网关级统一防护 | `ProtectionGlobalFilter`（`zgw.protection.*`，默认关闭） | 对所有路由统一限流（`tokenBucket`/`slidingWindow`/`fixedWindow`，按 route/ip/header 分组）+ 熔断（按路由分组、4xx 不计失败）；路由级限流/熔断实例按路由缓存，状态跨请求保留 |
| 重试 | `RetryFilterFactory` | retries + backoffMs |
| 改写 | `StripPrefix` / `PrefixPath` / `RewritePath` / `AddRequestHeader` / `AddResponseHeader` | 均为过滤器工厂 |
| CORS | `CorsPolicy`（由 `ServerConfig` 的 `cors-*` 五个字段派生）+ `GatewayHandler` 的预检直通 | **默认关闭**；开启后 `corsAllowedOrigins` 支持 `*` 或白名单，命中回显并带 `Vary: Origin` |
| 出站代理 | `NettyProxyFilter` + `BackendHttpClient` | 独立 EventLoop 出站，`connectTimeoutMs` / `readTimeoutMs` / `writeTimeoutMs` 三档，透传 `X-Request-Id` |
| 可观测 | `MetricsGlobalFilter`（Micrometer：`zgw.request.duration` 百分位直方图 + `zgw.request.total`）+ `TracingGlobalFilter`（requestId + 耗时）+ `LoggingGlobalFilter` / `ErrorHandlingGlobalFilter` | Prometheus 走 `micrometer-registry-prometheus` |
| Actuator 健康 | `ZGatewayHealthIndicator` | `/actuator/health/zGateway` 上报 Netty server started 状态 |
| 管理 API | `z-gw-admin` 三个 Controller | 路由 CRUD / reload / stats、指标 summary / routes、meta status / predicates |
| 管理面板 | `z-gw-admin-frontend/`（React 19 + antd 6 + Vite） | 独立 npm 工程，调 `/gw/admin/**` |
| 9090 直通健康检查 | `GatewayHandler.isHealthPath` | `/health`、`/healthz`、`/` 返回 `{"status":"UP"}` |

### 如实边界（原 README 宣传过、代码里实际没有的东西）

- **不是响应式/WebFlux 网关**：全仓 `*.java` 实测 `Mono`/`Flux` 出现 0 次；`reactor-netty:1.2.18`、
  `reactor-core:3.7.19` 只是根 POM `<dependencyManagement>` 预留槽位（无任何模块声明依赖），运行时是
  纯 Netty Channel 流水线（`GatewayServer` + `GatewayHandler`，Linux 可用时自动切 Epoll channel）。
- **JWT 鉴权已接入过滤链（此前为预留位，现已生效）**：`JwtAuthGlobalFilter`（order=0，Tracing 之后、
  Proxy 之前）在 `zgw.security.enabled=true` 时由 `installDefaults()` 注册，从 `Authorization: Bearer <token>`
  取 token，用 JDK 自带 `Mac(HmacSHA256)` 手写 HS256 校验：`alg` 严格等于 `HS256`（拒绝 `none`/`RS256`
  混淆）、`MessageDigest.isEqual` 常量时间比对签名、按 `jwtLeewaySeconds` 校验 `exp`/`nbf`；
  `publicPaths` 命中（支持 `/**`）免校验；校验失败短路写 **401**（响应体为固定文案，不含密钥/token/堆栈），
  成功把 claims 放进 `auth.claims` 供下游使用。`enabled=false` 时不注册该过滤器（显式关闭才放行），
  与 `GatewayProperties#validate()` 口径一致。
- **`jwtSecret` 刻意没有默认值（缺省即启动失败）**：本仓曾内置一个"请在生产环境修改"的硬编码占位串
  （47 字符，零随机性），它随 1.0.4 / 1.0.5 / 1.0.6 三个中央版本流出且**不可撤回** ⇒ 留着默认值等于
  一直邀请后来的人把它当"可用默认密钥"直接用。现在**没有**默认值：`zgw.security.enabled=true`
  而 `zgw.security.jwt-secret` 缺省/空白 ⇒ **启动期就失败**（`GatewayProperties#validate()`；
  starter 侧接在 properties 绑定完成后的 `afterPropertiesSet()` 上，无 Spring 侧接在
  `GatewayBootstrap` 构造期）。逃生口只有一个，且要**明说**：`zgw.security.enabled=false`。
  ⇒ 这条与上一条是两回事：上一条讲鉴权是否接链（现已接入），这一条讲密钥缺省值（仍不许有）。
- **WebSocket 代理未实现**：`ServerConfig.websocketEnabled` 字段存在但无人读取，Netty pipeline
  （HttpServerCodec + HttpObjectAggregator + ExpectContinue）里没有 WebSocket 协议处理器。
- **注册中心动态发现/推送未实现**：`ServiceDiscovery` 是 SPI，内置实现只有 `StaticServiceDiscovery`
  （代码/yml 注册静态实例表）；starter 提供可选的 z-config 命名服务适配（`zgw.naming.*`，需 classpath 有 z-config-client,默认关闭），
  无 z-config 时 `lb://` 路由需自备 `ServiceDiscovery` 实现才能解析；`zgw.discovery.*` 这类配置键在 `GatewayProperties` 中不存在（仓里没有 `ZGatewayProperties` 这个类）。
- **HTTP/2（`h2c://`）、IP/Header 黑白名单、HMAC 请求体签名**：代码中无实现（`BackendHttpClient`
  注释自述"HTTP/2 后续升级"）。
- **无仓内部署资产**：本仓没有 Dockerfile / docker-compose / k8s 清单 / Makefile / `deploy/` 目录，
  原 README 贴的 Dockerfile 与 k3s YAML 均非仓内文件。
- **CORS 不在过滤器链里处理**：CORS 全部由 `GatewayHandler` 在链外完成——预检在
  `channelRead0` 被 `writeCorsOptions` 直接拦下返回（进不了链），实际响应的 ACAO 由
  `writeJson` / `writeFullResponse` / `writeError` 各自带上。链里曾挂过一个
  `CorsGlobalFilter`，它是可证明的 no-op（只设了一个全仓零读取的 `cors.short.circuit`、
  不设任何响应头、也不短路），Javadoc 却写着「自动添加 CORS 响应头」，已删除。
  `GatewayHandlerCorsTest` 7 道用例覆盖 CORS 实际行为。
- **`zgw.server.cors-*` 五个配置项无人读取**：`ServerConfig` 里 `corsEnabled`（默认 `false`）
  等 5 个字段只有声明与 getter/setter，CORS 策略当前**写死为 `ACAO: *`**，不可配。

---

## 🏗️ 项目结构

```
z-gw/
├── pom.xml                        # 根聚合 POM：parent z-boot-parent:1.2.6，版本 1.0.8，central profile 发布
├── z-gw-api/                      # SPI 与模型（19 个类）：RouteDefinition / GatewayFilter(+Chain/Factory/Global)
│                                  #   / PredicateFactory / RateLimiter / CircuitBreaker / LoadBalancer
│                                  #   / ServiceDiscovery+ServiceInstance / GatewayContext；依赖 z-util-core、z-util-parser-json
├── z-gw-core/                     # Netty 4 手写内核（52 个类 + 34 个测试类）：
│   ├── server/                    #   GatewayServer（Nio/Epoll bootstrap）、GatewayHandler（FullHttpRequest 入口）
│   ├── router/                    #   RouteMatcher、InMemoryRouteRepository、FilterAssembler
│   ├── predicate/                 #   Path/Method/Header/Host/Weight/Time/Gray + 注册表
│   ├── filter/                    #   全局过滤器、8 个工厂、NettyProxyFilter
│   ├── ratelimit/                 #   TokenBucket / SlidingWindow / FixedWindow
│   ├── circuitbreaker/            #   SlidingWindowCircuitBreaker
│   ├── lb/                        #   5 种负载均衡
│   ├── http/                      #   BackendHttpClient（出站）
│   ├── service/                   #   LbUriResolver + discovery/StaticServiceDiscovery
│   ├── runtime/                   #   GatewayBootstrap（无 Spring 门面）、YamlRouteLoader、SimpleJsonRouteParser
│   └── config/                    #   GatewayProperties / ServerConfig
├── z-gw-spring-boot-starter/      # ZGatewayAutoConfiguration（绑定 zgw.*，ContextRefreshed 起 Netty、PreDestroy 关停）
│                                  #   + ZGatewayHealthIndicator；AutoConfiguration.imports 注册
├── z-gw-admin/                    # 管理 REST（/gw/admin/**）+ Knife4j openapi3；ZGatewayAdminAutoConfiguration 组件扫描
├── z-gw-admin-frontend/           # 管理面板（React 19 + antd 6 + Vite 6 + TS 5.7，npm 工程，非 Maven 模块）
├── z-gw-examples/                 # 演示启动器（当前 8888 web + 9090 网关双端口；已从 reactor `<modules>` 注释排除）
├── _doc/                          # 文档收口目录，见文末「文档目录」
├── LICENSE                        # MIT
└── README.md
```

5 个 Maven 子模块 POM 均**未**设 `maven.deploy.skip`，也都在根 DM 里钉 `${project.version}`
（防旧发布件把传递依赖拽回 1.0.4）。但根 POM 的 `central` profile 用
`central-publishing-maven-plugin` 的 `<excludeArtifacts>` **把 `z-gw-admin` 排除在发布清单外** ——
它不会随本仓发到 Central（此前 README 写「z-gw-admin 同样会发 Maven Central」是错的，与盘面 pom 不符）。

---

## 🔧 技术栈（pom 实测）

| 层级 | 技术 |
|------|------|
| 语言 / 运行时 | Java 17（compiler source/target 17；class major 61，2026-10-30 火车） |
| 框架 | Spring Boot 2.7.18（由父链 `z-boot-parent` 自带地板下发；servlet 栈，无 WebFlux） |
| 网络层 | `io.netty:netty-all` 4.1.138.Final（地板 netty-bom 下发；Epoll 可用即启用） |
| 指标 | Micrometer **1.9.17** + micrometer-registry-prometheus（2026-10-14 起收回地板，**根 DM 不再压**；`micrometer-core` 由 `z-gw-core` 声明，版本走父链地板） |
| 日志 | slf4j-api 2.0.9（根 DM 刻意抬过地板 1.7.36）+ log4j2 2.25.4（`log4j-slf4j2-impl` 由 core 字面承载） |
| YAML | snakeyaml 2.0（根 DM 压 CVE-2022-1471 口径） |
| 工具 | `z-util-core` / `z-util-parser-json`（版本走 `z-boot-parent` 的兄弟仓权威表） |
| 接口文档 | knife4j-openapi3-spring-boot-starter（admin） |
| 测试 | JUnit Jupiter 5.10.2 + Mockito 5.12.0；surefire 3.2.5（本仓 pluginManagement 保留旧尺） |
| 前端面板 | React 19 · antd 6 · Vite 6 · TypeScript 5.7（`z-gw-admin-frontend`，private npm 工程） |
| 构建/发布 | Maven；flatten-maven-plugin 1.5.0（oss 模式常开）；`-P central` 走 central-publishing-maven-plugin 0.8.0 |
| 预留槽位 | reactor-netty 1.2.18 / reactor-core 3.7.19 —— 仅根 DM 槽位，当前无代码使用 |

---

## 🚀 快速开始

### 编译安装（reactor 4 模块）

```bash
mvn clean install -DskipTests
```

构建需能解析 `io.github.yuku123:z-boot-parent:1.2.6`（repo1 或镜像）；第三方版本一律走父链，
模块 POM 不应再有字面版本钉（`log4j-slf4j2-impl` 例外，见根 POM 注释）。

### 跑通演示（examples，含 admin API）

```bash
cd z-gw-examples && mvn spring-boot:run
```

`z-gw-examples` 不在根 reactor 里，需先完成上一步 install。起两个端口：
`http://localhost:8888`（Spring Web：`/gw/admin/**`、`/actuator/**`、`/doc.html`）与
`http://localhost:9090`（Netty 网关：`/health`、`/demo/**` 静态转发演示）。
完整配置见 [`z-gw-examples/src/main/resources/application.yml`](z-gw-examples/src/main/resources/application.yml)。

### 嵌入自己的 Spring Boot 应用

```xml
<dependency>
    <groupId>io.github.yuku123</groupId>
    <artifactId>z-gw-spring-boot-starter</artifactId>
    <version>1.0.8</version>
</dependency>
```

```yaml
zgw:
  enabled: true
  server:
    port: 9090
  routes:
    - id: user-service
      uri: http://backend-host:8080   # lb:// 需自备 ServiceDiscovery SPI 实现
      predicates:
        - name: Path
          args:
            _genkey_0: /api/users/**
```

谓词/过滤器参数为 `name + args` 原生 map 形态（`_genkey_0` 即 Spring Binder 对无键列表项的约定），
与 Spring Cloud Gateway 的字符串 SpEL 简写**不通用**。`zgw.security.jwt-secret` 等敏感项必须经
环境变量/配置中心注入，禁止把真实值提交进 yml —— examples 那份
`z-gw-examples/src/main/resources/application.yml` 已按 001_凭证管理规范 改成
`jwtSecret: ${JWT_SECRET}`（**刻意不带兜底默认值**），起示例应用时必须用 `JWT_SECRET` 注入真值。

⚠ **`zgw.security.jwt-secret` 没有默认值，缺省即启动失败**：本仓曾内置一个"请在生产环境修改"的
硬编码占位串（47 字符，零随机性），它随 1.0.4 / 1.0.5 / 1.0.6 三个中央版本流出且**不可撤回** ⇒
留着默认值等于一直邀请后来的人把它当"可用默认密钥"直接用（风险比"没有密钥"还高 ——
没人会想到要改它）。现在只有两种合法状态：**显式注入真值**，或**显式
`zgw.security.enabled=false`**（明说"我不用 JWT"，与"忘了配"不是一回事）；
两种都不是 ⇒ 启动期就炸（`GatewayProperties#validate()`；starter 侧在 properties 绑定完成后的
`ZGatewayProperties#afterPropertiesSet()` 触发，无 Spring 场景在 `GatewayBootstrap` 构造期触发）。
⇒ **给示例或自己的应用接入时，先注入 `JWT_SECRET`，否则起不来 —— 这是设计，不是 bug。**

---

## 🔌 API 一览

网关端口 `9090`（Netty）：`/health`、`/healthz`、`/` 直通 200；其余路径按路由表匹配，未命中返回 JSON 404。

管理端口（examples 为 `8888`，由 `z-gw-admin` Controller 提供）：

| 路径 | 说明 |
|------|------|
| `GET/POST /gw/admin/routes` | 列出 / 创建路由 |
| `GET/PUT/DELETE /gw/admin/routes/{id}` | 单条路由查询 / 更新 / 删除 |
| `POST /gw/admin/routes/reload` | 整体重载路由表 |
| `GET /gw/admin/routes/stats` | 路由统计 |
| `GET /gw/admin/metrics/summary` | 聚合请求数 + 平均 RT（读 Micrometer registry） |
| `GET /gw/admin/metrics/routes` | 按路由维度汇总 |
| `GET /gw/admin/meta/status` | 网关运行时状态 |
| `GET /gw/admin/meta/predicates` | 内置谓词工厂列表 |
| `GET /gw/admin/meta/routes` | 全量路由（同 routes 列表） |
| `/actuator/health/zGateway`、`/actuator/prometheus` | 健康与指标（examples 暴露 health,info,metrics,prometheus） |
| `/doc.html` | Knife4j 接口文档 |

---

## ⚠️ 已知限制与行为变更

这一节记的是**代码当前真实做不到的事**，以及与旧版本不同的行为。

### 1. `https://` 上游：显式拒绝，不再静默降级（行为变更）

`BackendHttpClient` 的 pipeline 里**没有 `SslHandler`**，出站只支持明文 HTTP。
在此之前，配了 `https://` 的路由会**静默降级成明文**——`LbUriResolver` 走静态分支时
默认端口取 80，出站仍用 `HttpClientCodec`。结果是"以为配了 https 就安全了"，
实际把 `Authorization` / `Cookie` 明文发到网络上。

现在改为**启动即报错**（`IllegalStateException`），错误消息说明原因与两条出路：

- 改用 `http://` 上游；
- 或先为出站客户端补 TLS 支持。

**升级影响**：配了 `https://` 上游的部署在升级后会启动失败。这是有意为之——
继续静默降级等于继续泄露凭证。升级前请先全量检查路由配置里的 `uri:`。

### 2. 入站读超时固定 60 秒，不跟随任何配置

`GatewayServer` 的 `ReadTimeoutHandler(60, SECONDS)` 是硬编码的，**不读 `ServerConfig`
任何配置项**。它与出站 `readTimeoutMs` 是两个互不相干的上限：后者管"网关等后端"，
前者管"客户端多久不吐数据算断连"。要调入站超时目前只能改代码。

其余"配置项存在但无人读取"的情况（`websocketEnabled`、注册中心发现等）
见上文 [如实边界](#如实边界原-readme-宣传过代码里实际没有的东西)；JWT 鉴权已不再是其中之一 ——
`zgw.security.*` 现由 `JwtAuthGlobalFilter` 在运行时读取并生效。

### 3. 最少连接：在飞计数改由代理过滤器维护（行为变更）

`LeastConnectionsLoadBalancer` 此前**恒定返回实例列表的第一个**：`ServiceInstance` 上的
`activeConnections` 只有 getter/setter，全仓没有任何生产代码调用过
`incrementActiveConnections()`，所有实例计数恒为 0，而 `select` 里的 `conns < min`
在第一个实例就命中、后续全被 `0 < 0` 挡掉。

现在 `NettyProxyFilter` 在选实例后 `increment`、在转发结束的 `finally` 里 `decrement`
（正常写回 / 后端失败 / 超时 / 线程中断四条出口都归还）。

**升级影响**：配了 `leastConnections` 的服务流量分布会变——从"全打第一个实例"变成
真正按在飞连接数分配。若此前靠这个"只打一个实例"的行为做了容量假设，需要重新评估。

### 4. 加权轮询：实例数变化不再抛异常（行为变更）

`WeightedLoadBalancer` 的 SWRR 状态 `currents` 数组在**首次调用**时按当时的实例数定长。
服务发现新增实例（扩容、滚动发布）后数组越界，`ArrayIndexOutOfBoundsException` 从 `select`
抛出、被 `NettyProxyFilter` 包成 `BadGatewayException`——**一次扩容会把整条 `lb://` 路由
打成 502，直到网关重启才恢复**。

现在每次选择前按当前实例数扩容（缩容方向保留旧值，SWRR 的 `currents` 本身有界，会自行拉回）。

### 5. 灰度权重此前从未生效：金丝雀拿不到任何流量（行为变更）

yml 简写 `Weight=user_group,90` 经 `PredicateDefinition.of(name, singleArg)` 收成
`{"_genkey_0": "user_group,90"}` —— key 是定长占位符，两个值都在 value 里。
`WeightPredicateFactory` 却把 key 当 group、拿整串 value 做 `parseInt`：

- group 恒为 `_genkey_0`，所有灰度组塌成一组；
- weight 遇 `NumberFormatException` 被吞成 0 → `selectByWeight` 的 `total <= 0`
  → 恒取组内第一条 → **金丝雀 0%**。

`YamlRouteLoader.defaultRoutes()` 自带的演示灰度（v1 90 / canary 10）就是这样一条
拿不到流量的路由。现在两种写法都解析：简写取 value 逗号左右两边，map 写法照旧
（key 即 group）。`HeaderPredicateFactory` 同病，`Header=X-Trace-Id,.+` 会去查
`req.header._genkey_0` 从而永不命中，一并修好——同仓的
`AddRequestHeaderFilterFactory` / `AddResponseHeaderFilterFactory` 早就按
`_genkey_0` 约定解析了，这次是让谓词侧与过滤器侧对齐。

同时收紧了权重选择的取值范围：配置不约束同组路由的其余谓词相同，而
`groupedByWeight` 收的是「所有带 Weight 谓词的路由」。若整组拿去加权，组里有一条
`Path=/b/**` 时，`/a` 的请求会按权重比例被送到 `/b` 去。现在只让真正匹配本请求的
组成员参与分配。

**升级影响**：配了灰度的部署在升级后会真的开始分流。升级前请确认同组路由的
非 Weight 谓词一致（否则原先"看起来是 100%/0%"的隐性配置会突然真的按比例走）。

### 6. `AddResponseHeader` 此前是一条断链（行为变更）

`AddResponseHeader` 过滤器把头写进 ctx 的 `resp.headers` attribute，而**全仓没有
任何一处读它**。过滤器自己的 Javadoc 写着「由 `GatewayHandler.writeFullResponse`
时合并」，但那个方法三个参数里压根没有 ctx，拿不到这个 attribute。

工厂解析是对的（它按 `_genkey_0` 拆出了 `X-Gateway` 和 `z-gw-demo`），过滤器也
真的在 `DefaultGatewayFilterChain` 里跑了（order=800，先于 order=999 的代理过滤器），
只是结果被丢在半路。后果：`YamlRouteLoader.defaultRoutes()` 的演示路由明写
`AddResponseHeader=X-Gateway, z-gw-demo`，实际响应里从来没有这个头。
对称方向的 `AddRequestHeader` 是通的（`BackendHttpClient` 用 `target.set(...)`
合并 `req.headers`），只有响应方向断了。

现在 `writeFullResponse` 增加了带 `extraHeaders` 的重载，`NettyProxyFilter` 把
`ctx` 里的 `resp.headers` 传进去；三参重载保留并委托给它，既有调用方不受影响。

**优先级**：显式过滤器 > 后端（与请求方向 `target.set(...)` 一致）。因此
`AddResponseHeader=Access-Control-Allow-Origin, https://app.example.com` 现在能
把网关给的 `*` 兜底换成具体来源——兜底那段 `contains` 判断是为了尊重后端自己
显式给出的 CORS 策略，不该把网关自己的路由级配置也挡在外面。

**升级影响**：此前配了 `AddResponseHeader` 却没看到头的部署，升级后这些头会真的
出现在响应上。若某个头与后端同名，会以网关配置的值为准。

### 7. 限流 / 熔断 / 重试的 yml 简写参数此前一律无效（行为变更）

`RequestRateLimiter` / `Hystrix` / `Retry` 三个工厂按**语义 key** 取参数
（`args.get("replenishRate")` 等），而 yml 简写
`RequestRateLimiter=replenishRate=10,burstCapacity=20` 经
`FilterDefinition.of(name, singleArg)` 收成 `{"_genkey_0": "replenishRate=10,burstCapacity=20"}`
—— key 是定长占位符，配置项名和值都挤在 value 里。于是**每个参数都取不到、
静默落回默认值**，日志里没有任何异常：

| 配置 | 实际生效 |
|------|----------|
| `replenishRate=1,burstCapacity=2` | `10 / 20`（宽 5~10 倍） |
| `Hystrix=requestVolumeThreshold=1,errorThresholdPercentage=1` | `20 / 50` |
| `Retry=retries=5` | `3` |

限流那条最要命：把限流配紧以保护后端，实际生效的却是宽 5~10 倍的默认值。
三个工厂现在都先经 `ShorthandArgs.normalize` 把简写按 `k=v,k=v` 拆开再取值，
map 写法不变。

**升级影响**：配了限流/熔断/重试简写的部署在升级后参数会真的生效。
升级前请确认那些数字是你想要的——尤其是限流，升级后流量会被真正拦住。

### 10. `cors-*` 五个字段此前全是死参数，且"默认关闭跨域"从未生效（行为变更）

`ServerConfig` 上 `corsEnabled` / `corsAllowedOrigins` / `corsAllowedMethods` /
`corsAllowedHeaders` / `corsMaxAge` 五个字段**只有声明和 getter，零读取点**，
而实际写出去的响应头一律是 `ACAO: *` **且无条件写**。也就是说：

- `corsEnabled` 默认是 `false`，README 却写着"默认关闭"——**实际从未生效过**，
  网关对外一直无条件放行任意来源；
- `corsAllowedMethods` / `corsAllowedHeaders` / `corsMaxAge` 改什么都不影响预检响应；
- `corsAllowedOrigins` 压根没人读，配白名单也没用。

现在新增 `CorsPolicy`（`zgw-core` 的不可变值对象，由那五个字段派生，
`GatewayHandler` 构造时算一次并挂在 `GatewayContext` 上），
`writeJson` / `writeFullResponse` / `writeError` / `writeInternalError` / `writeCorsOptions`
各自的 policy 重载按它出头。旧签名保留并委托到 `CorsPolicy.DISABLED`，
既有调用方（含外部嵌入的）不受影响。

语义：

| 配置 | 行为 |
|---|---|
| `corsEnabled: false`（默认） | **一个 CORS 头都不写**，且 OPTIONS 不被网关吞掉，走正常路由匹配（转后端或如实 404） |
| `corsAllowedOrigins: "*"` | 回 `ACAO: *` |
| 配具体列表 | **回显**命中的 Origin 并补 `Vary: Origin`；不在列表里就**不写 ACAO**（让浏览器自己拦） |
| 列表为空 | 不允许任何来源（**不会**退化成 `*` —— 配漏了不能静默变成全放行） |

`Vary: Origin` 是回显具体 Origin 时的硬要求：不标的话代理/缓存会把这一份喂给别的站点。
本仓从不发 `Access-Control-Allow-Credentials`，所以 `ACAO: *` 本身不是凭据泄露面。

**升级影响**：跨站前端此前依赖"网关无条件回 `ACAO: *`"能工作，升级后默认不再有这个头。
需要跨域的部署必须显式开 `zgw.server.cors-enabled: true` 并配 `cors-allowed-origins`。

### 8. 未修改但已知的契约缺口：`RewritePath` 的简写语法不可用

`RewritePathFilterFactory` 要求 `args.size() >= 2`，而简写
`RewritePath=/red(?<segment>.*), /${segment}` 只会产生 1 个 arg，必然抛
`IllegalArgumentException`；该异常被 `FilterAssembler.buildFilter` 捕获后
`log.error` + 返回 null，**过滤器被静默丢弃**，请求带着未改写的 path 打到后端。

该类 Javadoc 第 15 行推荐的正是这个语法，但全工作区 grep 显示除 Javadoc/README 外
**没有任何 yml 或测试真的用过它**。没有定为缺陷、也不擅自修，原因是拆分规则本身
有歧义：正则里可以出现逗号（`/a{1,2}/b`），`regex,replacement` 按第一个逗号拆会切错、
按最后一个拆则会在替换串含逗号时切错，无法从现有材料判定哪种是本意。
需要先定规则（或者干脆规定含逗号的正则必须用 map 写法）再改。

### 9. `clientIp` 此前由客户端自选：IP 限流形同虚设（行为变更）

`GatewayHandler.buildContext` 原来无条件采信 `X-Forwarded-For` 的**最左**段：

```java
ctx.setClientIp(xff.split(",")[0].trim());
```

最左段是整条链路上**最没有约束力**的一段：任何能连到网关的客户端自己填一个
`X-Forwarded-For: 6.6.6.6` 就能拿到这个值，而当时**没有任何配置能关掉这个行为**。
`clientIp` 在本仓有四个出口，等于同时中四枪：

| 出口 | 后果 |
|---|---|
| `RateLimitFilterFactory` 的默认限流键 | **IP 限流形同虚设**，换个头就能绕 |
| `IpHashLoadBalancer` 的 hash 键 | 所有伪造同一 IP 的流量挤到同一个后端 |
| `BackendHttpClient` 原样写进转发给后端的 `X-Forwarded-For` | **把不受控字符串注入内网请求头** |
| `LoggingGlobalFilter` | 访问日志里可以写任意内容 |

现在加 `zgw.server.trustedProxyHops`：

- **0（默认）= 不采信任何请求头**，`clientIp` 只取 TCP 远端地址（由内核给出，客户端改不了）
- **N > 0** = 前面挂了 N 层自有代理，从 XFF **右往左数第 N 段**

`N 怎么算`（配错的人基本都错在这里）：按 nginx `proxy_add_x_forwarded_for` 的默认行为，
**XFF 的段数 = 代理层数，不是层数 + 1** —— 最外层那层代理是 TCP remote，只提供连接来源，
不会把自己写进 XFF。设 `C=8.8.8.8 → P1=10.0.0.1 → P2=10.0.0.2 → 网关`：

```
P1 转发时发：XFF: 8.8.8.8
P2 转发时发：XFF: 8.8.8.8, 10.0.0.1        ← P2 自己不在里面
网关侧 remote = 10.0.0.2，trustedProxyHops = 2，取 parts[len - 2] = 8.8.8.8
```

客户端在 P1 之前伪造的段只会加在**最左边**，从右数第 N 段碰不到它。

**前提由网络层保证**：`trustedProxyHops > 0` 声明的是"只有内网代理能连到我"。
9090 对公网开放还开着它，等于没设——真的有人绕过代理直连并自己填 XFF，这个计数会失真。
代码里没法替你兜住这一点。

顺带修掉一个 IPv6 bug：原来取远端地址是 `toString()` 后"截断到第一个冒号"，
`/[::1]:9090` 会算出**单字符的 `[`**——IPv6 客户端的 `clientIp` 全是同一个值，
限流分组时全挤成一组。现在走 `InetAddress.getHostAddress()`。

其他取不到就回落的分支（XFF 段数少于配置跳数、目标段不是合法 IP 字面量、没有任何头）
一律回落到 TCP 远端地址。`X-Real-IP` 只在 `hops == 1` 时才考虑，因为它只能代表
"最靠近网关那一跳看到的来源"，拿它当第 N 跳会把内网代理的地址当成客户端 IP。

**升级影响**：端口直接对公网开放、且之前靠 `X-Forwarded-For` 拿真实客户端 IP 的部署，
升级后 `clientIp` 会变成客户端的 TCP 源地址 —— 这个通常本来就是想要的；
但如果**前面确实有代理**（Nginx / ALB / Ingress），必须把 `trustedProxyHops` 设成真实层数，
否则 `clientIp` 会全变成代理的 IP，表现为限流按代理分组、IP hash 把流量打到固定后端。

### 11. 熔断器的片边界此前跟着墙钟整除点走（行为变更）

**改前**：`slotTs = System.currentTimeMillis() / windowDurationMs`。片的边界由**全局墙钟**决定，
与这个 key 什么时候第一次有流量毫无关系。

**为什么这是缺陷**：同一串请求，只要它跨过了某个整除点（片时长的整数倍），窗口就会整体翻片，
**同片里的老样本被一起清掉**。方向正好是反的——**样本越少越容易被熔断**：

```
片时长 1000ms。t=100900 记 10 成功 + 5 失败（15 次、失败率 33%）
推进 300ms 到 t=101200（跨过 100000 这个整除点）再记 5 次失败
→ 那 10 次成功被丢掉，剩下 5 次失败单独算成 100% ⇒ 熔断
→ 真实流量越稀疏，熔断器越容易被一串零星失败打断
```

而且它是**概率性**的：结果取决于"这批请求碰巧落在周期的哪个位置"，
同一份配置、同一种流量形态，时好时坏。实测里 `longWindowKeepsFailuresAlive`
（400ms 的 `Thread.sleep`）复跑 3 次为 1 红 2 绿——红的那次就是 sleep 恰好跨过了 5000ms 周期边界。

**改后**：片起点**锚在本 key 的首次进入**（`slotBaseMs` + 单调递增的 `slotIdx`），
时间到了**一次推进到位**（长时间空闲后的第一笔落在当下的片里，不会让被跳过的中间片带着陈旧计数参与统计）。
另外新增可注入时钟（`LongSupplier`，与两个限流器同一形状），于是这 14 条判据**一条 `Thread.sleep` 都没有**，
同一组数据在任何时刻跑都是同一个答案。

**保留原语义**：`windowSize` / `windowDurationMs` 的含义不变，窗口仍然是"最近 N 片"，
不是"从上次恢复起累计"。`resetWindow` 只清桶、**不动时间基线**——
否则半开恢复那一刻等于给这个 key 重开一次窗口，老片与新片会接上。

**顺带修掉的既有缺陷**：失败率阈值判定此前是 `pct >= errorThresholdPercentage`（正确），
但没有任何一条判据让失败率**恰好等于**阈值，配置口径（"失败率阈值(0-100)"，达到即越线）
实际无人验证。现在补上。

**升级影响**：`windowSize=1` + `windowDurationMs` 很大（窗口长于熔断周期的典型配置）时行为变化最明显——
改前老失败可能因跨片被清零，改后只要还在 N 片内就一定计入，因此熔断会比以前**更灵敏**一点。
这是修正方向：宁可对持续失败早点熔断，也不要对稀疏流量误熔断。

**没有改的**：窗口上界 `slotTs - windowSize` 与 `slotTs - (windowSize - 1)` 在环形桶下**不可观测**
（多出来的那一片与当前片必然是同一个桶，`floorMod(ts - windowSize, windowSize) == floorMod(ts, windowSize)`，
它的 `slotTs` 早已被改写成当前片），所以两种写法行为完全一致，保留可读性更好的那个。

---

## 🧪 测试

```bash
mvn test
```

实测规模：**239 个 `@Test`**（`z-gw-core` 225 + `z-gw-spring-boot-starter` 14），
37 个测试类（复算口径排除本仓 README 自守卫 `ReadmeClaimsTest.java`），无外部依赖即可全跑：

| 测试类 | 数 | 覆盖 |
|--------|----|------|
| `GatewayHandlerCorsTest` | 16 | CORS 默认**关闭**（一个头都不写、OPTIONS 不被吞）、预检与实际响应说同一套话、`cors-allowed-methods`/`headers`/`max-age` 真接了、Origin 白名单命中回显 + `Vary: Origin`（**预检与实际响应两个出口各有判据**）、白名单外不写 ACAO、空列表不放大成 `*` |
| `GatewayClientIpResolutionTest` | 13 | `clientIp` 不能由客户端自选：默认可信度为 0、XFF 从右往左数（1/2/3 跳）、伪造的左侧段被无视、段数不足/非 IP 字面量都回落到 TCP 远端地址、`hops>1` 不拿 `X-Real-IP` 顶替、IPv6 远端取到的是 IP 本身、端到端进 `GatewayContext` 的也不是自填的那个 |
| `RateLimiterClockInjectionTest` | 11 | 两个限流器的时钟可注入、参数校验、429 带 `Retry-After` |
| `YamlRouteLoaderStrictnessTest` | 9 | 拼错的谓词 / 过滤器不再被静默丢弃 |
| `SlidingWindowCircuitBreakerWindowTest` | 14 | 滑动窗口真的会滑（老失败滑出后不再压失败率）、**片边界锚在本 key 首次进入而非墙钟整除点**（零 `Thread.sleep`，同一组数据任何时刻跑都是同一答案）、失败率恰好等于阈值时越线、构造期 fail-fast |
| `RouteMatcherWeightTest` | 9 | 灰度权重真按比例分流，且不把流量发给不匹配的路由 |
| `GatewayHandlerNotFoundJsonTest` | 9 | 404 响应体是合法 JSON，path / `X-Request-Id` 不能注入字段 |
| `GatewayHandlerErrorResponseTest` | 7 | 过滤器抛异常必须真的写出 HTTP 响应、同一请求不写两个响应 |
| `RateLimiterKeyCardinalityTest` | 7 | 三个限流器的 keyed 状态表有界（持续轮换 key 不能撑爆堆） |
| `PredicateFactoryTest` | 7 | 6 个内置谓词 + SPI 扩展 |
| `GrayPredicateFactoryTest` | 3 | 灰度标签谓词：缺头不匹配、存在即匹配、简写/映射正则 |
| `TracingPropagationTest` | 3 | W3C traceparent 入站续接/非法新建、X-Gray-Tag 入站进出站透传与清理 |
| `GatewayTracePropagationTest` | 4 | 网关响应侧链路追踪：健康检查 / 404 / 错误 / 代理写回都回传 X-Trace-Id 与 X-Span-Id，入站 traceparent 续接，后端伪造同名头被覆盖 |
| `ServiceDiscoveryWiringTest` | 1 | 注入的 ServiceDiscovery 被 lb:// 解析使用，未注入时回退默认 |
| `ZConfigNamingServiceDiscoveryTest` | 5 | z-config 命名服务实例映射、健康过滤、变更通知、查询失败保留缓存、配置默认值 |
| `PredicateShorthandArgTest` | 7 | 谓词的 yml 简写 `Header=X-Trace-Id,.+` / `Weight=group,90` 真的被解析 |
| `LbUriResolverSchemeTest` | 7 | scheme 分支，含 `https://` 显式拒绝 |
| `RouteMatcherTest` | 6 | 路由匹配与热更新 |
| `RateLimiterTest` | 6 | 三个限流器基本语义 |
| `BackendHttpClientHeaderTest` | 6 | 出站只转发端到端头（hop-by-hop 剥除） |
| `GatewayPropertiesSecretDefaultGuardTest` | 6 | `jwtSecret` 不许再有默认值：反射扫字段无长度 ≥ 8 的默认字符串常量 + 源码级扫无带字符串初值的字段声明 + 缺省确为 null + 阳性对照（缺密钥必抛）+ 阴性对照（给了合法密钥必过）+ 边界（显式 `enabled=false` 时不要求密钥） |
| `ZGatewayJwtSecretFailFastTest` | 6 | starter 侧接线：组 A 接线隔离（只有 properties bean，牙齿对准 `afterPropertiesSet()` 那根线）+ 组 B 真实装配路径；缺密钥/空白密钥 ⇒ 启动失败，给了合法密钥 ⇒ 启动通过 |
| `GatewayHandlerOffloadTest` | 5 | 过滤器链不占 Netty EventLoop、池满回错误响应 |
| `FilterChainBootstrapDefaultsTest` | 3 | 默认全局过滤器链的构成与 order 排序；CORS 不在链里（由 `GatewayHandler` 处理） |
| `JwtAuthGlobalFilterTest` | 13 | JWT 鉴权接链：有效 token / 过期 / 错签 / alg=none / alg=RS256 / 缺 header / 格式错 / nbf 未生效 / leeway 边界 / publicPaths（含 `/**`）放行 / enabled=false 不注册 / enabled=true 注册且 order 正确 / 端到端真写出 401 且不泄露密钥 |
| `FilterFactoryShorthandArgTest` | 8 | 限流/熔断/重试三个工厂的 yml 简写参数真的生效（此前静默落回默认值） |
| `FilterAssemblerRouteCacheTest` | 4 | 路由级过滤器按路由缓存：限流桶/熔断窗口状态跨请求保留，配置变化重建，路由间隔离 |
| `GatewayProtectionTest` | 6 | 网关级统一限流+熔断：默认关闭、开启注册、按路由分组限流/熔断、4xx 不计熔断失败 |
| `ErrorHandlingOuterChainTest` | 3 | ErrorHandling 只标注并重抛异常：外层 Retry 真重试、Hystrix 真记失败熔断、响应只写一次 |
| `AddResponseHeaderEndToEndTest` | 8 | `AddResponseHeader` 声明的头真的落到出站响应，并定义与后端/ACAO 兜底的优先级 |
| `LeastConnectionsInFlightTest` | 5 | 最少连接的输入真有人维护（转发中在计数、四条出口都归还） |
| `WeightedLoadBalancerScaleTest` | 4 | SWRR 状态跟着实例数走（扩容不再把整条路由打成 502） |
| `SlidingWindowCircuitBreakerHalfOpenLeakTest` | 4 | 半开期在飞名额无条件归还，后端恢复后熔断器能闭合 |
| `LoadBalancerTest` | 4 | 4 种负载均衡 |
| `CircuitBreakerTest` | 4 | 熔断器状态机基本流转 |
| `NettyProxyFilterTimeoutTest` | 3 | 后端等待上限跟随 `readTimeoutMs` |
| `ZGatewayAutoConfigurationRefreshTest` | 3 | 重复 `ContextRefreshedEvent` 不会累积 listener |

旧 README 的"214 单元 + 45 集成 + 8 SpringBoot + 36 回归"为模板遗留数字，非本仓实测。

---

## 📦 发布

无仓内 Dockerfile / compose / k8s 清单。Maven Central 发布走根 POM `central` profile
（`mvn deploy -P central`）；发布脚本要求凭证全部从仓库根 `.env`（已被 `.gitignore` 排除）注入，
键名为 `CENTRAL_USERNAME` / `CENTRAL_TOKEN` / `CENTRAL_GPG_PASSPHRASE`，
详见 [`_doc/003_script/deploy_maven_center.sh`](_doc/003_script/deploy_maven_center.sh)。

---

## 📄 License

MIT，见仓库根 [`LICENSE`](LICENSE)（版权行 "Copyright (c) 2026 z-opc-foundation"）。

---

## 🔗 相关项目

| 项目 | 关系 |
|---|---|
| [z-boot](https://github.com/z-opc-foundation/z-boot) | 父链：`z-boot-parent` 自带的版本地板 |
| [z-cache](https://github.com/z-opc-foundation/z-cache) · [z-mq](https://github.com/z-opc-foundation/z-mq) · [z-rpc](https://github.com/z-opc-foundation/z-rpc) · [z-vector](https://github.com/z-opc-foundation/z-vector) | 同组织兄弟仓 |

聚合入口 `io.github.yuku123:z-boot-gw-starter`（repo1 实测 1.0.6 可拉取）可一行引入 z-gw 并锁定版本。

_Maintained by the z-opc-foundation organization. z-gw 保持独立仓演进。_

---

## 文档目录

本项目文档统一收口在 `_doc/` 下:

- [`_doc/001_arch/`](_doc/001_arch/) — 架构与总览:
  - [`00-overview.md`](_doc/001_arch/00-overview.md) — 项目总览：4 个 reactor 模块的职责边界、7 个谓词 / 8 个过滤器工厂 /
    5 种负载均衡 / 3 种限流算法的真实实现面、管理 API 一览、9090 与 8888 两个端口的分工、
    以及「原 README 宣传过但代码里实际没有」的那份如实边界清单
- [`_doc/003_script/`](_doc/003_script/) — 运维脚本:
  - [`deploy_maven_center.sh`](_doc/003_script/deploy_maven_center.sh) — Maven Central 发布脚本
  - [`verify_central.sh`](_doc/003_script/verify_central.sh) — 对真实 Maven Central 校验发布件
- [`_doc/008_troubleshooting/`](_doc/008_troubleshooting/) — 踩坑与失败要点（控制台 dev / build 双双不可用实录）

`002_deploy` / `004_skill` / `005_testing` / `006_release` / `007_backlog` 五个槽位**按需不建** —— 本仓没有对应内容，不留空目录。

各文档详细说明见各子目录。

---

<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 61 仓，含私有仓；口径 2026-11-24 GitHub org API 实读）。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-biz-erp](https://github.com/z-opc-foundation/z-biz-erp) | 进销存 ERP——商品/客商/采购/销售/库存流水/应收应付核销（z-biz 业务线） |
| [z-security](https://github.com/z-opc-foundation/z-security) | 业务数据安全防护入口——场景化策略注册 + 安全线四段流水线对外编排 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot **（本仓）** |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询 |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎——按敏感命中位置遮蔽，策略即数据 |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpa](https://github.com/z-opc-foundation/z-rpa) | RPA 产品皮——应用市场/需求中心（执行归 z-script，触发归 z-schedule） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 数据安全域编排层——场景→策略→识别→脱敏→水印→审计 四段流水线编排 |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎——数据安全线底座（规则目录 + 可插拔识别器 + 分类分级） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎——显式文字/图片隐写/盲水印，三种技术成对「打+验」 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |

**已退役仓**（迁至 [z-trash](https://github.com/z-trash) 组织，archived 只读）：

| 仓 | 说明 |
|---|---|
| [z-agent-proxy](https://github.com/z-trash/z-agent-proxy) | 三方 coding agent 适配代理（Aider/Cursor → kernel Agent SPI），2026-10-26 退役 |
| [z-kb](https://github.com/z-trash/z-kb) | 自研知识库系统（对标 LightRAG/RAGFlow），2026-11 并入 z-cognition 认知舱后退役 |
| [z-ontology](https://github.com/z-trash/z-ontology) | 本体层（TBox/ABox/RDFS 推理），并入 z-cognition 后退役 |

另有 [z-report](https://github.com/z-opc-foundation/z-report)（报表域，2026-10-11 撤销并入 z-lc（远端已删除））。

总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。
