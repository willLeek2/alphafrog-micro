package world.willfrog.agent.platform.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Field;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型调用成本启动绑定配置：默认值与热读项分离，cron/zone 不归本属性类绑定。
 */
class AgentLlmCallCostPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void defaultsMatchPlan() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            AgentLlmCallCostProperties properties = context.getBean(AgentLlmCallCostProperties.class);
            assertThat(properties.getCleanup().getBatchSize()).isEqualTo(1000);
            assertThat(properties.getCleanup().getMaxBatchesPerRun()).isEqualTo(2000);
            assertThat(properties.getCleanup().getPauseMillis()).isEqualTo(100L);
            assertThat(properties.getCleanup().getLockTimeoutMs()).isEqualTo(5000L);
            assertThat(properties.getCleanup().getStatementTimeoutMs()).isEqualTo(30_000L);
        });
    }

    @Test
    void scheduleFieldsAreNotBoundByPropertiesClass() {
        assertThat(Arrays.stream(AgentLlmCallCostProperties.Cleanup.class.getDeclaredFields())
                .map(Field::getName))
                .doesNotContain("cron", "zone");
    }

    @Test
    void bindsKebabCaseAndCamelCaseProperties() {
        runner.withPropertyValues(
                "agent.llm-call-cost.cleanup.cron=0 15 4 * * *",
                "agent.llm-call-cost.cleanup.zone=UTC",
                "agent.llmCallCost.cleanup.batch-size=500",
                "agent.llm-call-cost.cleanup.max-batches-per-run=100",
                "agent.llmCallCost.cleanup.pause-millis=250",
                "agent.llm-call-cost.cleanup.lock-timeout-ms=1000",
                "agent.llmCallCost.cleanup.statement-timeout-ms=2000"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            AgentLlmCallCostProperties properties = context.getBean(AgentLlmCallCostProperties.class);
            assertThat(properties.getCleanup().getBatchSize()).isEqualTo(500);
            assertThat(properties.getCleanup().getMaxBatchesPerRun()).isEqualTo(100);
            assertThat(properties.getCleanup().getPauseMillis()).isEqualTo(250L);
            assertThat(properties.getCleanup().getLockTimeoutMs()).isEqualTo(1000L);
            assertThat(properties.getCleanup().getStatementTimeoutMs()).isEqualTo(2000L);
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentLlmCallCostProperties.class)
    static class PropertiesConfiguration {
    }
}
