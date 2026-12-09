package world.willfrog.agentlangchain.control.dualpool;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import world.willfrog.agent.platform.capacity.SchedulerPermitLayer;
import world.willfrog.agent.platform.capacity.SchedulerPermitLedger;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentLlmSnapshotAppliedEvent;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DualPoolDispatcherBusinessAdmissionLimitTest {

    @Test
    void ctorWritesNormalizedLimitAndHotSnapshotCanRaiseIt() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.empty());

        DualPoolDispatcher dispatcher = dispatcher(ledger, loader, 2);
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(2);

        AgentLlmProperties properties = new AgentLlmProperties();
        properties.getRuntime().getScheduler().setBusinessAdmissionLimit(4);
        when(loader.current()).thenReturn(Optional.of(properties));
        dispatcher.onAgentLlmSnapshotApplied(new AgentLlmSnapshotAppliedEvent(dispatcher, properties));

        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(4);
    }

    @Test
    void hotLimitIsNormalizedWithMathMaxOneLikeCtor() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.getRuntime().getScheduler().setBusinessAdmissionLimit(0);
        when(loader.current()).thenReturn(Optional.of(properties));

        DualPoolDispatcher dispatcher = dispatcher(ledger, loader, 3);
        dispatcher.onAgentLlmSnapshotApplied(new AgentLlmSnapshotAppliedEvent(dispatcher, properties));

        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    private static DualPoolDispatcher dispatcher(SchedulerPermitLedger ledger,
                                                 AgentLlmLocalConfigLoader loader,
                                                 int startupLimit) {
        ObjectProvider<DualPoolWorkHandler> handlerProvider = mock(ObjectProvider.class);
        ObjectProvider<RunServiceLeaseKeeper> leaseKeeperProvider = mock(ObjectProvider.class);
        when(handlerProvider.getIfAvailable()).thenReturn(null);
        when(leaseKeeperProvider.getIfAvailable()).thenReturn(null);
        return new DualPoolDispatcher(
                mock(ThreadPoolTaskExecutor.class),
                mock(ThreadPoolTaskExecutor.class),
                handlerProvider,
                leaseKeeperProvider,
                mock(DualPoolRunAdmissionRegistry.class),
                ledger,
                8, 8, 10, 4, 4,
                startupLimit,
                2, 4,
                1000L, 50L,
                new FrozenEffectiveSettings(),
                new CoordinationTurnProbe(),
                loader);
    }
}
