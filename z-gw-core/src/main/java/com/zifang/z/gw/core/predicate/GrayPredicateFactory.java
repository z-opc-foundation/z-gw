package com.zifang.z.gw.core.predicate;

import com.zifang.util.core.gray.GrayContext;
import com.zifang.z.gw.api.GatewayContext;
import com.zifang.z.gw.api.PredicateFactory;
import com.zifang.z.gw.api.PredicateResult;

import java.util.Map;

/**
 * 灰度标签谓词 — 请求携带 {@code X-Gray-Tag} 且值匹配给定正则（留空则仅要求存在）。
 *
 * <p>例: yml {@code Gray=blue} / {@code Gray=blue|green} / {@code Gray=.+}。
 */
public class GrayPredicateFactory implements PredicateFactory {

    public static final String NAME = "Gray";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public PredicateResult apply(GatewayContext ctx, Map<String, String> args) {
        String actual = ctx.getAttribute("req.header." + GrayContext.HEADER.toLowerCase(), String.class);
        if (actual == null) {
            actual = ctx.getAttribute("req.header." + GrayContext.HEADER, String.class);
        }
        if (actual == null || actual.isEmpty()) {
            return PredicateResult.noMatch("Missing gray header: " + GrayContext.HEADER);
        }
        String expected = "";
        if (args != null && !args.isEmpty()) {
            String key = args.containsKey("_genkey_0") ? "_genkey_0" : args.keySet().iterator().next();
            String v = args.get(key);
            if ("_genkey_0".equals(key) && v != null) {
                int comma = v.indexOf(',');
                v = comma >= 0 ? v.substring(comma + 1).trim() : v.trim();
            } else if (!"_genkey_0".equals(key)) {
                // map 形态 {"regex": "blue"} 取第一个 value；也兼容 {"tag": "blue"}
                v = v != null ? v.trim() : "";
            }
            expected = v == null ? "" : v;
        }
        if (expected.isEmpty() || ".".equals(expected)) {
            return PredicateResult.match();
        }
        if (actual.matches(expected)) {
            return PredicateResult.match();
        }
        return PredicateResult.noMatch("Gray header '" + actual + "' not match " + expected);
    }
}
