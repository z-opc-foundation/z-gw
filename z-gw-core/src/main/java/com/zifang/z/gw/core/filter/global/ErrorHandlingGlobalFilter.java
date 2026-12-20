package com.zifang.z.gw.core.filter.global;

import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayException;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 错误状态标注全局过滤器 — 捕获过滤器链中抛出的异常,记录状态并继续向上抛出。
 *
 * <p><b>为什么只标注不写响应</b>：本类位于 {@code Hystrix}(order=500) /
 * {@code Retry}(order=600) 的内层。以前这里 catch 后直接把错误响应写掉并吞掉异常，
 * 导致外层的熔断器永远只看到「链正常返回」而记成功、重试过滤器永远没有异常可重试
 * —— 熔断与重试形同虚设。现在这里只把 {@code resp.status} /
 * {@code resp.gateway.exception} 写到 ctx（供外层 Metrics / Logging 记录），
 * 异常原样抛给外层的熔断/重试，最终由 {@code GatewayHandler.runFilterChain}
 * 经 {@code writeErrorOnce} / {@code writeInternalErrorOnce} 只写一次响应。</p>
 *
 * <p>响应写入仍有一次性的 {@code resp.written} 闸门兜底：如果链内已有过滤器抢先
 * 写出了响应，最终兜底不会发第二个响应。</p>
 */
public class ErrorHandlingGlobalFilter implements GatewayFilter {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandlingGlobalFilter.class);
    public static final String NAME = "ErrorHandling";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int order() {
        return 900; // 接近末尾,在 ProxyFilter 之前
    }

    @Override
    public void filter(GatewayContext ctx, GatewayFilterChain chain) {
        try {
            chain.filter(ctx);
        } catch (GatewayException ge) {
            if (log.isDebugEnabled()) {
                log.debug("[{}] GatewayException: status={} code={} msg={}",
                        ctx.getRequestId(), ge.getHttpStatus(), ge.getCode(), ge.getMessage());
            }
            ctx.setAttribute("resp.status", String.valueOf(ge.getHttpStatus()));
            ctx.setAttribute("resp.gateway.exception", ge);
            ctx.setTargetUri(null);
            throw ge;
        } catch (RuntimeException e) {
            log.error("[{}] Unhandled exception", ctx.getRequestId(), e);
            ctx.setAttribute("resp.status", "500");
            ctx.setTargetUri(null);
            throw e;
        } catch (Exception e) {
            log.error("[{}] Unhandled exception", ctx.getRequestId(), e);
            ctx.setAttribute("resp.status", "500");
            ctx.setTargetUri(null);
            throw new RuntimeException(e);
        }
    }
}
