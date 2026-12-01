package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ConsumerConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.registry.client.migration.MigrationInvoker;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.Cluster;
import org.apache.dubbo.rpc.cluster.support.FailoverCluster;
import org.apache.dubbo.rpc.cluster.support.FailoverClusterInvoker;
import org.apache.dubbo.rpc.cluster.support.wrapper.MockClusterInvoker;
import org.apache.dubbo.rpc.cluster.support.wrapper.ScopeClusterInvoker;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BetaFallbackClusterInvokerTest {

    private static final String LANE = "lane-test";

    private FrameworkModel frameworkModel;
    private ApplicationModel applicationModel;

    @BeforeEach
    void startModel() {
        frameworkModel = new FrameworkModel();
        applicationModel = frameworkModel.newApplication();
    }

    @AfterEach
    void reset() {
        LaneContext.clear();
        MDC.clear();
        RpcContext.removeContext();
        RpcContext.removeServerContext();
        if (applicationModel != null) {
            applicationModel.destroy();
        }
        if (frameworkModel != null) {
            frameworkModel.destroy();
        }
    }

    @Test
    void spiName_shouldBeBetaFallback() {
        assertThat(BetaFallbackCluster.NAME).isEqualTo("betaFallback");
        assertThat(new BetaFallbackCluster().doJoin(mockDirectory(List.of())).getClass())
                .isEqualTo(BetaFallbackClusterInvoker.class);
    }

    @Test
    void innerCluster_shouldRemainFailover() {
        assertThat(FailoverCluster.NAME).isEqualTo("failover");
        Cluster failover = applicationModel.getExtensionLoader(Cluster.class).getExtension(FailoverCluster.NAME);
        assertThat(failover).isNotNull();
    }

    @Test
    void taggedBetaInstance_shouldStayOnBeta_andKeepLaneContext() {
        Fixture fixture = fixture();
        when(fixture.betaDirectory.list(any())).thenReturn(List.of(fixture.betaLeaf));
        LaneContext.setTrafficScopeId(LANE);

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.betaResult);
        verify(fixture.production, never()).invoke(any());
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void untaggedBetaInstance_shouldStayOnBeta() {
        Fixture fixture = fixture();
        when(fixture.betaDirectory.list(any())).thenReturn(List.of(fixture.betaLeaf));
        LaneContext.setTrafficScopeId(LaneContext.MAIN_BETA_TRAFFIC_SCOPE_ID);

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.betaResult);
        verify(fixture.production, never()).invoke(any());
    }

    @Test
    void emptyBeta_nacosNamespaceSuffix_shouldCallProductionWithoutOfficialTag() {
        Fixture fixture = fixture("beta:public", "production:public");
        when(fixture.betaDirectory.list(any())).thenReturn(List.of());
        LaneContext.setTrafficScopeId(LANE);
        AtomicReference<String> invocationTag = new AtomicReference<>();
        AtomicReference<String> clientTag = new AtomicReference<>();
        AtomicReference<String> scopeDuringCall = new AtomicReference<>();
        when(fixture.productionLeaf.invoke(any())).thenAnswer(invocation -> {
            Invocation in = invocation.getArgument(0);
            invocationTag.set(in.getAttachment(LaneContext.DUBBO_TAG_KEY));
            clientTag.set(RpcContext.getClientAttachment().getAttachment(LaneContext.DUBBO_TAG_KEY));
            scopeDuringCall.set(LaneContext.trafficScopeId());
            return fixture.productionResult;
        });

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.productionResult);
        assertThat(invocationTag.get()).isNull();
        assertThat(clientTag.get()).isNull();
        assertThat(scopeDuringCall.get()).isNull();
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void emptyBeta_directoryForbidden_shouldCallProductionWithoutOfficialTag() {
        Fixture fixture = fixture("beta:public", "production:public");
        when(fixture.betaDirectory.list(any())).thenThrow(new RpcException(
                RpcException.FORBIDDEN_EXCEPTION,
                "No provider available from registry RegistryDirectory(registry: 172.27.49.45:8848)"));
        LaneContext.setTrafficScopeId(LANE);
        AtomicReference<String> invocationTag = new AtomicReference<>();
        AtomicReference<String> clientTag = new AtomicReference<>();
        AtomicReference<String> scopeDuringCall = new AtomicReference<>();
        when(fixture.productionLeaf.invoke(any())).thenAnswer(invocation -> {
            Invocation in = invocation.getArgument(0);
            invocationTag.set(in.getAttachment(LaneContext.DUBBO_TAG_KEY));
            clientTag.set(RpcContext.getClientAttachment().getAttachment(LaneContext.DUBBO_TAG_KEY));
            scopeDuringCall.set(LaneContext.trafficScopeId());
            return fixture.productionResult;
        });

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.productionResult);
        verify(fixture.beta, never()).invoke(any());
        assertThat(invocationTag.get()).isNull();
        assertThat(clientTag.get()).isNull();
        assertThat(scopeDuringCall.get()).isNull();
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void betaDirectoryTimeout_shouldNotFallBackToProduction() {
        Fixture fixture = fixture("beta:public", "production:public");
        when(fixture.betaDirectory.list(any())).thenThrow(
                new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout"));
        LaneContext.setTrafficScopeId(LANE);

        assertThatThrownBy(() -> fixture.outer.invoke(new RpcInvocation()))
                .isInstanceOf(RpcException.class)
                .extracting(exception -> ((RpcException) exception).isTimeout())
                .isEqualTo(true);
        verify(fixture.production, never()).invoke(any());
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void taggedBeta_nacosNamespaceSuffix_shouldStayOnBeta() {
        Fixture fixture = fixture("beta:public", "production:public");
        when(fixture.betaDirectory.list(any())).thenReturn(List.of(fixture.betaLeaf));
        LaneContext.setTrafficScopeId(LANE);

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.betaResult);
        verify(fixture.production, never()).invoke(any());
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void registryIdOf_shouldReadIdBeforeColon() {
        assertThat(BetaFallbackClusterInvoker.registryIdOf(null)).isNull();
        assertThat(BetaFallbackClusterInvoker.registryIdOf("  ")).isNull();
        assertThat(BetaFallbackClusterInvoker.registryIdOf("production")).isEqualTo("production");
        assertThat(BetaFallbackClusterInvoker.registryIdOf("production:public")).isEqualTo("production");
        assertThat(BetaFallbackClusterInvoker.registryIdOf("beta:public")).isEqualTo("beta");
        assertThat(BetaFallbackClusterInvoker.registryIdOf(":public")).isNull();
    }

    @Test
    void emptyBeta_shouldCallProductionWithoutOfficialTag_andRestoreLaneContext() {
        Fixture fixture = fixture();
        when(fixture.betaDirectory.list(any())).thenReturn(List.of());
        LaneContext.setTrafficScopeId(LANE);
        AtomicReference<String> invocationTag = new AtomicReference<>();
        AtomicReference<String> clientTag = new AtomicReference<>();
        AtomicReference<String> scopeDuringCall = new AtomicReference<>();
        when(fixture.productionLeaf.invoke(any())).thenAnswer(invocation -> {
            Invocation in = invocation.getArgument(0);
            invocationTag.set(in.getAttachment(LaneContext.DUBBO_TAG_KEY));
            clientTag.set(RpcContext.getClientAttachment().getAttachment(LaneContext.DUBBO_TAG_KEY));
            scopeDuringCall.set(LaneContext.trafficScopeId());
            return fixture.productionResult;
        });

        Result result = fixture.outer.invoke(new RpcInvocation());

        assertThat(result).isSameAs(fixture.productionResult);
        verify(fixture.beta, never()).invoke(any());
        assertThat(invocationTag.get()).isNull();
        assertThat(clientTag.get()).isNull();
        assertThat(scopeDuringCall.get()).isNull();
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    @Test
    void liveForm_realJoin_stockOuterIsFailover_dualOuterIsBetaFallback_innersStayFailover() {
        ConfigManager configManager = applicationModel.getApplicationConfigManager();
        ApplicationConfig application = new ApplicationConfig("beta-fallback-join");
        application.setQosEnable(false);
        application.setMetadataType("local");
        configManager.setApplication(application);
        ConsumerConfig consumer = new ConsumerConfig();
        consumer.setCheck(false);
        consumer.setInit(true);
        applicationModel.getDefaultModule().getConfigManager().addConsumer(consumer);

        RegistryConfig singular = multicastRegistry(null, 2234);
        RegistryConfig beta = multicastRegistry("beta", 2235);
        RegistryConfig production = multicastRegistry("production", 2236);
        configManager.addRegistries(List.of(singular, beta, production));
        RegistryDefaultFlagRules.apply(configManager.getRegistries());
        BetaFallbackRegistryClusterRules.apply(configManager.getRegistries());
        assertThat(beta.getCluster()).isNull();
        assertThat(production.getCluster()).isEqualTo(BetaFallbackCluster.NAME);

        ReferenceConfig<JoinProbe> stock = reference("beta");
        try {
            stock.get();
            Invoker<?> stockOuter = unwrap(invokerOf(stock));
            assertThat(stockOuter).isNotInstanceOf(BetaFallbackClusterInvoker.class);
            assertThat(stockOuter).isInstanceOf(FailoverClusterInvoker.class);
            assertThat(FailoverCluster.NAME).isEqualTo("failover");
        } finally {
            stock.destroy();
        }

        ReferenceConfig<JoinProbe> dual = reference("beta,production");
        try {
            dual.get();
            Invoker<?> dualOuter = unwrap(invokerOf(dual));
            assertThat(dualOuter).isInstanceOf(BetaFallbackClusterInvoker.class);
            List<Invoker<?>> inners = innerInvokers((ClusterInvoker<?>) dualOuter);
            assertThat(inners).hasSize(2);
            List<String> clusters = new ArrayList<>();
            for (Invoker<?> inner : inners) {
                ClusterInvoker<?> clusterInvoker = asClusterInvoker(inner);
                assertThat(clusterInvoker).isNotNull();
                Invoker<?> unwrapped = unwrap(clusterInvoker);
                assertThat(unwrapped).isNotInstanceOf(BetaFallbackClusterInvoker.class);
                assertThat(unwrapped).isInstanceOf(FailoverClusterInvoker.class);
                String registryCluster = registryClusterOf(clusterInvoker);
                assertThat(registryCluster).isIn("beta", "production");
                clusters.add(registryCluster);
            }
            assertThat(clusters).containsExactlyInAnyOrder("beta", "production");
        } finally {
            dual.destroy();
        }
    }

    @Test
    void leakyOuterInvoker_withHopFilter_shouldRewriteOfficialTagOntoProductionCall() {
        Fixture fixture = fixture();
        LaneContext.setTrafficScopeId(LANE);
        AtomicReference<String> invocationTag = new AtomicReference<>();
        when(fixture.productionLeaf.invoke(any())).thenAnswer(invocation -> {
            invocationTag.set(((Invocation) invocation.getArgument(0)).getAttachment(LaneContext.DUBBO_TAG_KEY));
            return fixture.productionResult;
        });
        ClusterInvoker<Object> leakyProduction = mockCluster("production", fixture.productionDirectory);
        when(leakyProduction.invoke(any())).thenAnswer(invocation ->
                new LaneConsumerHopFilter().invoke(fixture.productionLeaf, invocation.getArgument(0)));

        leakyProduction.invoke(new RpcInvocation());

        assertThat(invocationTag.get()).isEqualTo(LANE);
        assertThat(LaneContext.trafficScopeId()).isEqualTo(LANE);
    }

    private Fixture fixture() {
        return fixture("beta", "production");
    }

    private Fixture fixture(String betaCluster, String productionCluster) {
        Directory<Object> betaDirectory = mock(Directory.class);
        Directory<Object> productionDirectory = mock(Directory.class);
        ClusterInvoker<Object> beta = mockCluster(betaCluster, betaDirectory);
        ClusterInvoker<Object> production = mockCluster(productionCluster, productionDirectory);
        Invoker<Object> betaLeaf = mock(Invoker.class);
        Invoker<Object> productionLeaf = mock(Invoker.class);
        Result betaResult = mock(Result.class);
        Result productionResult = mock(Result.class);
        when(betaLeaf.invoke(any())).thenReturn(betaResult);
        when(productionLeaf.invoke(any())).thenReturn(productionResult);
        when(beta.invoke(any())).thenAnswer(invocation ->
                new LaneConsumerHopFilter().invoke(betaLeaf, invocation.getArgument(0)));
        when(production.invoke(any())).thenAnswer(invocation ->
                new LaneConsumerHopFilter().invoke(productionLeaf, invocation.getArgument(0)));
        Directory<Object> outerDirectory = mockDirectory(List.of(beta, production));
        when(betaDirectory.list(any())).thenReturn(List.of());
        when(productionDirectory.list(any())).thenReturn(List.of(productionLeaf));
        BetaFallbackClusterInvoker<Object> outer = new BetaFallbackClusterInvoker<>(outerDirectory);
        return new Fixture(
                outer,
                outerDirectory,
                beta,
                production,
                betaDirectory,
                productionDirectory,
                betaLeaf,
                productionLeaf,
                betaResult,
                productionResult);
    }

    @SuppressWarnings("unchecked")
    private Directory<Object> mockDirectory(List<Invoker<Object>> invokers) {
        Directory<Object> directory = mock(Directory.class);
        URL consumer = URL.valueOf("consumer://127.0.0.1/demo?loadbalance=roundrobin")
                .setScopeModel(applicationModel.getDefaultModule());
        when(directory.getUrl()).thenReturn(consumer);
        when(directory.getConsumerUrl()).thenReturn(consumer);
        when(directory.getInterface()).thenReturn(Object.class);
        when(directory.isDestroyed()).thenReturn(false);
        when(directory.list(any())).thenReturn(invokers);
        when(directory.getAllInvokers()).thenReturn(invokers);
        return directory;
    }

    @SuppressWarnings("unchecked")
    private ClusterInvoker<Object> mockCluster(String registryCluster, Directory<Object> inner) {
        ClusterInvoker<Object> invoker = mock(ClusterInvoker.class);
        URL registryUrl = URL.valueOf("nacos://127.0.0.1:8848/demo")
                .addParameter(RegistryConstants.REGISTRY_CLUSTER_KEY, registryCluster)
                .setScopeModel(applicationModel.getDefaultModule());
        when(invoker.getRegistryUrl()).thenReturn(registryUrl);
        when(invoker.getUrl()).thenReturn(registryUrl);
        when(invoker.getDirectory()).thenReturn(inner);
        when(invoker.getInterface()).thenReturn(Object.class);
        when(invoker.isAvailable()).thenReturn(true);
        return invoker;
    }

    private ReferenceConfig<JoinProbe> reference(String registryIds) {
        ReferenceConfig<JoinProbe> reference = new ReferenceConfig<>();
        reference.setScopeModel(applicationModel.getDefaultModule());
        reference.setInterface(JoinProbe.class);
        reference.setCheck(false);
        reference.setInit(true);
        reference.setInjvm(false);
        reference.setRetries(0);
        reference.setTimeout(1000);
        reference.setRegistryIds(registryIds);
        return reference;
    }

    private static RegistryConfig multicastRegistry(String id, int port) {
        RegistryConfig registry = new RegistryConfig();
        if (id != null) {
            registry.setId(id);
        }
        registry.setAddress("multicast://224.0.0.1:" + port);
        registry.setRegister(false);
        registry.setCheck(false);
        registry.setUseAsConfigCenter(false);
        registry.setUseAsMetadataCenter(false);
        return registry;
    }

    private static Invoker<?> invokerOf(ReferenceConfig<?> reference) {
        return (Invoker<?>) readField(reference, "invoker");
    }

    private static Invoker<?> unwrap(Invoker<?> invoker) {
        Invoker<?> current = invoker;
        for (int depth = 0; depth < 12 && current != null; depth++) {
            Invoker<?> unwrappedFilter = unwrapFilterInvoker(current);
            if (unwrappedFilter != current) {
                current = unwrappedFilter;
                continue;
            }
            if (current instanceof BetaFallbackClusterInvoker<?> || current instanceof FailoverClusterInvoker<?>) {
                return current;
            }
            if (current instanceof ScopeClusterInvoker<?> scope) {
                current = scope.getInvoker();
                continue;
            }
            if (current instanceof MockClusterInvoker<?>) {
                current = (Invoker<?>) readField(current, "invoker");
                continue;
            }
            if (current instanceof MigrationInvoker<?> migration) {
                Invoker<?> inner = migration.getCurrentAvailableInvoker();
                if (inner == null) {
                    inner = migration.getInvoker();
                }
                if (inner == null) {
                    inner = migration.getServiceDiscoveryInvoker();
                }
                current = inner;
                continue;
            }
            return current;
        }
        return current;
    }

    private static List<Invoker<?>> innerInvokers(ClusterInvoker<?> outer) {
        Directory<?> directory = outer.getDirectory();
        if (directory == null || directory.getAllInvokers() == null) {
            return List.of();
        }
        return new ArrayList<>(directory.getAllInvokers());
    }

    private static ClusterInvoker<?> asClusterInvoker(Invoker<?> invoker) {
        Invoker<?> current = invoker;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (current instanceof ClusterInvoker<?> cluster) {
                return cluster;
            }
            if (current instanceof ScopeClusterInvoker<?> scope) {
                current = scope.getInvoker();
                continue;
            }
            if (current instanceof MockClusterInvoker<?>) {
                current = (Invoker<?>) readField(current, "invoker");
                continue;
            }
            if (current instanceof MigrationInvoker<?> migration) {
                current = migration.getCurrentAvailableInvoker() != null
                        ? migration.getCurrentAvailableInvoker()
                        : migration.getInvoker();
                continue;
            }
            break;
        }
        return current instanceof ClusterInvoker<?> cluster ? cluster : null;
    }

    private static String registryClusterOf(ClusterInvoker<?> cluster) {
        String fromRegistry = parameter(cluster.getRegistryUrl(), RegistryConstants.REGISTRY_CLUSTER_KEY);
        if (fromRegistry != null) {
            return fromRegistry;
        }
        return parameter(cluster.getUrl(), RegistryConstants.REGISTRY_CLUSTER_KEY);
    }

    private static String parameter(URL url, String key) {
        if (url == null) {
            return null;
        }
        String value = url.getParameter(key);
        return value == null || value.isBlank() ? null : value;
    }

    private static Invoker<?> unwrapFilterInvoker(Invoker<?> invoker) {
        Invoker<?> fromMethod = invokeInvokerMethod(invoker, "getOriginalInvoker", "getFilterInvoker");
        if (fromMethod != null && fromMethod != invoker) {
            return fromMethod;
        }
        for (String fieldName : List.of("nextNode", "filterInvoker", "originalInvoker", "invoker")) {
            try {
                Object nested = readField(invoker, fieldName);
                if (nested instanceof Invoker<?> unwrapped && unwrapped != invoker) {
                    return unwrapped;
                }
            } catch (IllegalStateException ignored) {
                // 这个包装器没有该字段。
            }
        }
        return invoker;
    }

    private static Invoker<?> invokeInvokerMethod(Invoker<?> invoker, String... names) {
        for (String name : names) {
            try {
                Method method = invoker.getClass().getMethod(name);
                Object next = method.invoke(invoker);
                if (next instanceof Invoker<?> unwrapped && unwrapped != invoker) {
                    return unwrapped;
                }
            } catch (ReflectiveOperationException ignored) {
                // 没有这个方法。
            }
        }
        return null;
    }

    private static Object readField(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException error) {
                throw new IllegalStateException(error);
            }
        }
        throw new IllegalStateException("missing field " + name + " on " + target.getClass().getName());
    }

    public interface JoinProbe {
        String ping();
    }

    private record Fixture(
            BetaFallbackClusterInvoker<Object> outer,
            Directory<Object> outerDirectory,
            ClusterInvoker<Object> beta,
            ClusterInvoker<Object> production,
            Directory<Object> betaDirectory,
            Directory<Object> productionDirectory,
            Invoker<Object> betaLeaf,
            Invoker<Object> productionLeaf,
            Result betaResult,
            Result productionResult) {
    }
}
