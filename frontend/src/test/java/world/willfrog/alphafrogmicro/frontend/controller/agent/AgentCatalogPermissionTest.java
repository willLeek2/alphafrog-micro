package world.willfrog.alphafrogmicro.frontend.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentModelMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentToolMessage;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentModelsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentModelsResponse;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentToolsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentToolsResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentModelResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentToolResponse;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentCatalogPermissionTest {

    private AgentDubboService agentDubboService;
    private AuthService authService;
    private Authentication authentication;
    private UserCapabilityResolver resolver;

    @BeforeEach
    void setUp() {
        agentDubboService = mock(AgentDubboService.class);
        authService = mock(AuthService.class);
        authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("user");
        resolver = liveResolver();
        when(agentDubboService.listTools(any(ListAgentToolsRequest.class))).thenReturn(allTools());
        when(agentDubboService.listModels(any(ListAgentModelsRequest.class))).thenReturn(allModels());
    }

    @Test
    void toolsForGeneralResearchHideQueryMarketDb() {
        stubUser("general_research");
        Set<String> names = toolNames(toolsController().tools(authentication).getData());
        assertFalse(names.contains("queryMarketDb"));
        assertTrue(names.contains("executePython"));
        assertTrue(names.contains("searchWeb"));
    }

    @Test
    void toolsForInfoCollectionHideExecutePython() {
        stubUser("info_collection");
        Set<String> names = toolNames(toolsController().tools(authentication).getData());
        assertFalse(names.contains("executePython"));
        assertFalse(names.contains("queryMarketDb"));
        assertTrue(names.contains("searchWeb"));
    }

    @Test
    void toolsForStrategyBacktestShowQueryMarketDb() {
        stubUser("strategy_backtest");
        Set<String> names = toolNames(toolsController().tools(authentication).getData());
        assertTrue(names.contains("queryMarketDb"));
        assertTrue(names.contains("executePython"));
    }

    @Test
    void modelsClearValidProvidersWhenCustomProviderDisallowed() {
        stubUser("general_research");
        AgentConfigController controller = configController();
        var response = controller.models(authentication);
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<AgentModelResponse> models = response.getData().models();
        assertEquals(List.of("gpt-5"), models.stream().map(AgentModelResponse::id).toList());
        assertTrue(models.stream().allMatch(model -> model.validProviders().isEmpty()));
    }

    @Test
    void modelsForGeneralResearchHideAdvancedTier() {
        stubUser("general_research");
        List<AgentModelResponse> models = configController().models(authentication).getData().models();
        assertFalse(models.stream().anyMatch(model -> "o3".equals(model.id())));
    }

    @Test
    void searchSourcesKeepExternalInfoAliasForGeneralResearch() {
        stubUser("general_research");
        var response = configController().searchSources(authentication);
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertFalse(response.getData().isEmpty());
    }

    @Test
    void retrievalSourcesEmptyWhenRagClosed() {
        stubUser("general_research");
        UserCapabilityResolver closed = new UserCapabilityResolver(
                new ObjectMapper(), mockProvider(), false, "");
        AgentConfigController controller = new AgentConfigController(new AgentAuthSupport(authService), closed);
        ReflectionTestUtils.setField(controller, "agentDubboServiceLangchain", agentDubboService);
        var response = controller.retrievalSources(authentication);
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertTrue(response.getData().isEmpty());
    }

    @Test
    void modelsKeepValidProvidersForInternalAdmin() {
        User admin = new User();
        admin.setUserId(7L);
        admin.setUserType(1127);
        when(authService.getUserByUsername("user")).thenReturn(admin);
        List<AgentModelResponse> models = configController().models(authentication).getData().models();
        assertEquals(List.of("openrouter"), models.get(0).validProviders());
    }

    private AgentToolsController toolsController() {
        AgentToolsController controller = new AgentToolsController(new AgentAuthSupport(authService), resolver);
        ReflectionTestUtils.setField(controller, "agentDubboServiceLangchain", agentDubboService);
        return controller;
    }

    private AgentConfigController configController() {
        AgentConfigController controller = new AgentConfigController(new AgentAuthSupport(authService), resolver);
        ReflectionTestUtils.setField(controller, "agentDubboServiceLangchain", agentDubboService);
        return controller;
    }

    private void stubUser(String roleKey) {
        User user = new User();
        user.setUserId(99L);
        user.setUserType(1);
        user.setRoleKey(roleKey);
        when(authService.getUserByUsername("user")).thenReturn(user);
    }

    private static Set<String> toolNames(List<AgentToolResponse> tools) {
        return tools.stream().map(AgentToolResponse::name).collect(Collectors.toSet());
    }

    private static ListAgentToolsResponse allTools() {
        return ListAgentToolsResponse.newBuilder()
                .addItems(tool("queryMarketDb"))
                .addItems(tool("executePython"))
                .addItems(tool("searchWeb"))
                .build();
    }

    private static AgentToolMessage tool(String name) {
        return AgentToolMessage.newBuilder().setName(name).setDescription(name).setParametersJson("{}").build();
    }

    private static ListAgentModelsResponse allModels() {
        return ListAgentModelsResponse.newBuilder()
                .addModels(AgentModelMessage.newBuilder()
                        .setId("gpt-5")
                        .setDisplayName("GPT-5")
                        .setEndpoint("openrouter")
                        .setCompositeId("gpt-5@openrouter")
                        .setBaseRate(1.0D)
                        .addFeatures("standard")
                        .addValidProviders("openrouter")
                        .build())
                .addModels(AgentModelMessage.newBuilder()
                        .setId("o3")
                        .setDisplayName("o3")
                        .setEndpoint("openrouter")
                        .setCompositeId("o3@openrouter")
                        .setBaseRate(1.0D)
                        .addFeatures("advanced")
                        .addValidProviders("openrouter")
                        .build())
                .build();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ConfigProfileService> mockProvider() {
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static UserCapabilityResolver liveResolver() {
        return new UserCapabilityResolver(new ObjectMapper(), mockProvider(), true, "");
    }
}
