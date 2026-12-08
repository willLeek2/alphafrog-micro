package world.willfrog.agentlangchain.extension;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 生产侧扩展接口的默认实现。
 *
 * <p>这些接口只在验收构建里有真实实现；默认实现按「这条 Run 没有测试样例」处理。条件注解放在
 * 配置方法上而不是自动配置类上：验收实现由组件扫描先注册，自动配置随后执行，看到已经存在同类型
 * Bean 就退回空实现，不会出现两个实现抢同一个注入点。</p>
 */
@AutoConfiguration
public class LangchainExtensionAutoConfiguration {

    /** 普通 Run 的阶段模型按原路径解析，没有扩展接管。 */
    @Bean
    @ConditionalOnMissingBean(StageModelExtension.class)
    public StageModelExtension noneStageModelExtension() {
        return StageModelExtension.NONE;
    }

    /** 普通创建请求原样受理，不带预置数据与控制记录。 */
    @Bean
    @ConditionalOnMissingBean(RunAdmissionExtension.class)
    public RunAdmissionExtension noneRunAdmissionExtension() {
        return RunAdmissionExtension.NONE;
    }

    /** 普通 Run 没有放行策略，成员照原来的方式立刻收尾。 */
    @Bean
    @ConditionalOnMissingBean(ReleasePolicyExtension.class)
    public ReleasePolicyExtension noneReleasePolicyExtension() {
        return ReleasePolicyExtension.NONE;
    }
}
