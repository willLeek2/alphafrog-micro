package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.Cluster;
import org.apache.dubbo.rpc.cluster.support.FailoverCluster;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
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
        Directory<Object> betaDirectory = mock(Directory.class);
        Directory<Object> productionDirectory = mock(Directory.class);
        ClusterInvoker<Object> beta = mockCluster("beta", betaDirectory);
        ClusterInvoker<Object> production = mockCluster("production", productionDirectory);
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
