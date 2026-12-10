package com.nusabank.admin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CustomerDetailLoggingTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    private boolean enabled(String env) {
        return CustomerDetailLogging.enabledIn(mapper.readTree(
                "{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"auth-service\",\"env\":" + env + "}]}}}}"));
    }

    @Test
    void readsTheFlagFromTheAuthServiceContainer() {
        assertTrue(enabled("[{\"name\":\"DB_HOST\",\"value\":\"x\"},{\"name\":\"LOG_CUSTOMER_DETAILS\",\"value\":\"true\"}]"));
        assertFalse(enabled("[{\"name\":\"DB_HOST\",\"value\":\"x\"}]"));
        assertFalse(enabled("[{\"name\":\"LOG_CUSTOMER_DETAILS\",\"value\":\"false\"}]"));
    }

    @Test
    void patchesOnlyThatVariableByName() {
        assertEquals("{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"auth-service\",\"env\":[{\"name\":\"LOG_CUSTOMER_DETAILS\",\"value\":\"true\"}]}]}}}}",
                CustomerDetailLogging.patch(mapper, true));
        assertEquals("{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"auth-service\",\"env\":[{\"name\":\"LOG_CUSTOMER_DETAILS\",\"$patch\":\"delete\"}]}]}}}}",
                CustomerDetailLogging.patch(mapper, false));
    }
}
