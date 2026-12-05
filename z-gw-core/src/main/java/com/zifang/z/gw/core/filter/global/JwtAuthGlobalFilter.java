package com.zifang.z.gw.core.filter.global;

import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import com.zifang.util.core.jwt.Claims;
import com.zifang.util.core.jwt.Jwt;
import com.zifang.util.core.jwt.JwtException;
import com.zifang.z.gw.core.config.GatewayProperties;
import com.zifang.z.gw.core.server.GatewayHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * JWT 鉴权全局过滤器 — 把 {@code zgw.security.*} 从"只有配置 schema"接成运行时真正生效的校验。
 *
 * <p>order=0：在 Tracing(-1000)/Metrics(-900)/Logging(-700) 之后、ErrorHandling(900)/NettyProxy(999)
 * 之前。校验失败时<b>不调用 {@code chain.filter}</b>（短路）并直接经
 * {@link GatewayHandler#writeErrorOnce} 写出 401，不把请求交给后端。
 *
 * <p>实现只用 JDK 自带 API（{@code Mac(HmacSHA256)} + Base64URL + 极简 JSON 解析），
 * 不引入任何第三方依赖：
 * <ul>
 *   <li>{@code alg} 必须严格等于 {@code HS256}（字符串），拒绝 {@code none}/{@code RS256} 算法混淆；</li>
 *   <li>签名用 {@link MessageDigest#isEqual} 常量时间比对；</li>
 *   <li>{@code exp}/{@code nbf} 按 {@code jwtLeewaySeconds} 容差校验；</li>
 *   <li>{@code publicPaths} 命中（支持 {@code /**} 通配）免校验；</li>
 *   <li>失败一律 401，响应体是固定文案，不含密钥 / token / 堆栈。</li>
 * </ul>
 *
 * <p>是否注册由 {@code FilterChainBootstrap#installDefaults()} 依据
 * {@code security.enabled} 决定：{@code enabled=false}（或旧构造器未传安全配置）时根本不注册，
 * 与 {@link GatewayProperties#validate()} "显式关闭才放行" 的口径一致。
 */
public class JwtAuthGlobalFilter implements GatewayFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthGlobalFilter.class);

    public static final String NAME = "JwtAuth";
    /** 校验成功后 claims 放进 ctx 的 key，供下游过滤器 / 代理使用。 */
    public static final String ATTR_CLAIMS = "auth.claims";

    private static final int ORDER = 0;
    private static final String BEARER_PREFIX = "Bearer ";

    private final byte[] secret;
    /** 原始密钥文本（z-util Jwt.parser().secret(...) 要 String）。 */
    private final String secretText;
    private final List<String> publicPaths;
    private final long leewaySeconds;
    private final LongSupplier nowSeconds;

    public JwtAuthGlobalFilter(GatewayProperties.SecurityConfig security) {
        this(security, () -> System.currentTimeMillis() / 1000L);
    }

    /** 时钟可注入（包可见），让 {@code exp}/{@code nbf} 的 leeway 边界测试确定性。 */
    JwtAuthGlobalFilter(GatewayProperties.SecurityConfig security, LongSupplier nowSeconds) {
        if (security == null) {
            throw new IllegalArgumentException("security config is required");
        }
        String raw = security.getJwtSecret();
        if (raw == null || raw.trim().isEmpty()) {
            // 与 GatewayProperties#validate() 同口径：开着鉴权就必须有密钥，缺了就 fail-fast。
            throw new IllegalStateException("zgw.security.jwt-secret 未配置，无法启用 JwtAuthGlobalFilter");
        }
        this.secret = raw.getBytes(StandardCharsets.UTF_8);
        this.secretText = raw;
        List<String> pp = security.getPublicPaths();
        this.publicPaths = (pp == null || pp.isEmpty())
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(pp));
        this.leewaySeconds = Math.max(0L, security.getJwtLeewaySeconds());
        this.nowSeconds = nowSeconds == null ? () -> System.currentTimeMillis() / 1000L : nowSeconds;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int order() {
        return ORDER;
    }

    @Override
    public void filter(GatewayContext ctx, GatewayFilterChain chain) {
        if (isPublicPath(ctx.getPath(), publicPaths)) {
            chain.filter(ctx);
            return;
        }
        Map<String, Object> claims = verify(extractBearer(ctx));
        if (claims == null) {
            reject(ctx);          // 短路：写 401，不推进过滤链
            return;
        }
        ctx.setAttribute(ATTR_CLAIMS, claims);
        chain.filter(ctx);
    }

    /**
     * 短路返回 401。设 {@code resp.status} 让外层 Metrics/Logging 记到 401，然后经
     * {@code writeErrorOnce} 真正把响应字节写出去（带一次性闸门，不会双写）。
     *
     * <p>拿不到 Netty 通道时（非标准宿主 / 裸单测）抛 401 异常交给宿主统一兜底：
     * 绝不静默放行，也绝不退化成 500 或无响应。
     */
    private void reject(GatewayContext ctx) {
        ctx.setAttribute("resp.status", "401");
        FullHttpRequest request = ctx.getAttribute("req.original", FullHttpRequest.class);
        ChannelHandlerContext nettyCtx = ctx.getAttribute("netty.ctx", ChannelHandlerContext.class);
        // 固定文案：绝不把密钥 / token / 异常堆栈带进响应体。
        GatewayException ge = new GatewayException.UnauthorizedException("Unauthorized");
        if (request == null || nettyCtx == null) {
            throw ge;
        }
        GatewayHandler.writeErrorOnce(ctx, request, ge);
        log.debug("[{}] JWT auth rejected with 401", ctx.getRequestId());
    }

    // === Bearer 提取 ===

    private String extractBearer(GatewayContext ctx) {
        // GatewayHandler.buildContext 会把每个 header 小写存成 req.header.<name>。
        String header = ctx.getAttribute("req.header.authorization", String.class);
        if (header == null) {
            FullHttpRequest request = ctx.getAttribute("req.original", FullHttpRequest.class);
            if (request != null) {
                header = request.headers().get("Authorization");
            }
        }
        if (header == null || header.length() <= BEARER_PREFIX.length()
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    // === HS256 校验（纯 JDK，手写） ===

    /** @return 校验通过的 claims；任何失败返回 null（由调用方短路成 401）。 */
    private Map<String, Object> verify(String token) {
        if (token == null) {
            return null;
        }
        try {
            // 验签 + 头部 alg 严格校验 + exp/nbf 容差全部交给 z-util 的 Jwt：
            //  · 1.2.13 起头部缺 alg 即拒（与本过滤器原有「算法混淆防线」等价）；
            //  · 非数字 exp/nbf 会 fail-closed（抛 JwtException ⇒ 这里返回 null ⇒ 401）；
            //  · clock(nowSeconds) 保留本类的固定时钟注入，leeway 边界仍可确定性测试。
            Claims claims = Jwt.parser()
                    .algorithm(Jwt.HS256)
                    .secret(secretText)
                    .leeway(leewaySeconds)
                    .clock(nowSeconds)
                    .parse(token);
            return claims.asMap();
        } catch (JwtException e) {
            // 解码 / JSON / 密钥 / 签名 / 时间任何异常都一律 401，绝不让它们冒到链外变成 500。
            return null;
        }
    }
    static boolean isPublicPath(String path, List<String> patterns) {
        if (path == null || patterns == null || patterns.isEmpty()) {
            return false;
        }
        for (String p : patterns) {
            if (matchOne(p, path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchOne(String pattern, String path) {
        if (pattern == null || pattern.isEmpty()) {
            return false;
        }
        if (pattern.equals(path)) {
            return true;
        }
        if (pattern.endsWith("/**")) {
            // "/api/auth/**" -> 前缀 "/api/auth/"：匹配 /api/auth 本身及 /api/auth/... 任意子路径
            String prefix = pattern.substring(0, pattern.length() - 2);
            return path.startsWith(prefix)
                    || path.equals(prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix);
        }
        if (pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0) {
            StringBuilder re = new StringBuilder("^");
            for (int i = 0; i < pattern.length(); i++) {
                char c = pattern.charAt(i);
                if (c == '*') {
                    re.append("[^/]*");
                } else if (c == '?') {
                    re.append("[^/]");
                } else {
                    re.append(Pattern.quote(String.valueOf(c)));
                }
            }
            re.append('$');
            return Pattern.matches(re.toString(), path);
        }
        return false;
    }

}
