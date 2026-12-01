package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ConsumerConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 步骤 3 铺开引用之前的对照：现网三个注册中心对象下按 id 双订阅；内存 Directory
 * 用 {@code registry-cluster} 区分来源；旧形态按 id 找不到 beta。
 */
class DualSubscribeDirectoryProbeTest {

    @Test
    void liveForm_referenceConfigResolvesBetaAndProductionById() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        try {
            ConfigManager configManager = applicationModel.getApplicationConfigManager();
            configManager.setApplication(new ApplicationConfig("dual-subscribe-probe"));
            ConsumerConfig consumer = new ConsumerConfig();
            consumer.setCheck(false);
            consumer.setInit(false);
            applicationModel.getDefaultModule().getConfigManager().addConsumer(consumer);
            RegistryConfig singular = registry(null, "nacos://127.0.0.1:8848");
            RegistryConfig beta = registry("beta", "nacos://127.0.0.1:8848?group=alphafrog-beta");
            RegistryConfig production = registry("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
            configManager.addRegistries(List.of(singular, beta, production));
            RegistryDefaultFlagRules.apply(configManager.getRegistries());

            ReferenceConfig<ProbeService> reference = new ReferenceConfig<>();
            reference.setScopeModel(applicationModel.getDefaultModule());
            reference.setInterface(ProbeService.class);
            reference.setRegistryIds("beta,production");
            reference.setCheck(false);
            reference.setInit(false);
            reference.refresh();

            List<String> ids = reference.getRegistries().stream().map(RegistryConfig::getId).toList();
            assertThat(ids).containsExactlyInAnyOrder("beta", "production");
            assertThat(reference.getRegistries())
                    .extracting(RegistryConfig::getAddress)
                    .contains(
                            "nacos://127.0.0.1:8848?group=alphafrog-beta",
                            "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
        } finally {
            applicationModel.destroy();
            frameworkModel.destroy();
        }
    }

    @Test
    void oldForm_defaultReferenceDoesNotUseProduction_andBetaIdMissing() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        try {
            ConfigManager configManager = applicationModel.getApplicationConfigManager();
            configManager.setApplication(new ApplicationConfig("old-form-probe"));
            ConsumerConfig consumer = new ConsumerConfig();
            consumer.setCheck(false);
            consumer.setInit(false);
            applicationModel.getDefaultModule().getConfigManager().addConsumer(consumer);
            RegistryConfig singular = registry(null, "nacos://127.0.0.1:8848");
            RegistryConfig production = registry("production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
            configManager.addRegistries(List.of(singular, production));
            RegistryDefaultFlagRules.apply(configManager.getRegistries());

            ReferenceConfig<ProbeService> reference = new ReferenceConfig<>();
            reference.setScopeModel(applicationModel.getDefaultModule());
            reference.setInterface(ProbeService.class);
            reference.setCheck(false);
            reference.setInit(false);
            reference.refresh();

            assertThat(configManager.getRegistry("beta")).isEmpty();
            assertThat(reference.getRegistryIds()).isNull();
            List<RegistryConfig> subscribed = reference.getRegistries();
            assertThat(subscribed).hasSize(1);
            assertThat(subscribed.get(0).getId()).isNotEqualTo("production");
            assertThat(subscribed.get(0).getAddress()).isEqualTo("nacos://127.0.0.1:8848");
        } finally {
            applicationModel.destroy();
            frameworkModel.destroy();
        }
    }

    @Test
    void memoryDirectory_listDistinguishesInvokersByRegistryCluster() {
        ClusterInvoker<Object> beta = clusterInvoker("beta");
        ClusterInvoker<Object> production = clusterInvoker("production");
        URL consumer = URL.valueOf("consumer://127.0.0.1/" + ProbeService.class.getName());
        StaticDirectory<Object> directory = new StaticDirectory<>(consumer, List.of(beta, production));
        directory.buildRouterChain();

        List<Invoker<Object>> listed = directory.list(new RpcInvocation());
        List<String> clusters = listed.stream()
                .map(invoker -> ((ClusterInvoker<?>) invoker)
                        .getRegistryUrl()
                        .getParameter(RegistryConstants.REGISTRY_CLUSTER_KEY))
                .collect(Collectors.toList());

        assertThat(clusters).containsExactlyInAnyOrder("beta", "production");
        assertThat(BetaFallbackClusterInvoker.findByRegistryCluster(listed, "beta")).isSameAs(beta);
        assertThat(BetaFallbackClusterInvoker.findByRegistryCluster(listed, "production")).isSameAs(production);
    }

    @SuppressWarnings("unchecked")
    private static ClusterInvoker<Object> clusterInvoker(String registryCluster) {
        ClusterInvoker<Object> invoker = mock(ClusterInvoker.class);
        URL registryUrl = URL.valueOf("nacos://127.0.0.1:8848/" + ProbeService.class.getName())
                .addParameter(RegistryConstants.REGISTRY_CLUSTER_KEY, registryCluster);
        Directory<Object> inner = mock(Directory.class);
        when(invoker.getRegistryUrl()).thenReturn(registryUrl);
        when(invoker.getUrl()).thenReturn(registryUrl);
        when(invoker.getDirectory()).thenReturn(inner);
        when(invoker.getInterface()).thenReturn(Object.class);
        when(invoker.isAvailable()).thenReturn(true);
        return invoker;
    }

    private static RegistryConfig registry(String id, String address) {
        RegistryConfig config = new RegistryConfig();
        if (id != null) {
            config.setId(id);
        }
        config.setAddress(address);
        config.setRegister(false);
        config.setUseAsConfigCenter(false);
        config.setUseAsMetadataCenter(false);
        return config;
    }

    public interface ProbeService {
        String ping();
    }
}
