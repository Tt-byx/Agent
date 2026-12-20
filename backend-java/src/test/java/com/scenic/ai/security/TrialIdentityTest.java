package com.scenic.ai.security;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TrialIdentityTest {
    @Test void trialUsesDistinctVisitorIdentities() {
        JwtService jwt = new JwtService("0123456789abcdef".repeat(4), 86400, 86400);
        AuthUser first = jwt.parse(jwt.issueTrialToken(-101L));
        AuthUser second = jwt.parse(jwt.issueTrialToken(-102L));
        assertFalse(first.isAdmin());
        assertEquals("user:-101", first.memoryKey());
        assertNotEquals(first.memoryKey(), second.memoryKey());
        assertThrows(IllegalArgumentException.class, () -> jwt.issueTrialToken(1L));
    }
}
