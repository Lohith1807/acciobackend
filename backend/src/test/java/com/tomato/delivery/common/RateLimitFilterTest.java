package com.tomato.delivery.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.config.AppProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    @Test
    @DisplayName("Should allow requests within burst and return 429 ProblemDetail when exceeded")
    void enforcesTokenBucketRateLimit() throws Exception {
        AppProperties props = com.tomato.delivery.TestFixtures.propertiesWithRateLimit(1.0, 2.0, false);
        RateLimitFilter filter = new RateLimitFilter(props, new ObjectMapper());

        for (int i = 0; i < 2; i++) {
            var req = new MockHttpServletRequest("GET", "/api/orders/123");
            req.setRemoteAddr("10.0.0.1");
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }

        var blockedReq = new MockHttpServletRequest("GET", "/api/orders/123");
        blockedReq.setRemoteAddr("10.0.0.1");
        var blockedRes = new MockHttpServletResponse();
        filter.doFilter(blockedReq, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
        assertThat(blockedRes.getContentAsString()).contains("RATE_LIMIT_EXCEEDED");
    }
}
