package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;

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
        assertTrue(caps.allowsTool("executePython"));
        assertTrue(caps.allowsTool("searchWeb"));
        assertEquals(10, caps.budgetFor("searchWeb"));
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
        assertTrue(caps.allowDebugMode());
        assertTrue(caps.allowCustomProvider());
        assertTrue(caps.allowAdminDiagnostics());
    }

    @Test
    void strategyBacktestOpensMarketDbAndRaisesDailyBudget() {
        User user = new User();
        user.setRoleKey("strategy_backtest");
        UserCapabilities caps = resolver.resolve(user);
        assertTrue(caps.allowsTool("queryMarketDb"));
        assertEquals(50, caps.budgetFor("queryMarketDb"));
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
        assertFalse(caps.allowsTool("spawnSubAgent"));
        assertEquals(30, caps.budgetFor("searchWeb"));
    }

    @Test
    void periodicIndicatorHidesSearchWeb() {
        User user = new User();
        user.setRoleKey("periodic_indicator");
        UserCapabilities caps = resolver.resolve(user);
        assertTrue(caps.allowsTool("queryMarketDb"));
        assertFalse(caps.allowsTool("searchWeb"));
        assertTrue(caps.allowsTool("executePython"));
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
    void publicMapContainsRequiredKeys() {
        User user = new User();
        user.setRoleKey("strategy_backtest");
        Map<String, Object> data = resolver.resolve(user).toPublicMap();
        assertEquals("strategy_backtest", data.get("roleKey"));
        assertTrue(((Map<?, ?>) data.get("toolCallBudgets")).containsKey("queryMarketDb"));
        assertEquals(false, data.get("allowCustomProvider"));
    }
}
