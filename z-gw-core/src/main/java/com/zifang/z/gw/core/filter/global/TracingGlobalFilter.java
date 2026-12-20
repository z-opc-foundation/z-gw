package com.zifang.z.gw.core.filter.global;

import com.zifang.util.core.gray.GrayContext;
import com.zifang.util.core.trace.TraceContext;
import com.zifang.util.core.trace.TraceContextHolder;
import com.zifang.util.core.trace.TraceIds;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.GatewayFilter;
import com.zifang.z.gw.api.GatewayFilterChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * 链路追踪全局过滤器 — 生成/透传 request id,记录请求起始时间。
 *
 * <p>优先级最高(order=-1000),先于所有其他过滤器。
 *
 * <p>W3C traceparent:入站合法头沿用 traceId 并以本段新 spanId 续接,
 * 缺失/非法则新建 trace;结果写入 {@code trace.traceid}/{@code trace.spanid}/
 * {@code trace.traceparent} attribute,供出站与下游继续透传。
 * 入站 {@code X-Gray-Tag} 写入 {@link GrayContext}(ThreadLocal + MDC),
 * 请求结束后在 finally 中清理。
 */
public class TracingGlobalFilter implements GatewayFilter {

    private static final Logger log = LoggerFactory.getLogger(TracingGlobalFilter.class);

    public static final String NAME = "Tracing";

    public static final String ATTR_TRACE_ID = "trace.traceid";
    public static final String ATTR_SPAN_ID = "trace.spanid";
    public static final String ATTR_TRACEPARENT = "trace.traceparent";
    public static final String ATTR_GRAY_TAG = "gray.tag";

    /** 响应头：回传本次请求的 traceId / 网关本段 spanId，供调用方串联日志与排查。 */
    public static final String RESP_TRACE_ID = "X-Trace-Id";
    public static final String RESP_SPAN_ID = "X-Span-Id";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int order() {
        return -1000;
    }

    @Override
    public void filter(GatewayContext ctx, GatewayFilterChain chain) {
        if (ctx.getRequestId() == null) {
            ctx.setRequestId(UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        }
        ctx.setAttribute("trace.start.ms", System.currentTimeMillis());

        TraceContext trace = TraceContextHolder.startFromTraceparent(header(ctx, "traceparent"));
        ctx.setAttribute(ATTR_TRACE_ID, trace.traceId());
        ctx.setAttribute(ATTR_SPAN_ID, trace.spanId());
        ctx.setAttribute(ATTR_TRACEPARENT, TraceIds.formatTraceparent(trace));

        String grayTag = header(ctx, GrayContext.HEADER);
        if (grayTag != null && !grayTag.isEmpty()) {
            GrayContext.set(grayTag);
            ctx.setAttribute(ATTR_GRAY_TAG, grayTag);
        }

        if (log.isDebugEnabled()) {
            log.debug("[{}] >>> {} {} traceId={} grayTag={}",
                    ctx.getRequestId(), ctx.getMethod(), ctx.getUri(), trace.traceId(), grayTag);
        }
        try {
            chain.filter(ctx);
        } finally {
            long cost = System.currentTimeMillis() - (Long) ctx.getAttribute("trace.start.ms");
            ctx.setAttribute("trace.cost.ms", cost);
            if (log.isDebugEnabled()) {
                log.debug("[{}] <<< {} {} cost={}ms", ctx.getRequestId(), ctx.getMethod(), ctx.getUri(), cost);
            }
            GrayContext.clear();
            TraceContextHolder.stop();
        }
    }

    private static String header(GatewayContext ctx, String name) {
        String v = ctx.getAttribute("req.header." + name.toLowerCase(), String.class);
        if (v == null) {
            v = ctx.getAttribute("req.header." + name, String.class);
        }
        return v;
    }
}
