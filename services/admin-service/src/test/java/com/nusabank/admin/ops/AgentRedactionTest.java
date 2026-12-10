package com.nusabank.admin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AgentRedactionTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private static final String RULES = """
            [{"type":"mask_sequences","name":"mask_nik","pattern":"\\"nik\\":\\"\\\\d{16}\\"","replace_placeholder":"\\"nik\\":\\"[NIK-AGENT]\\""}]""";

    private JsonNode env(String json) {
        return mapper.readTree(json);
    }

    @Test
    void enablingAppendsTheRulesAndKeepsOtherEnvInOrder() {
        JsonNode before = env("[{\"name\":\"DD_IGNORE_AUTOCONF\",\"value\":\"redisdb\"}]");
        JsonNode after = AgentRedaction.withRules(mapper, before, AgentRedaction.validRules(mapper, RULES));
        assertEquals(2, after.size());
        assertEquals("DD_IGNORE_AUTOCONF", after.get(0).path("name").asString());
        assertEquals(AgentRedaction.ENV, after.get(1).path("name").asString());
        assertEquals(List.of("mask_nik"), AgentRedaction.rulesIn(mapper, after));
    }

    @Test
    void enablingTwiceIsANoOpAndDisablingRemovesOnlyOurVariable() {
        String rules = AgentRedaction.validRules(mapper, RULES);
        JsonNode on = AgentRedaction.withRules(mapper, env("[{\"name\":\"DD_IGNORE_AUTOCONF\",\"value\":\"redisdb\"}]"), rules);
        assertEquals(on, AgentRedaction.withRules(mapper, on, rules));
        JsonNode off = AgentRedaction.withRules(mapper, on, null);
        assertEquals(env("[{\"name\":\"DD_IGNORE_AUTOCONF\",\"value\":\"redisdb\"}]"), off);
        assertEquals(List.of(), AgentRedaction.rulesIn(mapper, off));
    }

    @Test
    void rulesThatAreNotMaskSequencesAreRejectedAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> AgentRedaction.validRules(mapper, "[]"));
        assertThrows(IllegalArgumentException.class, () -> AgentRedaction.validRules(mapper,
                "[{\"type\":\"exclude_at_match\",\"name\":\"x\",\"pattern\":\"y\",\"replace_placeholder\":\"z\"}]"));
        assertThrows(IllegalArgumentException.class, () -> AgentRedaction.validRules(mapper,
                "[{\"type\":\"mask_sequences\",\"name\":\"x\",\"pattern\":\"y\"}]"));
    }
}
