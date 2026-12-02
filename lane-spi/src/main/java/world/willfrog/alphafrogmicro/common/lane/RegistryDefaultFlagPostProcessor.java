package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ScopeModel;
import org.apache.dubbo.rpc.model.ScopeModelUtil;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 每个 {@link RegistryConfig} 绑定完成后，以及每个引用 Bean 刷新前，按
 * {@link RegistryDefaultFlagRules} 与 {@link BetaFallbackRegistryClusterRules}
 * 回写 ConfigManager 里已经出现的全部注册中心对象。
 *
 * <p>顺序放到最后，好让 Dubbo 先按 bean 名补 id。本处理器不改单数对象的 id。</p>
 */
public final class RegistryDefaultFlagPostProcessor
        implements BeanPostProcessor, PriorityOrdered, ApplicationContextAware {

    private final List<RegistryConfig> registries = new ArrayList<>();
    private ApplicationContext applicationContext;

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (isReferenceBean(bean)) {
            applyKnownRegistries();
        }
        return bean;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof RegistryConfig registry) {
            synchronized (registries) {
                if (!containsIdentity(registry)) {
                    registries.add(registry);
                }
            }
            applyKnownRegistries();
            applyConfigManager(registry.getScopeModel());
        }
        if (bean instanceof ApplicationModel applicationModel) {
            applyConfigManager(applicationModel);
        }
        if (isReferenceBean(bean)) {
            applyKnownRegistries();
        }
        return bean;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    private void applyKnownRegistries() {
        synchronized (registries) {
            applyAll(registries);
        }
        if (applicationContext == null) {
            return;
        }
        Map<String, RegistryConfig> beans =
                applicationContext.getBeansOfType(RegistryConfig.class, false, false);
        applyAll(beans.values());
        try {
            ApplicationModel model = applicationContext.getBean(ApplicationModel.class);
            applyConfigManager(model);
        } catch (NoSuchBeanDefinitionException ignored) {
            // 引用刷新前 ApplicationModel 可能还没进容器。
        }
    }

    private static void applyAll(Collection<? extends RegistryConfig> registries) {
        RegistryDefaultFlagRules.apply(registries);
        BetaFallbackRegistryClusterRules.apply(registries);
    }

    private static void applyConfigManager(ScopeModel scopeModel) {
        if (scopeModel == null) {
            return;
        }
        applyConfigManager(ScopeModelUtil.getApplicationModel(scopeModel));
    }

    private static void applyConfigManager(ApplicationModel applicationModel) {
        if (applicationModel == null) {
            return;
        }
        ConfigManager configManager = applicationModel.getApplicationConfigManager();
        if (configManager == null) {
            return;
        }
        applyAll(configManager.getRegistries());
    }

    private static boolean isReferenceBean(Object bean) {
        return bean != null && "org.apache.dubbo.config.spring.ReferenceBean".equals(bean.getClass().getName());
    }

    private boolean containsIdentity(RegistryConfig registry) {
        for (RegistryConfig existing : registries) {
            if (existing == registry) {
                return true;
            }
        }
        return false;
    }
}
