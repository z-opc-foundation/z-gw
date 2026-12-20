package com.zifang.z.gw.core.predicate;

import com.zifang.z.gw.api.GatewayContext;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrayPredicateFactoryTest {

    private GatewayContext ctx(String grayTag) {
        GatewayContext c = new GatewayContext();
        c.setMethod("GET");
        c.setPath("/api");
        c.setRequestId("t-1");
        if (grayTag != null) {
            c.setAttribute("req.header.x-gray-tag", grayTag);
        }
        return c;
    }

    @Test
    void missingGrayHeaderDoesNotMatch() {
        assertFalse(new GrayPredicateFactory().apply(ctx(null), null).isMatched());
    }

    @Test
    void presentGrayHeaderMatchesWhenNoRegex() {
        assertTrue(new GrayPredicateFactory().apply(ctx("blue"), null).isMatched());
    }

    @Test
    void regexMatchesShorthandAndMapForms() {
        Map<String, String> shorthand = new HashMap<>();
        shorthand.put("_genkey_0", "blue|green");
        GrayPredicateFactory f = new GrayPredicateFactory();
        assertTrue(f.apply(ctx("blue"), shorthand).isMatched());
        assertFalse(f.apply(ctx("red"), shorthand).isMatched());

        Map<String, String> mapForm = new HashMap<>();
        mapForm.put("regex", "canary-\\d+");
        assertTrue(f.apply(ctx("canary-7"), mapForm).isMatched());
        assertFalse(f.apply(ctx("blue"), mapForm).isMatched());
    }
}
