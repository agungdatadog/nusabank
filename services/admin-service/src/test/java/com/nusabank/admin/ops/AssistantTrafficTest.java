package com.nusabank.admin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusabank.admin.web.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AssistantTrafficTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private static final String TEMPLATE = """
            {"apiVersion":"batch/v1","kind":"Job","metadata":{"name":"assistant-traffic"},
             "spec":{"activeDeadlineSeconds":3900,"template":{"spec":{"containers":[{"name":"k6",
               "env":[{"name":"BASE_URL","value":"https://x"},{"name":"DURATION","value":"60m"},{"name":"GENERAL_SHARE","value":"0.5"}]}]}}}}
            """;

    @Test
    void jobForSetsDurationShareAndHardStop() {
        ObjectNode job = AssistantTraffic.jobFor(mapper, TEMPLATE, 30, 0.25);
        assertEquals("30m", AssistantTraffic.env(job, "DURATION"));
        assertEquals("0.25", AssistantTraffic.env(job, "GENERAL_SHARE"));
        assertEquals("https://x", AssistantTraffic.env(job, "BASE_URL"));
        assertEquals(30 * 60 + 300, job.path("spec").path("activeDeadlineSeconds").asInt());
    }

    @Test
    void jobForNeedsATemplate() {
        assertThrows(ApiException.class, () -> AssistantTraffic.jobFor(mapper, "", 60, 0.5));
    }

    @Test
    void stateOfAnActiveJob() {
        ObjectNode job = AssistantTraffic.jobFor(mapper, TEMPLATE, 60, 0.5);
        job.putObject("status").put("active", 1).put("startTime", "2026-12-11T03:00:00Z");
        AssistantTraffic.State s = AssistantTraffic.stateOf(job);
        assertTrue(s.running());
        assertEquals(60, s.durationMinutes());
        assertEquals(0.5, s.generalShare());
        assertTrue(s.endsAt().startsWith("2026-12-11T04:00"), s.endsAt());
    }

    @Test
    void stateOfAFinishedOrMissingJob() {
        ObjectNode job = AssistantTraffic.jobFor(mapper, TEMPLATE, 60, 0.5);
        job.putObject("status").put("succeeded", 1).put("startTime", "2026-12-11T03:00:00Z").put("completionTime", "2026-12-11T04:00:30Z");
        assertFalse(AssistantTraffic.stateOf(job).running());
        assertFalse(AssistantTraffic.stateOf((JsonNode) null).running());
    }
}
