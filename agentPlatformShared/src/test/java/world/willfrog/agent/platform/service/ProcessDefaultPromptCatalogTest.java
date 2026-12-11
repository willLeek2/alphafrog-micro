package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.RacingClientSettings;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptSetReader;
import world.willfrog.alphafrogmicro.common.racing.RacingTransport;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.GetPromptSetDefaultRequest;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSetDefault;
import world.willfrog.racing.idl.PromptSetDefaultReply;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.RacingError;
import world.willfrog.racing.idl.RacingService;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ProcessDefaultPromptCatalogTest {

    @AfterEach
    void restoreTestingAuthority() {
        ProcessDefaultPromptCatalog.detachForTesting();
        PromptAuthority.installSharedTestingLoader(PromptBatchBodies::loadResource);
        PromptAuthority.shared().clearOverlay();
    }

    @Test
    void refreshNow_shouldLoadDefaultSetMembersIntoSharedAuthority() {
        RacingPromptClient client = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        RacingPromptSetReader reader = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        PromptSetVersionRef version = PromptSetVersionRef.newBuilder()
                .setScope(PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1"))
                .setPromptSetId("set-1").setVersion(3).build();
        when(client.getSetDefault(any(GetPromptSetDefaultRequest.class))).thenReturn(
                PromptSetDefault.newBuilder()
                        .setScope(version.getScope())
                        .setBusinessName("alphafrog.agent")
                        .setVersion(version)
                        .setRevision(2)
                        .build());
        when(reader.readMemberBodies(any(), any())).thenReturn(PromptBatchBodies.members());
        ProcessDefaultPromptCatalog catalog = new ProcessDefaultPromptCatalog(
                client, reader, new RacingClientSettings(completeSettings()::get), null);

        catalog.refreshNow();

        assertTrue(catalog.loaded());
        assertEquals(3, catalog.loadedVersion().getVersion());
        assertEquals(
                PromptBatchBodies.loadResource("prompts/python/execute_python_tool_description.txt")
                        .replaceAll("\n+$", ""),
                ToolDescriptionTexts.require("executePython"));
    }

    @Test
    void refreshNow_shouldMapRacingFailureToPromptSourceMissing() {
        RacingPromptClient client = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        RacingPromptSetReader reader = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        when(client.getSetDefault(any(GetPromptSetDefaultRequest.class)))
                .thenThrow(RacingCallException.failure("UNAVAILABLE", "platform down"));
        ProcessDefaultPromptCatalog catalog = new ProcessDefaultPromptCatalog(
                client, reader, new RacingClientSettings(completeSettings()::get), null);

        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class, catalog::refreshNow);
        assertEquals(ModelSendBlocked.PROMPT_SOURCE_MISSING, failure.code());
    }

    /**
     * 进程默认集合走 {@code GetPromptSetDefault}：只读指针、不带根运行。
     * 需要根运行的运行角色方法（{@code GetPromptSelection} / {@code ResolvePromptSelection}）不能替代。
     * 平台返回 {@code FORBIDDEN} 时，客户端先记成 {@code PROMPT_UNREADABLE}，目录再转成 {@code PROMPT_SOURCE_MISSING}。
     */
    @Test
    void refreshNow_getPromptSetDefaultForbidden_shouldMapToPromptSourceMissingWithoutRuntimeRoot() {
        RacingService service = mock(RacingService.class, withSettings().mockMaker("mock-maker-inline"));
        when(service.getPromptSetDefault(any(GetPromptSetDefaultRequest.class))).thenReturn(
                PromptSetDefaultReply.newBuilder()
                        .setError(RacingError.newBuilder().setCode("FORBIDDEN").setMessage("runtime role denied"))
                        .build());
        RacingClientSettings settings = new RacingClientSettings(completeSettings()::get);
        RacingPromptClient client = new RacingPromptClient(new RacingTransport(service, settings));
        RacingPromptSetReader reader = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        ProcessDefaultPromptCatalog catalog = new ProcessDefaultPromptCatalog(client, reader, settings, null);

        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class, catalog::refreshNow);

        assertEquals(ModelSendBlocked.PROMPT_SOURCE_MISSING, failure.code());
        assertEquals("FORBIDDEN", failure.racingFailure().code());
        assertEquals("平台拒绝默认集合读取", failure.reason());
        ArgumentCaptor<GetPromptSetDefaultRequest> request = ArgumentCaptor.forClass(GetPromptSetDefaultRequest.class);
        verify(service).getPromptSetDefault(request.capture());
        assertFalse(request.getValue().getContext().hasRoot());
        assertEquals("alphafrog.agent", request.getValue().getBusinessName());
    }

    @Test
    void applyOverlay_shouldUseRacingBaseNotPackedJson() {
        RacingPromptClient client = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        RacingPromptSetReader reader = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        PromptSetVersionRef version = PromptSetVersionRef.newBuilder()
                .setScope(PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1"))
                .setPromptSetId("set-1").setVersion(3).build();
        when(client.getSetDefault(any(GetPromptSetDefaultRequest.class))).thenReturn(
                PromptSetDefault.newBuilder()
                        .setScope(version.getScope())
                        .setBusinessName("alphafrog.agent")
                        .setVersion(version)
                        .setRevision(2)
                        .build());
        when(reader.readMemberBodies(any(), any())).thenReturn(PromptBatchBodies.members());
        ProcessDefaultPromptCatalog catalog = new ProcessDefaultPromptCatalog(
                client, reader, new RacingClientSettings(completeSettings()::get), null);
        catalog.refreshNow();
        String base = PromptAuthority.shared().prompts().getAgentRunSystemPrompt();

        PromptAuthority.shared().applyOverlay(Map.of("agentRunSystemPrompt", base + "\n覆盖"), Map.of());

        assertTrue(PromptAuthority.shared().prompts().getAgentRunSystemPrompt().endsWith("覆盖"));
        PromptAuthority.shared().clearOverlay();
        assertEquals(base, PromptAuthority.shared().prompts().getAgentRunSystemPrompt());
    }

    private static Map<String, String> completeSettings() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("RACING_ENVIRONMENT", "beta");
        properties.put("RACING_TARGET_CREATION_ID", "platform-1");
        properties.put("RACING_TARGET_ROUTE_TAG", "main-beta");
        properties.put("RACING_TARGET_DEPLOYMENT_ID", "racing");
        properties.put("RACING_TARGET_GENERATION_ID", "gen-" + "a".repeat(64));
        properties.put("AF_DEPLOYMENT_GENERATION_ID", "gen-" + "a".repeat(64));
        properties.put("RACING_SERVICE_KEY_ID", "key-1");
        properties.put("RACING_SERVICE_TOKEN", "token-1");
        properties.put("AF_LANE_CREATION_ID", "lane-1");
        properties.put("AF_LANE_TAG", "main-beta");
        return properties;
    }
}
