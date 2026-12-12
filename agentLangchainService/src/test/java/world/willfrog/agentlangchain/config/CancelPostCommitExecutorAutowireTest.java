package world.willfrog.agentlangchain.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 上下文里已有三个 {@code TaskExecutor} 时，按类型注入会启动失败；
 * 必须按名字注入专用的 {@code cancelPostCommitExecutor}。
 */
class CancelPostCommitExecutorAutowireTest {

    @Test
    void threeExistingPoolsWithoutQualifierFailRefresh() {
        assertThatThrownBy(() -> {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.register(ExistingPools.class, TypeInjectionHolder.class);
                context.refresh();
            }
        }).hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                .hasMessageContaining("agentLangchainRunTaskExecutor")
                .hasMessageContaining("agentLangchainRunCoordinationTaskExecutor")
                .hasMessageContaining("agentLangchainNodeTaskExecutor");
    }

    @Test
    void dedicatedPoolInjectsByNameWhileTheThreeExistingPoolsRemain() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ExistingPools.class, DedicatedPool.class, QualifiedHolder.class);
            context.refresh();
            QualifiedHolder holder = context.getBean(QualifiedHolder.class);
            assertThat(holder.cancelPostCommitExecutor)
                    .isSameAs(context.getBean("cancelPostCommitExecutor"));
            assertThat(context.getBeansOfType(TaskExecutor.class)).hasSize(4);
        }
    }

    @Configuration
    static class ExistingPools {
        @Bean(name = "agentLangchainRunTaskExecutor")
        ThreadPoolTaskExecutor runPool() {
            return initialized("agent-run-");
        }

        @Bean(name = "agentLangchainRunCoordinationTaskExecutor")
        ThreadPoolTaskExecutor coordinationPool() {
            return initialized("agent-run-coordination-");
        }

        @Bean(name = "agentLangchainNodeTaskExecutor")
        ThreadPoolTaskExecutor nodePool() {
            return initialized("agent-node-");
        }
    }

    @Configuration
    static class DedicatedPool {
        @Bean(name = "cancelPostCommitExecutor")
        ThreadPoolTaskExecutor cancelPostCommitExecutor() {
            ThreadPoolTaskExecutor executor = new LangchainRunAsyncConfig().cancelPostCommitExecutor();
            executor.initialize();
            return executor;
        }
    }

    static class TypeInjectionHolder {
        @Autowired(required = false)
        TaskExecutor cancelPostCommitExecutor;
    }

    static class QualifiedHolder {
        @Autowired(required = false)
        @Qualifier("cancelPostCommitExecutor")
        TaskExecutor cancelPostCommitExecutor;
    }

    private static ThreadPoolTaskExecutor initialized(String prefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix(prefix);
        executor.initialize();
        return executor;
    }
}
