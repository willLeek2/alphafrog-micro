package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagFeatureSettingsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void memoryConfigIsReadLiveWhenBytesChange() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": ["101", "102"]}},
                  "agent": {"channels": {"web-search": {"allowed-providers": ["external_info"]}}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(101L));
        assertFalse(settings.isRagOpenFor(103L));
        assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": true, "allowlist-user-ids": []}},
                  "agent": {"channels": {"web-search": {"allowed-providers": ["external_info", "other"]}}}
                }
                """));

        assertTrue(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(999L));
        assertEquals(List.of("external_info", "other"), settings.allowedWebSearchProviders());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": "102,103"}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(102L));
        assertTrue(settings.isRagOpenFor(103L));
        assertFalse(settings.isRagOpenFor(101L));
        assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());
    }

    @Test
    void flatDottedKeysAndCamelLeavesAreSupported() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);

        memory.put(RagFeatureSettings.DATA_ID_SEARCH_LLM, json("""
                {
                  "alphafrog.rag.feature-enabled": "true",
                  "alphafrog.rag.allowlist-user-ids": "7, 8",
                  "agent.channels.web-search.allowed-providers": "external_info"
                }
                """));

        assertTrue(settings.isFeatureEnabled());
        assertEquals(java.util.Set.of("7", "8"), settings.allowlistUserIds());
        assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"featureEnabled": false, "allowlistUserIds": ["9"]}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertEquals(java.util.Set.of("9"), settings.allowlistUserIds());
    }

    @Test
    void memoryTakesPrecedenceOverEnvironmentAndDefaults() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        when(environment.getProperty(RagFeatureSettings.KEY_FEATURE_ENABLED)).thenReturn("true");
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWLIST)).thenReturn("55");
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS)).thenReturn("env_provider");
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);

        assertTrue(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(55L));
        assertEquals(List.of("env_provider"), settings.allowedWebSearchProviders());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": "66"}}}
                """));
        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(66L));
        assertFalse(settings.isRagOpenFor(55L));

        when(environment.getProperty(RagFeatureSettings.KEY_FEATURE_ENABLED)).thenReturn(null);
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWLIST)).thenReturn(null);
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS)).thenReturn(null);
        memory.remove(RagFeatureSettings.DATA_ID_AGENT_LLM);

        assertFalse(settings.isFeatureEnabled());
        assertFalse(settings.isRagOpenFor(66L));
        assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());
    }

    @Test
    void legacyWhitelistKeyIsStillRead() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);
        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"whitelist-user-ids": "42"}}}
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(42L));
    }

    @Test
    void springContextCanInstantiateBeanWithAutowiredConstructor() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.registerBean(Environment.class, () -> new StandardEnvironment());
            context.registerBean(NacosMemoryConfigs.class, () -> new NacosMemoryConfigs());
            context.register(RagFeatureSettings.class);
            context.refresh();
            RagFeatureSettings settings = context.getBean(RagFeatureSettings.class);
            assertFalse(settings.isFeatureEnabled());
            assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());
        }
    }

    @Test
    void explicitEmptyValuesDoNotFallBackToLegacyOrEnvironment() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWLIST)).thenReturn("55");
        when(environment.getProperty(RagFeatureSettings.LEGACY_KEY_WHITELIST)).thenReturn("42");
        when(environment.getProperty(RagFeatureSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS)).thenReturn("env_provider");
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"allowlist-user-ids": []}},
                  "agent": {"channels": {"web-search": {"allowed-providers": []}}}
                }
                """));
        assertTrue(settings.allowlistUserIds().isEmpty());
        assertTrue(settings.allowedWebSearchProviders().isEmpty());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"allowlist-user-ids": "[]"}},
                  "agent": {"channels": {"web-search": {"allowed-providers": "[]"}}}
                }
                """));
        assertTrue(settings.allowlistUserIds().isEmpty());
        assertTrue(settings.allowedWebSearchProviders().isEmpty());

        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"whitelist-user-ids": "42"}}}
                """));
        assertTrue(settings.isRagOpenFor(42L));
    }

    @Test
    void camelCaseNestedPathIsSupported() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSettings settings = new RagFeatureSettings(objectMapper, environment, memory);
        memory.put(RagFeatureSettings.DATA_ID_AGENT_LLM, json("""
                {
                  "agent": {"channels": {"webSearch": {"allowedProviders": ["only_this"]}}}
                }
                """));
        assertEquals(List.of("only_this"), settings.allowedWebSearchProviders());
    }

    @Test
    void fixedSettingsIgnoreEnvironment() {
        RagFeatureSettings settings = RagFeatureSettings.fixed(false, "5");
        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isRagOpenFor(5L));
        assertFalse(settings.isRagOpenFor(6L));
        assertFalse(settings.isRagOpenFor((Long) null));
        assertEquals(List.of("external_info"), settings.allowedWebSearchProviders());

        RagFeatureSettings openAll = RagFeatureSettings.fixed(true, "");
        assertTrue(openAll.isFeatureEnabled());
        assertTrue(openAll.isRagOpenFor(6L));
        assertEquals(List.of("external_info"), openAll.allowedWebSearchProviders());
    }

    private byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
