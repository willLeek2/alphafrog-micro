package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link AgentPromptService} dataFreshness snapshot and versioned text entry.
 */
@ExtendWith(MockitoExtension.class)
class AgentPromptServiceTest {

    @Mock
    private AgentLlmLocalConfigLoader localConfigLoader;
    @Mock
    private AgentLlmProperties properties;

    private AgentPromptService service;

    @BeforeEach
    void setUp() {
        AgentLlmProperties.Prompts prompts = new AgentLlmProperties.Prompts();
        lenient().when(properties.getPrompts()).thenReturn(prompts);
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        lenient().when(properties.getRuntime()).thenReturn(runtime);
        lenient().when(localConfigLoader.current()).thenReturn(Optional.empty());

        service = new AgentPromptService(properties, localConfigLoader);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void snapshotDataFreshness_shouldMergeLocalOverridesBase() {
        AgentLlmProperties.DataFreshness base = freshness("2018-01-01", "2025-12-31-base", "2025-12-31", "base");
        AgentLlmProperties.DataFreshness local = freshness(null, "2026-06-24-local", null, null);
        AgentLlmProperties full = new AgentLlmProperties();
        full.setDataFreshness(local);

        when(properties.getDataFreshness()).thenReturn(base);
        when(localConfigLoader.current()).thenReturn(Optional.of(full));

        AgentLlmProperties.DataFreshness snap = service.snapshotDataFreshness();
        assertNotNull(snap);
        assertEquals("2026-06-24-local", snap.getEndDate());
        assertEquals("2018-01-01", snap.getStartDate());
    }

    @Test
    void snapshotPromptSelection_shouldFreezeDefaultVersionAndDigests() {
        PromptRunSelection selection = service.snapshotPromptSelection("run-1", "user-1", "{}");

        assertEquals(PromptRunSelection.SCHEMA_VERSION, selection.schemaVersion());
        assertEquals("default-v1", selection.bundleVersion());
        assertEquals("control", selection.variant());
        assertFalse(selection.bundleDigest().isBlank());
        assertFalse(selection.capabilityCatalogDigest().isBlank());
        assertEquals(LocalDate.now(), selection.referenceDate());
        assertDoesNotThrow(() -> service.validatePromptSelection(selection));
    }

    @Test
    void bundleDigest_shouldCoverFollowUpSummaryAuthority() {
        String resource = "prompts/agent/follow_up_summary_system.txt";
        PromptAuthority baseline = PromptAuthority.forTesting(PromptBatchBodies::loadResource);
        PromptAuthority changed = PromptAuthority.forTesting(path -> resource.equals(path)
                ? PromptBatchBodies.loadResource(path) + "\n测试漂移"
                : PromptBatchBodies.loadResource(path));

        assertNotEquals(baseline.bundleDigest(), changed.bundleDigest(),
                "follow-up 摘要正文变化必须改变 Prompt bundle digest");
    }

    @Test
    void promptRendering_shouldUseRootReferenceDate() {
        VersionedModelTestFixture fixture = new VersionedModelTestFixture();
        when(fixture.root().referenceDate()).thenReturn(LocalDate.of(2025, 2, 3));
        AgentPromptService versioned = fixture.promptService(properties, localConfigLoader);

        assertEquals("今天是2025年02月03日。", versioned.dynamicContextPrefixText().text());
        assertTrue(versioned.reactSystemPromptText().text().startsWith("当前时间：2025年02月03日"));
    }

    @Test
    void promptRendering_shouldFailWhenTextReaderMissing() {
        assertThrows(ModelSendBlockedException.class, () -> service.reactSystemPromptText());
    }

    @Test
    void financeMethodResolverTemplate_shouldReadSelectedVersion() {
        VersionedModelTestFixture fixture = new VersionedModelTestFixture();
        fixture.put("financeMethodResolverSystemPrompt", "direct resolver template {{RESOLVER_CATALOG}}",
                "RESOLVER_CATALOG");
        AgentPromptService versioned = fixture.promptService(properties, localConfigLoader);

        assertEquals("direct resolver template {{RESOLVER_CATALOG}}",
                versioned.financeMethodResolverSystemPromptVersion().body());
        assertEquals("direct resolver template catalog",
                versioned.financeMethodResolverSystemPromptText("catalog").text());
    }

    @Test
    void financeMethodResolverTemplate_shouldUseBatchAuthorityWhenUnset() {
        VersionedModelTestFixture fixture = new VersionedModelTestFixture();
        AgentPromptService versioned = fixture.promptService(properties, localConfigLoader);
        String template = versioned.financeMethodResolverSystemPromptVersion().body();

        assertFalse(template.isBlank());
        assertTrue(template.contains("{{RESOLVER_CATALOG}}"));
    }

    @Test
    void authority_shouldFailWhenRequiredResourceBlank() {
        PromptAuthority missingGlobal = PromptAuthority.forTesting(path ->
                "prompts/agent/agent_run_system.txt".equals(path) ? "" : PromptBatchBodies.loadResource(path));

        PromptConfigurationException error = assertThrows(
                PromptConfigurationException.class, missingGlobal::prompts);

        assertTrue(error.getMessage().startsWith(
                "PROMPT_CONFIGURATION_INVALID[authority_missing_or_blank]"));
        assertFalse(error.getMessage().contains("当前时间"), "空正文不能被时间前缀掩盖");
    }

    @Test
    void authority_shouldRejectUnresolvedFileReference() {
        PromptAuthority unresolvedGlobal = PromptAuthority.forTesting(path ->
                "prompts/agent/agent_run_system.txt".equals(path)
                        ? "file:prompts/agent/agent_run_system.txt"
                        : PromptBatchBodies.loadResource(path));

        PromptConfigurationException error = assertThrows(
                PromptConfigurationException.class, unresolvedGlobal::prompts);

        assertTrue(error.getMessage().startsWith(
                "PROMPT_CONFIGURATION_INVALID[authority_unresolved_file_reference]"));
    }

    private static AgentLlmProperties.DataFreshness freshness(String start, String end, String asOf, String desc) {
        AgentLlmProperties.DataFreshness f = new AgentLlmProperties.DataFreshness();
        f.setStartDate(start);
        f.setEndDate(end);
        f.setAsOfDate(asOf);
        f.setDescription(desc);
        return f;
    }
}
