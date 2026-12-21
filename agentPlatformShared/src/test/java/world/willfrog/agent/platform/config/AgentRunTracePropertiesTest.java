package world.willfrog.agent.platform.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Field;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行轨迹长期留存的启动绑定配置：默认值与方案 3.2 一致，kebab-case 与 camelCase 属性都能绑定。
 * 调度用的 cron/zone 不归本属性类绑定，由清理任务直接按短横线占位符读取。
 */
class AgentRunTracePropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void defaultsMatchPlanSectionThreePointTwo() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            AgentRunTraceProperties properties = context.getBean(AgentRunTraceProperties.class);

            assertThat(properties.getWriter().getQueueMaxBytes()).isEqualTo(67_108_864L);
            assertThat(properties.getWriter().getQueueMaxItems()).isEqualTo(2000);
            assertThat(properties.getWriter().getPendingMaxBytes()).isEqualTo(67_108_864L);
            assertThat(properties.getWriter().getPendingMaxItems()).isEqualTo(1000);
            assertThat(properties.getWriter().getPendingRetentionHoursRawHttp()).isEqualTo(2);
            assertThat(properties.getWriter().getPendingRetentionHoursOther()).isEqualTo(24);
            assertThat(properties.getWriter().getShutdownAwaitSeconds()).isEqualTo(30);

            assertThat(properties.getCleanup().getBatchSize()).isEqualTo(1000);
            assertThat(properties.getCleanup().getMaxBatchesPerRun()).isEqualTo(2000);
            assertThat(properties.getCleanup().getPauseMillis()).isEqualTo(100L);
            assertThat(properties.getCleanup().getLockTimeoutMs()).isEqualTo(5000L);
            assertThat(properties.getCleanup().getStatementTimeoutMs()).isEqualTo(30_000L);
        });
    }

    @Test
    void scheduleFieldsAreNotBoundByPropertiesClass() {
        assertThat(Arrays.stream(AgentRunTraceProperties.Cleanup.class.getDeclaredFields())
                .map(Field::getName))
                .as("cron/zone 由 @Scheduled 与 @Value 占位符直接解析，不放在属性类里以免误导为受宽松绑定")
                .doesNotContain("cron", "zone");
    }

    @Test
    void bindsKebabCaseAndCamelCaseProperties() {
        runner.withPropertyValues(
                "agent.run-trace.writer.queue-max-bytes=1048576",
                "agent.run-trace.writer.queue-max-items=10",
                "agent.runTrace.writer.pending-max-bytes=2097152",
                "agent.runTrace.writer.pendingMaxItems=20",
                "agent.run-trace.writer.pending-retention-hours-raw-http=3",
                "agent.runTrace.writer.pendingRetentionHoursOther=25",
                "agent.run-trace.writer.shutdown-await-seconds=45",
                // 调度键不在本属性类绑定范围内，配置了也不应导致上下文启动失败；
                // 它们由清理任务的 @Scheduled/@Value 短横线占位符直接读取。
                "agent.runTrace.cleanup.cron=0 15 4 * * *",
                "agent.run-trace.cleanup.zone=UTC",
                "agent.runTrace.cleanup.batch-size=500",
                "agent.run-trace.cleanup.max-batches-per-run=100",
                "agent.runTrace.cleanup.pause-millis=250",
                "agent.run-trace.cleanup.lock-timeout-ms=1000",
                "agent.runTrace.cleanup.statement-timeout-ms=2000"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            AgentRunTraceProperties properties = context.getBean(AgentRunTraceProperties.class);

            assertThat(properties.getWriter().getQueueMaxBytes()).isEqualTo(1_048_576L);
            assertThat(properties.getWriter().getQueueMaxItems()).isEqualTo(10);
            assertThat(properties.getWriter().getPendingMaxBytes()).isEqualTo(2_097_152L);
            assertThat(properties.getWriter().getPendingMaxItems()).isEqualTo(20);
            assertThat(properties.getWriter().getPendingRetentionHoursRawHttp()).isEqualTo(3);
            assertThat(properties.getWriter().getPendingRetentionHoursOther()).isEqualTo(25);
            assertThat(properties.getWriter().getShutdownAwaitSeconds()).isEqualTo(45);

            assertThat(properties.getCleanup().getBatchSize()).isEqualTo(500);
            assertThat(properties.getCleanup().getMaxBatchesPerRun()).isEqualTo(100);
            assertThat(properties.getCleanup().getPauseMillis()).isEqualTo(250L);
            assertThat(properties.getCleanup().getLockTimeoutMs()).isEqualTo(1000L);
            assertThat(properties.getCleanup().getStatementTimeoutMs()).isEqualTo(2000L);
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentRunTraceProperties.class)
    static class PropertiesConfiguration {
    }
}
