package world.willfrog.agent.tools.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SearchToolsSkillFormSkipRagPrefetchTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void skillFormRootRunForcesSkipRagPrefetchEvenWhenArgumentsAndConfigAllowPrefetch() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("root-skill")).thenReturn(run("root-skill",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}"));
        SearchTools tools = searchTools(mapper);
        prepareContext("root-skill", List.of("announcement"));
        AgentContext.setWebSearchConfig(new AgentContext.WebSearchConfig("", "", null, false, null));

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        assertTrue(prepared.request().getSkipRagPrefetch());
        assertTrue(prepared.request().getRagPrefetchDocTypesList().isEmpty());
    }

    @Test
    void childRunReadsRootSkillFormAndForcesSkip() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("child-run")).thenReturn(run("child-run",
                "{\"root_run_id\":\"root-skill\"}"));
        when(mapper.findById("root-skill")).thenReturn(run("root-skill",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}"));
        SearchTools tools = searchTools(mapper);
        prepareContext("child-run", List.of("announcement"));

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        assertTrue(prepared.request().getSkipRagPrefetch());
        assertTrue(prepared.request().getRagPrefetchDocTypesList().isEmpty());
    }

    @Test
    void legacyRunWithoutFormExperimentKeepsOldBehavior() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("legacy-run")).thenReturn(run("legacy-run", "{}"));
        SearchTools tools = searchTools(mapper);
        prepareContext("legacy-run", List.of("announcement"));
        AgentContext.setWebSearchConfig(new AgentContext.WebSearchConfig("", "", null, false, null));

        SearchTools.PreparedSearchArguments fromArgument = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);
        assertFalse(fromArgument.request().getSkipRagPrefetch());
        assertTrue(fromArgument.request().getRagPrefetchDocTypesList().contains("announcement"));

        SearchTools.PreparedSearchArguments fromRunConfig = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);
        AgentContext.setWebSearchConfig(new AgentContext.WebSearchConfig("", "", null, true, null));
        fromRunConfig = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);
        assertTrue(fromRunConfig.request().getSkipRagPrefetch());
        assertTrue(fromRunConfig.request().getRagPrefetchDocTypesList().isEmpty());
    }

    @Test
    void legacyAllToolsFormKeepsOldBehavior() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("legacy-form")).thenReturn(run("legacy-form",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}"));
        SearchTools tools = searchTools(mapper);
        prepareContext("legacy-form", List.of("announcement"));

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        assertFalse(prepared.request().getSkipRagPrefetch());
        assertTrue(prepared.request().getRagPrefetchDocTypesList().contains("announcement"));
    }

    @Test
    void unreadableRunOrMissingMapperFallsBackToLegacyBehavior() {
        prepareContext("bad-run", List.of("announcement"));

        SearchTools noMapper = new SearchTools(objectMapper);
        assertFalse(noMapper.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());

        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("bad-run")).thenReturn(run("bad-run", "not-json"));
        SearchTools malformedExt = searchTools(mapper);
        assertFalse(malformedExt.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());

        AgentRunMapper missingRunMapper = mock(AgentRunMapper.class);
        when(missingRunMapper.findById("bad-run")).thenReturn(null);
        SearchTools missingRun = searchTools(missingRunMapper);
        assertFalse(missingRun.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());

        AgentRunMapper missingAppliedMapper = mock(AgentRunMapper.class);
        when(missingAppliedMapper.findById("bad-run")).thenReturn(run("bad-run",
                "{\"form_experiment\":{\"applied\":{}}}"));
        SearchTools missingApplied = searchTools(missingAppliedMapper);
        assertFalse(missingApplied.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());

        AgentRunMapper failingMapper = mock(AgentRunMapper.class);
        when(failingMapper.findById("bad-run")).thenThrow(new IllegalStateException("db unavailable"));
        SearchTools failingLookup = searchTools(failingMapper);
        assertFalse(failingLookup.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());

        AgentContext.setRunId("");
        SearchTools emptyRun = searchTools(mapper);
        assertFalse(emptyRun.prepareArguments("query", null, null, null, false, false, null, null, 5)
                .request().getSkipRagPrefetch());
    }

    private static SearchTools searchTools(AgentRunMapper mapper) {
        SearchTools tools = new SearchTools(new ObjectMapper());
        ReflectionTestUtils.setField(tools, "agentRunMapper", mapper);
        return tools;
    }

    private static void prepareContext(String runId, List<String> retrievalSources) {
        AgentContext.setRunId(runId);
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(retrievalSources);
    }

    private static AgentRun run(String runId, String ext) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setExt(ext);
        return run;
    }
}
