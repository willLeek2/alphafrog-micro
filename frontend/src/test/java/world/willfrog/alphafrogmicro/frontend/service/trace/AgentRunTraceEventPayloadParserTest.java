package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentRunTraceEventPayloadParserTest {

    @Test
    void extractsTopLevelMetadataAndRejectsInvalidJson() {
        AgentRunTraceEventPayloadParser.Extracted extracted = AgentRunTraceEventPayloadParser.parse(
                "{\"tool_name\":\"search\",\"duration_ms\":12,\"error_code\":\"TOOL_TIMEOUT\",\"success\":false}");
        assertTrue(extracted.payloadValid());
        assertEquals("search", extracted.toolName());
        assertEquals(12L, extracted.durationMs());
        assertEquals(Boolean.TRUE, extracted.hasError());
        assertEquals("TOOL_TIMEOUT", extracted.errorCode());

        AgentRunTraceEventPayloadParser.Extracted invalid = AgentRunTraceEventPayloadParser.parse("{not-json");
        assertFalse(invalid.payloadValid());
        assertNull(invalid.toolName());
        assertNull(invalid.errorCode());
    }

    @Test
    void rejectsOversizedToolNameAndFreeTextErrorCode() {
        AgentRunTraceEventPayloadParser.Extracted longName = AgentRunTraceEventPayloadParser.parse(
                "{\"tool_name\":\"" + "x".repeat(129) + "\"}");
        assertTrue(longName.payloadValid());
        assertNull(longName.toolName());

        AgentRunTraceEventPayloadParser.Extracted freeText = AgentRunTraceEventPayloadParser.parse(
                "{\"error_code\":\"something went wrong\"}");
        assertTrue(freeText.payloadValid());
        assertNull(freeText.errorCode());
        assertEquals(Boolean.TRUE, freeText.hasError());
    }
}
