package edu.harvard.hms.dbmi.avillach.auth.entity;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserTestProfileTest {

    @Test
    void holdsUserIdAndIsEnabledByDefault() {
        UUID userId = UUID.randomUUID();
        UserTestProfile assignment = new UserTestProfile().setUserId(userId);

        assertEquals(userId, assignment.getUserId());
        assertTrue(assignment.isEnabled());
    }
}
