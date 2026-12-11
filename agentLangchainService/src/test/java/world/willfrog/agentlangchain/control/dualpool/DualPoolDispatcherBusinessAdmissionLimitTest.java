package world.willfrog.agentlangchain.control.dualpool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import world.willfrog.agent.platform.capacity.SchedulerPermitLayer;
import world.willfrog.agent.platform.capacity.SchedulerPermitLedger;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentLlmSnapshotAppliedEvent;

import java.util.List;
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
    void hotLimitsBelowOneAreRejectedAndKeepLastValidLimit() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.empty());

        DualPoolDispatcher dispatcher = dispatcher(ledger, loader, 3);
        AgentLlmProperties valid = new AgentLlmProperties();
        valid.getRuntime().getScheduler().setBusinessAdmissionLimit(4);
        when(loader.current()).thenReturn(Optional.of(valid));
        dispatcher.onAgentLlmSnapshotApplied(new AgentLlmSnapshotAppliedEvent(dispatcher, valid));
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(4);

        Logger logger = (Logger) LoggerFactory.getLogger(DualPoolDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int rejectedLimit : new int[]{0, -3}) {
                AgentLlmProperties rejected = new AgentLlmProperties();
                rejected.getRuntime().getScheduler().setBusinessAdmissionLimit(rejectedLimit);
                when(loader.current()).thenReturn(Optional.of(rejected));
                dispatcher.onAgentLlmSnapshotApplied(
                        new AgentLlmSnapshotAppliedEvent(dispatcher, rejected));

                assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit())
                        .as("热改值 %s 被拒绝后应保留上一份有效值", rejectedLimit)
                        .isEqualTo(4);
            }
            List<String> warnings = appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(warnings).hasSize(2);
            assertThat(warnings.get(0))
                    .contains("拒绝应用小于 1 的业务准入上限")
                    .contains("rejectedLimit=0")
                    .contains("currentLimit=4");
            assertThat(warnings.get(1))
                    .contains("拒绝应用小于 1 的业务准入上限")
                    .contains("rejectedLimit=-3")
                    .contains("currentLimit=4");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void missingHotLimitFallsBackToStartupValue() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.empty());

        DualPoolDispatcher dispatcher = dispatcher(ledger, loader, 3);
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(3);

        AgentLlmProperties raised = new AgentLlmProperties();
        raised.getRuntime().getScheduler().setBusinessAdmissionLimit(6);
        when(loader.current()).thenReturn(Optional.of(raised));
        dispatcher.onAgentLlmSnapshotApplied(new AgentLlmSnapshotAppliedEvent(dispatcher, raised));
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit()).isEqualTo(6);

        AgentLlmProperties withoutLimit = new AgentLlmProperties();
        when(loader.current()).thenReturn(Optional.of(withoutLimit));
        dispatcher.onAgentLlmSnapshotApplied(
                new AgentLlmSnapshotAppliedEvent(dispatcher, withoutLimit));

        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).limit())
                .as("快照里没有该字段时回退启动值")
                .isEqualTo(3);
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
