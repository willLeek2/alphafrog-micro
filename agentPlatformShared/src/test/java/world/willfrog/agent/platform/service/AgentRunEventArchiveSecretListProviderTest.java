package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.config.AgentLlmProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentRunEventArchiveSecretListProviderTest {

    @Mock
    private AgentLlmLocalConfigLoader localConfigLoader;

    @Test
    void mergesBaseLocalAndLegacyAndDropsShortKeys() {
        AgentLlmProperties base = properties("base-endpoint", "base-secret-value");
        AgentLlmProperties local = properties("base-endpoint", "local-secret-value");
        when(localConfigLoader.hotConfigIsAuthoritative()).thenReturn(true);
        when(localConfigLoader.lastReloadFailed()).thenReturn(false);
        when(localConfigLoader.current()).thenReturn(Optional.of(local));
        AgentRunEventArchiveSecretListProvider provider =
                new AgentRunEventArchiveSecretListProvider(base, localConfigLoader, "legacy-secret-value");

        List<String> secrets = provider.listSecrets();

        assertThat(secrets).containsExactly("local-secret-value", "legacy-secret-value");
    }

    @Test
    void emptyConfirmedSourcesReturnEmptyList() {
        AgentLlmProperties base = properties("base-endpoint", "short");
        when(localConfigLoader.hotConfigIsAuthoritative()).thenReturn(true);
        when(localConfigLoader.lastReloadFailed()).thenReturn(false);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        AgentRunEventArchiveSecretListProvider provider =
                new AgentRunEventArchiveSecretListProvider(base, localConfigLoader, "   ");

        assertThat(provider.listSecrets()).isEmpty();
    }

    @Test
    void nacosNotAuthoritativeIsMaskFailed() {
        when(localConfigLoader.hotConfigIsAuthoritative()).thenReturn(false);
        AgentRunEventArchiveSecretListProvider provider =
                new AgentRunEventArchiveSecretListProvider(new AgentLlmProperties(), localConfigLoader, "");

        assertThatThrownBy(provider::listSecrets)
                .isInstanceOf(ArchiveStepFailure.class)
                .extracting(failure -> ((ArchiveStepFailure) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_MASK_FAILED);
    }

    @Test
    void lastReloadFailedIsMaskFailed() {
        when(localConfigLoader.hotConfigIsAuthoritative()).thenReturn(true);
        when(localConfigLoader.lastReloadFailed()).thenReturn(true);
        AgentRunEventArchiveSecretListProvider provider =
                new AgentRunEventArchiveSecretListProvider(new AgentLlmProperties(), localConfigLoader, "");

        assertThatThrownBy(provider::listSecrets)
                .isInstanceOf(ArchiveStepFailure.class)
                .extracting(failure -> ((ArchiveStepFailure) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_MASK_FAILED);
    }

    private static AgentLlmProperties properties(String endpointName, String apiKey) {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Endpoint endpoint = new AgentLlmProperties.Endpoint();
        endpoint.setApiKey(apiKey);
        Map<String, AgentLlmProperties.Endpoint> endpoints = new LinkedHashMap<>();
        endpoints.put(endpointName, endpoint);
        properties.setEndpoints(endpoints);
        return properties;
    }
}
