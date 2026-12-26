package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AgentRunTraceContentAssemblerTest {

    @Test
    void ordinaryAdminAlwaysRedactsBodies() {
        List<AgentRunTraceContentAssembler.Chunk> chunks = List.of(
                new AgentRunTraceContentAssembler.Chunk("PROMPT", 0, 1, false, "t", "secret"));
        Map<String, Object> contents = AgentRunTraceContentAssembler.assemble(chunks, false, false);
        Map<?, ?> prompt = (Map<?, ?>) contents.get("PROMPT");
        assertNull(prompt.get("content"));
        assertEquals(List.of(), prompt.get("parts"));
        assertEquals("REDACTED_BY_ROLE", prompt.get("unavailableReason"));
        Map<?, ?> reasoning = (Map<?, ?>) contents.get("REASONING");
        assertEquals("REDACTED_BY_ROLE", reasoning.get("unavailableReason"));
    }

    @Test
    void highestAdminWithoutThinkingMarksNotRequested() {
        Map<String, Object> contents = AgentRunTraceContentAssembler.assemble(List.of(), true, false);
        Map<?, ?> reasoning = (Map<?, ?>) contents.get("REASONING");
        assertEquals("NOT_REQUESTED", reasoning.get("unavailableReason"));
        Map<?, ?> prompt = (Map<?, ?>) contents.get("PROMPT");
        assertEquals("TRACE_CONTENT_UNAVAILABLE", prompt.get("unavailableReason"));
    }

    @Test
    void missingChunkKeepsParts() {
        List<AgentRunTraceContentAssembler.Chunk> chunks = List.of(
                new AgentRunTraceContentAssembler.Chunk("PROMPT", 0, 2, false, "t", "a"));
        Map<String, Object> contents = AgentRunTraceContentAssembler.assemble(chunks, true, false);
        Map<?, ?> prompt = (Map<?, ?>) contents.get("PROMPT");
        assertNull(prompt.get("content"));
        assertEquals("CHUNK_MISSING", prompt.get("unavailableReason"));
        assertEquals(1, ((List<?>) prompt.get("parts")).size());
    }

    @Test
    void kindUsesStoredContentTypes() {
        assertEquals("MODEL", AgentRunTraceContentAssembler.kindOf(Set.of("PROMPT")));
        assertEquals("TOOL", AgentRunTraceContentAssembler.kindOf(Set.of("TOOL_PARAMS")));
        assertEquals("UNKNOWN", AgentRunTraceContentAssembler.kindOf(Set.of("PROMPT", "TOOL_OUTPUT")));
        assertEquals(List.of("PROMPT", "TOOL_OUTPUT"),
                AgentRunTraceContentAssembler.orderedTypes(Set.of("TOOL_OUTPUT", "PROMPT")));
    }
}
