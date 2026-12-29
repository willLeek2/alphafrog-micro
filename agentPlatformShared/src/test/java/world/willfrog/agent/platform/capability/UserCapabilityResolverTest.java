package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserCapabilityResolverTest {

    private UserCapabilityResolver resolver;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        resolver = new UserCapabilityResolver(new ObjectMapper(), provider, true, "");
    }

    @Test
    void knownRoleKeysIncludePresetRoles() {
        assertTrue(resolver.isKnownRoleKey("general_research"));
        assertTrue(resolver.isKnownRoleKey("strategy_backtest"));
        assertFalse(resolver.isKnownRoleKey("not_a_role"));
        assertTrue(resolver.knownRoleKeys().contains("periodic_indicator"));
    }

    @Test
    void defaultUserIsGeneralResearchAndHidesMarketDb() {
        User user = new User();
        user.setUserId(1L);
        UserCapabilities caps = resolver.resolve(user);
        assertEquals("general_research", caps.roleKey());
        assertEquals(ObservabilityTier.BASIC, caps.observabilityTier());
        assertFalse(caps.allowsTool("queryMarketDb"));
        assertFalse(caps.allowsTool("exportMarketHistory"));
        assertFalse(caps.allowsTool("getPortfolioSiloSnapshot"));
        assertEquals(0, caps.budgetFor("exportMarketHistory"));
        assertEquals(0, caps.budgetFor("getPortfolioSiloSnapshot"));
        assertTrue(caps.allowsTool("executePython"));
        assertTrue(caps.allowsTool("searchWeb"));
        assertEquals(10, caps.budgetFor("searchWeb"));
        assertTrue(caps.allowsTool("getUsMarketNews"));
        assertEquals(50, caps.budgetFor("getUsMarketNews"));
        assertTrue(caps.allowedTools().contains("getUsMarketNews"));
        assertFalse(caps.allowCustomProvider());
        assertFalse(caps.allowDebugMode());
    }

    @Test
    void adminUserTypeMapsToInternalAdmin() {
        User user = new User();
        user.setUserId(2L);
        user.setUserType(1127);
        user.setRoleKey("general_research");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals("internal_admin", caps.roleKey());
        assertEquals(ObservabilityTier.ADMIN, caps.observabilityTier());
        assertTrue(caps.allowsTool("queryMarketDb"));
        assertEquals(100, caps.budgetFor("queryMarketDb"));
        assertTrue(caps.allowsTool("exportMarketHistory"));
        assertEquals(5, caps.budgetFor("exportMarketHistory"));
        assertEquals(10, caps.budgetFor("getPortfolioSiloSnapshot"));
        assertTrue(caps.allowDebugMode());
        assertTrue(caps.allowCustomProvider());
        assertTrue(caps.allowAdminDiagnostics());
        assertTrue(caps.allowAdminWrite());
        assertEquals(RoleCapabilityDefaults.ALL_ADMIN_CONSOLE_SECTIONS, caps.adminConsoleSections());
    }

    @Test
    void adminReadonlyRoleSplitsWriteAndSectionsWhileKeepingAdminIdentity() {
        User user = new User();
        user.setUserId(3L);
        user.setUserType(1127);
        user.setRoleKey("internal_admin_readonly");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals("internal_admin_readonly", caps.roleKey());
        assertEquals(ObservabilityTier.ADMIN, caps.observabilityTier());
        assertFalse(caps.allowAdminWrite());
        assertEquals(RoleCapabilityDefaults.READONLY_ADMIN_CONSOLE_SECTIONS, caps.adminConsoleSections());
        assertTrue(caps.allowsTool("exportMarketHistory"));
        assertEquals(5, caps.budgetFor("exportMarketHistory"));
        assertEquals(10, caps.budgetFor("getPortfolioSiloSnapshot"));
    }

    @Test
    void permissionOverridesDoNotChangeAdminConsoleFields() {
        User user = new User();
        user.setUserId(4L);
        user.setUserType(1127);
        user.setRoleKey("internal_admin_readonly");
        user.setPermissionOverridesJson(
                "{\"allowAdminWrite\":true,\"adminConsoleSections\":[\"ops_overview\"]}");
        UserCapabilities caps = resolver.resolve(user);
        assertFalse(caps.allowAdminWrite());
        assertEquals(RoleCapabilityDefaults.READONLY_ADMIN_CONSOLE_SECTIONS, caps.adminConsoleSections());
    }

    @Test
    void strategyBacktestOpensMarketDbAndRaisesDailyBudget() {
        User user = new User();
        user.setRoleKey("strategy_backtest");
        UserCapabilities caps = resolver.resolve(user);
        assertTrue(caps.allowsTool("queryMarketDb"));
        assertEquals(50, caps.budgetFor("queryMarketDb"));
        assertEquals(5, caps.budgetFor("exportMarketHistory"));
        assertEquals(10, caps.budgetFor("getPortfolioSiloSnapshot"));
        assertTrue(caps.allowsTool("exportMarketHistory"));
        assertEquals(100, caps.budgetFor("getStockDaily"));
        assertEquals(80, caps.budgetFor("queryDataset"));
        assertEquals(ObservabilityTier.STANDARD, caps.observabilityTier());
        assertTrue(caps.allowedModelTiers().contains("advanced"));
    }

    @Test
    void infoCollectionHidesPythonAndRaisesSearch() {
        User user = new User();
        user.setRoleKey("info_collection");
        UserCapabilities caps = resolver.resolve(user);
        assertFalse(caps.allowsTool("executePython"));
        assertFalse(caps.allowsTool("queryMarketDb"));
        assertFalse(caps.allowsTool("exportMarketHistory"));
        assertFalse(caps.allowsTool("getPortfolioSiloSnapshot"));
        assertFalse(caps.allowsTool("spawnSubAgent"));
        assertEquals(30, caps.budgetFor("searchWeb"));
        assertTrue(caps.allowsTool("getUsMarketNews"));
        assertEquals(30, caps.budgetFor("getUsMarketNews"));
    }

    @Test
    void periodicIndicatorHidesSearchWeb() {
        User user = new User();
        user.setRoleKey("periodic_indicator");
        UserCapabilities caps = resolver.resolve(user);
        assertTrue(caps.allowsTool("queryMarketDb"));
        assertFalse(caps.allowsTool("searchWeb"));
        assertTrue(caps.allowsTool("executePython"));
        assertFalse(caps.allowsTool("exportMarketHistory"));
        assertFalse(caps.allowsTool("getPortfolioSiloSnapshot"));
    }

    @Test
    void chartVisualizationHidesExportAndSnapshot() {
        User user = new User();
        user.setRoleKey("chart_visualization");
        UserCapabilities caps = resolver.resolve(user);
        assertFalse(caps.allowsTool("exportMarketHistory"));
        assertFalse(caps.allowsTool("getPortfolioSiloSnapshot"));
        assertEquals(0, caps.budgetFor("exportMarketHistory"));
    }

    @Test
    void accountOverrideWinsOverRole() {
        User user = new User();
        user.setRoleKey("general_research");
        user.setPermissionOverridesJson("{\"toolCallBudgets\":{\"searchWeb\":2},\"observabilityTier\":\"extended\"}");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals(2, caps.budgetFor("searchWeb"));
        assertEquals(ObservabilityTier.EXTENDED, caps.observabilityTier());
        assertFalse(caps.allowAdminDiagnostics());
    }

    @Test
    void raisingObservabilityDoesNotGrantDebug() {
        User user = new User();
        user.setRoleKey("general_research");
        user.setPermissionOverridesJson("{\"observabilityTier\":\"admin\"}");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals(ObservabilityTier.ADMIN, caps.observabilityTier());
        assertFalse(caps.allowDebugMode());
        assertFalse(caps.allowCustomProvider());
    }

    @Test
    void ragClosedRemovesRetrievalTools() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        UserCapabilityResolver closed = new UserCapabilityResolver(new ObjectMapper(), provider, false, "");
        User user = new User();
        user.setUserId(9L);
        UserCapabilities caps = closed.resolve(user);
        assertFalse(caps.allowsTool("ragSearch"));
        assertFalse(caps.allowsTool("loadDocument"));
        assertTrue(caps.allowedRetrievalSources().isEmpty());
    }

    @Test
    void ragOpenIsReReadFromMemoryConfigWithoutRebuildingResolver() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSettings settings = new RagFeatureSettings(new ObjectMapper(), environment, memory);
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        UserCapabilityResolver live = new UserCapabilityResolver(new ObjectMapper(), provider, settings);
        User user = new User();
        user.setUserId(77L);

        UserCapabilities closed = live.resolve(user);
        assertFalse(closed.allowsTool("ragSearch"));
        assertFalse(closed.allowsTool("loadDocument"));
        assertTrue(closed.allowedRetrievalSources().isEmpty());
        assertEquals(List.of("external_info"), closed.allowedSearchSources());
        assertFalse(live.isRagOpenFor(user));
        assertFalse(live.isRagOpenFor(null));

        memory.put("agent-llm.json",
                "{\"alphafrog\":{\"rag\":{\"feature-enabled\":false,\"allowlist-user-ids\":[77]}}}"
                        .getBytes(StandardCharsets.UTF_8));
        UserCapabilities allowlisted = live.resolve(user);
        assertTrue(allowlisted.allowsTool("ragSearch"));
        assertTrue(allowlisted.allowsTool("loadDocument"));
        assertEquals(List.of("announcement", "research_report"), allowlisted.allowedRetrievalSources());
        assertTrue(live.isRagOpenFor(user));

        User other = new User();
        other.setUserId(88L);
        assertFalse(live.isRagOpenFor(other));

        memory.put("agent-llm.json",
                "{\"alphafrog\":{\"rag\":{\"feature-enabled\":true,\"allowlist-user-ids\":[]}}}"
                        .getBytes(StandardCharsets.UTF_8));
        UserCapabilities opened = live.resolve(other);
        assertTrue(opened.allowsTool("ragSearch"));
        assertEquals(List.of("announcement", "research_report"), opened.allowedRetrievalSources());
    }

    @Test
    void permissionOverridesCanNarrowSources() {
        User user = new User();
        user.setRoleKey("general_research");
        user.setPermissionOverridesJson(
                "{\"allowedSearchSources\":[\"external_info\"],\"allowedRetrievalSources\":[\"announcement\"]}");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals(List.of("external_info"), caps.allowedSearchSources());
        assertEquals(List.of("announcement"), caps.allowedRetrievalSources());
        assertTrue(caps.allowsTool("ragSearch"));
    }

    @Test
    void publicMapContainsRequiredKeys() {
        User user = new User();
        user.setRoleKey("strategy_backtest");
        Map<String, Object> data = resolver.resolve(user).toPublicMap();
        assertEquals("strategy_backtest", data.get("roleKey"));
        assertTrue(((Map<?, ?>) data.get("toolCallBudgets")).containsKey("queryMarketDb"));
        assertEquals(false, data.get("allowCustomProvider"));
        assertTrue(data.containsKey("adminConsoleSections"));
        assertTrue(data.containsKey("allowAdminWrite"));
    }

    @Test
    void runExtSnapshotOmitsAdminConsoleFields() {
        User user = new User();
        user.setUserType(1127);
        user.setRoleKey("internal_admin");
        Map<String, Object> snapshot = resolver.resolve(user).toRunExtSnapshot();
        assertFalse(snapshot.containsKey("adminConsoleSections"));
        assertFalse(snapshot.containsKey("allowAdminWrite"));
        assertFalse(snapshot.containsKey("admin_console_sections"));
        assertFalse(snapshot.containsKey("allow_admin_write"));
    }
}
