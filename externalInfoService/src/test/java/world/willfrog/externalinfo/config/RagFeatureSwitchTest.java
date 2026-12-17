package world.willfrog.externalinfo.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 移植自共享平台库 RagFeatureSettingsTest 的等价用例：
 * 证明本服务侧的键匹配、读取优先级与白名单解析语义和 RagFeatureSettings 一致。
 */
class RagFeatureSwitchTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void memoryConfigIsReadLiveWhenBytesChange() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": ["101", "102"]}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("101"));
        assertFalse(settings.isOpenFor("103"));

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": true, "allowlist-user-ids": []}}
                }
                """));

        assertTrue(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("999"));

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": "102,103"}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("102"));
        assertTrue(settings.isOpenFor("103"));
        assertFalse(settings.isOpenFor("101"));
    }

    @Test
    void flatDottedKeysAndCamelLeavesAreSupported() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);

        memory.put(RagFeatureSwitch.DATA_ID_SEARCH_LLM, json("""
                {
                  "alphafrog.rag.feature-enabled": "true",
                  "alphafrog.rag.allowlist-user-ids": "7, 8"
                }
                """));

        assertTrue(settings.isFeatureEnabled());
        assertEquals(Set.of("7", "8"), settings.allowlistUserIds());

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"featureEnabled": false, "allowlistUserIds": ["9"]}}
                }
                """));

        assertFalse(settings.isFeatureEnabled());
        assertEquals(Set.of("9"), settings.allowlistUserIds());
    }

    @Test
    void memoryTakesPrecedenceOverEnvironmentAndDefaults() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        when(environment.getProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED)).thenReturn("true");
        when(environment.getProperty(RagFeatureSwitch.KEY_ALLOWLIST)).thenReturn("55");
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);

        assertTrue(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("55"));

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"feature-enabled": false, "allowlist-user-ids": "66"}}}
                """));
        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("66"));
        assertFalse(settings.isOpenFor("55"));

        when(environment.getProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED)).thenReturn(null);
        when(environment.getProperty(RagFeatureSwitch.KEY_ALLOWLIST)).thenReturn(null);
        memory.remove(RagFeatureSwitch.DATA_ID_AGENT_LLM);

        assertFalse(settings.isFeatureEnabled());
        assertFalse(settings.isOpenFor("66"));
    }

    @Test
    void legacyWhitelistKeyIsStillRead() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);
        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"whitelist-user-ids": "42"}}}
                """));

        assertFalse(settings.isFeatureEnabled());
        assertTrue(settings.isOpenFor("42"));
    }

    @Test
    void springContextCanInstantiateBeanWithAutowiredConstructor() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.registerBean(Environment.class, StandardEnvironment::new);
            context.registerBean(NacosMemoryConfigs.class, NacosMemoryConfigs::new);
            context.register(RagFeatureSwitch.class);
            context.refresh();
            RagFeatureSwitch settings = context.getBean(RagFeatureSwitch.class);
            assertFalse(settings.isFeatureEnabled());
            assertTrue(settings.isFullyClosed());
        }
    }

    @Test
    void explicitEmptyValuesDoNotFallBackToLegacyOrEnvironment() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        when(environment.getProperty(RagFeatureSwitch.KEY_ALLOWLIST)).thenReturn("55");
        when(environment.getProperty(RagFeatureSwitch.LEGACY_KEY_WHITELIST)).thenReturn("42");
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"allowlist-user-ids": []}}}
                """));
        assertTrue(settings.allowlistUserIds().isEmpty());

        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"allowlist-user-ids": "[]"}}}
                """));
        assertTrue(settings.allowlistUserIds().isEmpty());

        // 新键显式为空时不再回落旧键与环境变量
        assertFalse(settings.isOpenFor("55"));
        assertFalse(settings.isOpenFor("42"));

        // 新键不存在时仍回落旧键
        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {"alphafrog": {"rag": {"whitelist-user-ids": "42"}}}
                """));
        assertTrue(settings.isOpenFor("42"));
    }

    @Test
    void snakeCaseLeafAliasesAreSupported() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        Environment environment = mock(Environment.class);
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);
        memory.put(RagFeatureSwitch.DATA_ID_AGENT_LLM, json("""
                {
                  "alphafrog": {"rag": {"feature_enabled": true, "allowlist_user_ids": ["11", "12"]}}
                }
                """));

        assertTrue(settings.isFeatureEnabled());
        assertEquals(Set.of("11", "12"), settings.allowlistUserIds());
    }

    @Test
    void fullyClosedAndOpenForSemantics() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        MockEnvironment environment = new MockEnvironment();
        RagFeatureSwitch settings = new RagFeatureSwitch(objectMapper, environment, memory);

        // 默认：开关关闭且白名单为空 → 完全关闭，任何账号都不开放
        assertTrue(settings.isFullyClosed());
        assertFalse(settings.isOpenFor("1"));
        assertFalse(settings.isOpenFor(null));
        assertFalse(settings.isOpenFor("  "));

        // 只配白名单：不完全关闭，白名单账号开放，其他账号不开放
        environment.setProperty(RagFeatureSwitch.KEY_ALLOWLIST, "5");
        assertFalse(settings.isFullyClosed());
        assertTrue(settings.isOpenFor("5"));
        assertFalse(settings.isOpenFor("6"));

        // 总开关打开：所有账号都开放
        environment.setProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED, "true");
        assertTrue(settings.isOpenFor("6"));
    }

    private byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
