package world.willfrog.agent.platform.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;
import world.willfrog.agent.platform.dataanalysis.ToolJobFaultInjector;

/**
 * 生产侧扩展接口的默认实现。
 *
 * <p>这些接口只在验收构建里有真实实现；默认实现按「这次运行没有测试样例」处理。条件注解放在
 * 配置方法上而不是自动配置类上：验收实现由组件扫描先注册，自动配置随后执行，看到已经存在
 * 同类型 Bean 就退回空实现，不会出现两个实现抢同一个注入点。</p>
 */
@AutoConfiguration
public class AgentPlatformExtensionAutoConfiguration {

    /** 普通请求没有任何子运行控制绑定。 */
    @Bean
    @ConditionalOnMissingBean(ChildRunControlBinding.class)
    public ChildRunControlBinding emptyChildRunControlBinding() {
        return ChildRunControlBinding.NONE;
    }

    /** 普通请求没有故障注入；空实现让可选注入点始终有 Bean，也不会中断任何检查点。 */
    @Bean
    @ConditionalOnMissingBean(ToolJobFaultInjector.class)
    public ToolJobFaultInjector emptyToolJobFaultInjector() {
        return (runId, checkpoint) -> { };
    }
}
