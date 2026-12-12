package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryDefaultFlagRulesTest {

    @Test
    void liveForm_betaIsTheOnlyDefault() {
        RegistryConfig singular = singular();
        RegistryConfig beta = named("beta", "nacos://127.0.0.1:8848?group=alphafrog-beta");
        RegistryConfig production = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");

        RegistryDefaultFlagRules.apply(List.of(singular, beta, production));

        assertThat(beta.isDefault()).isTrue();
        assertThat(singular.isDefault()).isFalse();
        assertThat(production.isDefault()).isFalse();
        assertThat(singular.getId()).isNotEqualTo("beta");
    }

    @Test
    void oldForm_onlyProductionDefaultFalse_singularIdUnchanged() {
        RegistryConfig singular = singular();
        RegistryConfig production = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");

        RegistryDefaultFlagRules.apply(List.of(singular, production));

        assertThat(production.isDefault()).isFalse();
        assertThat(singular.isDefault()).isNull();
        assertThat(singular.getId()).isNull();
        assertThat(RegistryDefaultFlagRules.findById(List.of(singular, production), "beta")).isNull();
    }

    @Test
    void productionForm_registerTrue_leavesProductionDefaultUntouched() {
        RegistryConfig singular = singular();
        RegistryConfig production = registeringProduction();

        RegistryDefaultFlagRules.apply(List.of(singular, production));

        assertThat(production.isDefault()).isNull();
        assertThat(production.isRegister()).isTrue();
        assertThat(singular.isDefault()).isNull();
        assertThat(singular.getId()).isNull();
        assertThat(RegistryDefaultFlagRules.findById(List.of(singular, production), "beta")).isNull();
    }

    @Test
    void productionForm_registerUnset_leavesProductionDefaultUntouched() {
        RegistryConfig singular = singular();
        RegistryConfig production = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
        production.setRegister(null);

        RegistryDefaultFlagRules.apply(List.of(singular, production));

        assertThat(production.isDefault()).isNull();
        assertThat(production.isRegister()).isNull();
    }

    @Test
    void productionOnly_leavesSingleRegistryUntouched() {
        RegistryConfig singular = singular();
        singular.setDefault(true);

        RegistryDefaultFlagRules.apply(List.of(singular));

        assertThat(singular.isDefault()).isTrue();
        assertThat(singular.getId()).isNull();
    }

    @Test
    void applicationModel_liveForm_getDefaultRegistriesOnlyBeta() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        try {
            ConfigManager configManager = applicationModel.getApplicationConfigManager();
            configManager.setApplication(new ApplicationConfig("registry-flag-live"));
            RegistryConfig singular = singular();
            RegistryConfig beta = named("beta", "nacos://127.0.0.1:8848?group=alphafrog-beta");
            RegistryConfig production = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
            configManager.addRegistries(List.of(singular, beta, production));

            RegistryDefaultFlagRules.apply(configManager.getRegistries());
            BetaFallbackRegistryClusterRules.apply(configManager.getRegistries());

            List<RegistryConfig> defaults = configManager.getDefaultRegistries();
            assertThat(defaults).hasSize(1);
            assertThat(defaults.get(0).getId()).isEqualTo("beta");
            assertThat(configManager.getRegistry("beta")).isPresent();
            assertThat(configManager.getRegistry("production")).isPresent();
            assertThat(beta.getCluster()).isNull();
            assertThat(production.getCluster()).isEqualTo(BetaFallbackCluster.NAME);
            assertThat(singular.getCluster()).isNull();
        } finally {
            applicationModel.destroy();
            frameworkModel.destroy();
        }
    }

    @Test
    void applicationModel_oldForm_getRegistryBetaMissing() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        try {
            ConfigManager configManager = applicationModel.getApplicationConfigManager();
            configManager.setApplication(new ApplicationConfig("registry-flag-old"));
            RegistryConfig singular = singular();
            RegistryConfig production = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
            configManager.addRegistries(List.of(singular, production));

            RegistryDefaultFlagRules.apply(configManager.getRegistries());
            BetaFallbackRegistryClusterRules.apply(configManager.getRegistries());

            assertThat(configManager.getRegistry("beta")).isEmpty();
            assertThat(configManager.getDefaultRegistries())
                    .noneMatch(registry -> "production".equals(registry.getId()));
            assertThat(production.getCluster()).isNull();
        } finally {
            applicationModel.destroy();
            frameworkModel.destroy();
        }
    }

    @Test
    void applicationModel_productionForm_getDefaultRegistriesKeepsProduction() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        try {
            ConfigManager configManager = applicationModel.getApplicationConfigManager();
            configManager.setApplication(new ApplicationConfig("registry-flag-production"));
            RegistryConfig singular = singular();
            RegistryConfig production = registeringProduction();
            configManager.addRegistries(List.of(singular, production));

            RegistryDefaultFlagRules.apply(configManager.getRegistries());
            BetaFallbackRegistryClusterRules.apply(configManager.getRegistries());

            assertThat(configManager.getRegistry("beta")).isEmpty();
            assertThat(configManager.getDefaultRegistries())
                    .anyMatch(registry -> "production".equals(registry.getId()));
            assertThat(production.isDefault()).isNull();
            assertThat(production.getCluster()).isNull();
        } finally {
            applicationModel.destroy();
            frameworkModel.destroy();
        }
    }

    private static RegistryConfig singular() {
        RegistryConfig registry = new RegistryConfig();
        registry.setAddress("nacos://127.0.0.1:8848");
        registry.setRegister(false);
        registry.setUseAsConfigCenter(false);
        registry.setUseAsMetadataCenter(false);
        return registry;
    }

    private static RegistryConfig named(String id, String address) {
        RegistryConfig registry = new RegistryConfig();
        registry.setId(id);
        registry.setAddress(address);
        registry.setRegister(false);
        registry.setUseAsConfigCenter(false);
        registry.setUseAsMetadataCenter(false);
        return registry;
    }

    private static RegistryConfig registeringProduction() {
        RegistryConfig registry = named("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
        registry.setRegister(true);
        registry.setPreferred(true);
        return registry;
    }
}
