package world.willfrog.externalinfo.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSearchChannelSettingsTest {

    @Test
    void shouldDefaultToExternalInfoWhenNothingConfigured() {
        MockEnvironment environment = new MockEnvironment();
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, memory);

        assertEquals(List.of("external_info"), settings.allowedProviders());
        assertTrue(settings.isProviderAllowed("external_info"));
        assertFalse(settings.isProviderAllowed("other"));
    }

    @Test
    void shouldReadCommaSeparatedAndJsonArrayFromEnvironment() {
        MockEnvironment env1 = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "external_info, other");
        WebSearchChannelSettings settings1 = new WebSearchChannelSettings(
                new ObjectMapper(), env1, new NacosMemoryConfigs());
        assertEquals(List.of("external_info", "other"), settings1.allowedProviders());

        MockEnvironment env2 = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "[\"other\"]");
        WebSearchChannelSettings settings2 = new WebSearchChannelSettings(
                new ObjectMapper(), env2, new NacosMemoryConfigs());
        assertEquals(List.of("other"), settings2.allowedProviders());
        assertFalse(settings2.isProviderAllowed("external_info"));
    }

    @Test
    void shouldReadNestedFlatAndCamelCaseFromMemoryAndPreferAgentLlm() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put(WebSearchChannelSettings.DATA_ID_SEARCH_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"from-search\"]}}}}"));
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"webSearch\":{\"allowedProviders\":[\"nested-value\"]}}}}"));
        MockEnvironment environment = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "env-value");
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, memory);

        assertEquals(List.of("nested-value"), settings.allowedProviders());

        // 顶层完整点号字符串作为键也能识别
        NacosMemoryConfigs flatMemory = new NacosMemoryConfigs();
        flatMemory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent.channels.web-search.allowed-providers\":\"external_info,other\"}"));
        WebSearchChannelSettings flatSettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, flatMemory);
        assertEquals(List.of("external_info", "other"), flatSettings.allowedProviders());

        // 显式空数组表示不允许任何渠道，不再回落到环境变量
        NacosMemoryConfigs emptyMemory = new NacosMemoryConfigs();
        emptyMemory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[]}}}}"));
        WebSearchChannelSettings emptySettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, emptyMemory);
        assertTrue(emptySettings.allowedProviders().isEmpty());
        assertFalse(emptySettings.isProviderAllowed("external_info"));
    }

    @Test
    void shouldTreatExplicitEmptyValuesAsEmptyListWithoutFallback() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "env-value");

        // 文本形式的空数组 "[]" 立即生效为空清单，不被 search-llm.json / 环境变量覆盖
        NacosMemoryConfigs textEmptyArray = new NacosMemoryConfigs();
        textEmptyArray.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":\"[]\"}}}}"));
        textEmptyArray.put(WebSearchChannelSettings.DATA_ID_SEARCH_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"from-search\"]}}}}"));
        WebSearchChannelSettings textEmptyArraySettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, textEmptyArray);
        assertTrue(textEmptyArraySettings.allowedProviders().isEmpty());
        assertFalse(textEmptyArraySettings.isProviderAllowed("external_info"));
        assertFalse(textEmptyArraySettings.isProviderAllowed("from-search"));

        // 空字符串同样立即生效为空清单
        NacosMemoryConfigs blankText = new NacosMemoryConfigs();
        blankText.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":\"\"}}}}"));
        WebSearchChannelSettings blankTextSettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, blankText);
        assertTrue(blankTextSettings.allowedProviders().isEmpty());
        assertFalse(blankTextSettings.isProviderAllowed("external_info"));

        // 环境变量显式设置为空字符串或 "[]" 时也立即生效为空清单，不回落默认值
        MockEnvironment blankEnv = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "");
        WebSearchChannelSettings blankEnvSettings = new WebSearchChannelSettings(
                new ObjectMapper(), blankEnv, new NacosMemoryConfigs());
        assertTrue(blankEnvSettings.allowedProviders().isEmpty());
        assertFalse(blankEnvSettings.isProviderAllowed("external_info"));

        MockEnvironment emptyArrayEnv = new MockEnvironment()
                .withProperty(WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "[]");
        WebSearchChannelSettings emptyArrayEnvSettings = new WebSearchChannelSettings(
                new ObjectMapper(), emptyArrayEnv, new NacosMemoryConfigs());
        assertTrue(emptyArrayEnvSettings.allowedProviders().isEmpty());
        assertFalse(emptyArrayEnvSettings.isProviderAllowed("external_info"));
    }

    @Test
    void shouldMatchNestedParentSegmentsInSnakeCaseAndMixedCase() {
        MockEnvironment environment = new MockEnvironment();
        NacosMemoryConfigs snakeParent = new NacosMemoryConfigs();
        snakeParent.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web_search\":{\"allowed_providers\":[\"snake-value\"]}}}}"));
        WebSearchChannelSettings snakeSettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, snakeParent);
        assertEquals(List.of("snake-value"), snakeSettings.allowedProviders());

        NacosMemoryConfigs mixedCaseParent = new NacosMemoryConfigs();
        mixedCaseParent.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"Agent\":{\"Channels\":{\"WebSearch\":{\"allowedProviders\":[\"case-value\"]}}}}"));
        WebSearchChannelSettings caseSettings = new WebSearchChannelSettings(
                new ObjectMapper(), environment, mixedCaseParent);
        assertEquals(List.of("case-value"), caseSettings.allowedProviders());
    }

    @Test
    void shouldPickUpHotUpdateWithoutRebuilding() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"other\"]}}}}"));
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), memory);

        assertFalse(settings.isProviderAllowed("external_info"));

        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"external_info\"]}}}}"));

        assertTrue(settings.isProviderAllowed("external_info"));
    }

    private static byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
