package com.scenic.ai.controller;

import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.gateway.resilience.RateLimiter;
import com.scenic.ai.security.IdentityResolver;
import com.scenic.ai.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrialLoginTest {
    @Test void independentTrialsAndPreviewOwnership() {
        var controller = new AuthController();
        var jwt = new JwtService("0123456789abcdef".repeat(4), 86400, 86400);
        var previews = mock(DemoPreviewService.class);
        var identities = mock(IdentityResolver.class);
        var limit = mock(RateLimiter.class);
        var request = new MockHttpServletRequest();
        ReflectionTestUtils.setField(controller, "jwtService", jwt);
        ReflectionTestUtils.setField(controller, "identityResolver", identities);
        ReflectionTestUtils.setField(controller, "previewService", previews);
        ReflectionTestUtils.setField(controller, "rateLimiter", limit);
        ReflectionTestUtils.setField(controller, "gatewayMode", "mock");
        when(limit.allow(anyString(), eq("ip"))).thenReturn(true, true, false);
        when(identities.parseVisitorId("signed")).thenReturn("guest-01");
        var first = controller.trial(Map.of("visitorToken", "signed"), request).getData();
        var second = controller.trial(Map.of("visitorToken", "invalid"), request).getData();
        var user = jwt.parse(first.get("token").toString());
        assertTrue(user.id() < 0);
        assertNotEquals(user.id(), jwt.parse(second.get("token").toString()).id());
        verify(previews).migrateOwner("guest-01", user.memoryKey());
        verifyNoMoreInteractions(previews);
        assertEquals(429, controller.trial(Map.of(), request).getCode());
        ReflectionTestUtils.setField(controller, "gatewayMode", "http");
        assertEquals(403, controller.trial(Map.of(), request).getCode());
    }
}
