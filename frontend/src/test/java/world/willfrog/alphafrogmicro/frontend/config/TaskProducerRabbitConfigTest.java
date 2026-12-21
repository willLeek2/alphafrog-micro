package world.willfrog.alphafrogmicro.frontend.config;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import world.willfrog.alphafrogmicro.frontend.kafka.FetchTaskStatusListener;
import world.willfrog.alphafrogmicro.frontend.service.FetchControlService;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 抓取结果队列与结果路由键的泳道隔离测试。
 *
 * <p>背景：v1.7 平台 01 验收发现候选泳道 {@code v17-platform01} 与主实例共用
 * {@code fetch.result.queue.frontend}，主实例旧消费者会把候选泳道批次的 {@code finished_at} 清空。
 * 本测试验证三件事：</p>
 * <ol>
 *   <li>空/空白流量范围下结果队列名、结果路由键保持原名，结果交换机保持共用；</li>
 *   <li>非空流量范围（例如 {@code v17-platform01}）下结果队列名与结果路由键按现有
 *       {@code LaneQueueNames} 规则追加后缀，结果交换机仍为 {@code fetch.result.exchange}；</li>
 *   <li>用最小 Spring 容器真实加载 {@link TaskProducerRabbitConfig} 与 {@link FetchTaskStatusListener}，
 *       由 Spring 的监听端点注册机制解析 {@code @RabbitListener} 里的队列名 SpEL 表达式，
 *       确认监听端点绑定到隔离后的结果队列（不连接 RabbitMQ、数据库、Nacos、Redis）。</li>
 * </ol>
 */
class TaskProducerRabbitConfigTest {

    private static final String LANE_SCOPE = "v17-platform01";
    private static final String BASE_RESULT_EXCHANGE = "fetch.result.exchange";
    private static final String BASE_RESULT_QUEUE = "fetch.result.queue.frontend";
    private static final String BASE_RESULT_ROUTING_KEY = "fetch.result";

    @Test
    void emptyScopeKeepsOriginalResultQueueAndRoutingKeyAndSharedExchange() {
        TaskProducerRabbitConfig config = configWithScope("");
        assertResultNames(config, BASE_RESULT_QUEUE, BASE_RESULT_ROUTING_KEY);

        TaskProducerRabbitConfig nullScopeConfig = configWithScope(null);
        assertResultNames(nullScopeConfig, BASE_RESULT_QUEUE, BASE_RESULT_ROUTING_KEY);

        TaskProducerRabbitConfig blankScopeConfig = configWithScope("   ");
        assertResultNames(blankScopeConfig, BASE_RESULT_QUEUE, BASE_RESULT_ROUTING_KEY);
    }

    @Test
    void laneScopeQualifiesResultQueueAndRoutingKeyWhileKeepingSharedExchange() {
        TaskProducerRabbitConfig config = configWithScope(LANE_SCOPE);

        assertResultNames(config,
                BASE_RESULT_QUEUE + "." + LANE_SCOPE,
                BASE_RESULT_ROUTING_KEY + "." + LANE_SCOPE);

        // 与现有任务队列隔离方式保持一致
        assertEquals("fetch.task.queue.domesticFetchService." + LANE_SCOPE, config.fetchTaskQueueName());
        assertEquals("fetch.task." + LANE_SCOPE, config.fetchTaskRoutingKey());
    }

    @Test
    void listenerAnnotationUsesConfigBeanExpressionInsteadOfHardCodedQueueConstant() throws Exception {
        RabbitListener annotation = FetchTaskStatusListener.class
                .getMethod("listenFetchTaskStatus", String.class, Channel.class, long.class)
                .getAnnotation(RabbitListener.class);

        assertNotNull(annotation, "listenFetchTaskStatus 方法上必须有 @RabbitListener");
        assertEquals(1, annotation.queues().length, "@RabbitListener 应只声明一个队列");
        String expression = annotation.queues()[0];
        assertTrue(expression.contains("@taskProducerRabbitConfig"),
                "队列名必须通过 taskProducerRabbitConfig Bean 动态解析，实际表达式=" + expression);
        assertTrue(expression.contains("fetchResultQueueName"),
                "队列名必须取隔离后的 fetchResultQueueName()，实际表达式=" + expression);
        assertFalse(BASE_RESULT_QUEUE.equals(expression),
                "队列名不能退回写死的共享常量 " + BASE_RESULT_QUEUE);
    }

    @Test
    void minimalSpringContainerBindsListenerToOriginalResultQueueWhenScopeEmpty() {
        withMinimalContext("", context ->
                assertSpringContainerWiring(context, BASE_RESULT_QUEUE, BASE_RESULT_ROUTING_KEY));
    }

    @Test
    void minimalSpringContainerBindsListenerToQualifiedResultQueueWhenScopeSet() {
        withMinimalContext(LANE_SCOPE, context ->
                assertSpringContainerWiring(context,
                        BASE_RESULT_QUEUE + "." + LANE_SCOPE,
                        BASE_RESULT_ROUTING_KEY + "." + LANE_SCOPE));
    }

    private static void assertResultNames(TaskProducerRabbitConfig config,
                                          String expectedQueue,
                                          String expectedRoutingKey) {
        assertEquals(expectedQueue, config.fetchResultQueueName());
        assertEquals(expectedRoutingKey, config.fetchResultRoutingKey());
        assertEquals(BASE_RESULT_EXCHANGE, config.fetchResultExchange().getName(),
                "结果交换机必须保持共用");

        Queue queue = config.fetchResultQueue();
        assertEquals(expectedQueue, queue.getName(), "结果队列 Bean 应使用隔离后的队列名");
        assertTrue(queue.isDurable(), "结果队列应保持持久化");

        DirectExchange exchange = config.fetchResultExchange();
        Binding binding = config.fetchResultBinding(queue, exchange);
        assertEquals(BASE_RESULT_EXCHANGE, binding.getExchange(), "绑定应指向共用结果交换机");
        assertEquals(expectedQueue, binding.getDestination(), "绑定目标应为隔离后的结果队列");
        assertEquals(expectedRoutingKey, binding.getRoutingKey(), "绑定路由键应为隔离后的结果路由键");
    }

    private static TaskProducerRabbitConfig configWithScope(String scope) {
        TaskProducerRabbitConfig config = new TaskProducerRabbitConfig();
        try {
            Field field = TaskProducerRabbitConfig.class.getDeclaredField("trafficScopeId");
            field.setAccessible(true);
            field.set(config, scope);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("设置 trafficScopeId 失败", e);
        }
        return config;
    }

    private static void withMinimalContext(String scope,
                                           java.util.function.Consumer<AnnotationConfigApplicationContext> assertions) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Map<String, Object> properties = new HashMap<>();
            properties.put("AF_LANE_TRAFFIC_SCOPE_ID", scope);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));

            context.register(MinimalRabbitConfig.class,
                    TaskProducerRabbitConfig.class,
                    FetchTaskStatusListener.class);
            FetchControlService fetchControlService = mock(FetchControlService.class);
            context.registerBean(FetchControlService.class, () -> fetchControlService);
            context.refresh();

            assertions.accept(context);
        }
    }

    private static void assertSpringContainerWiring(AnnotationConfigApplicationContext context,
                                                    String expectedQueue,
                                                    String expectedRoutingKey) {
        assertTrue(context.containsBean("taskProducerRabbitConfig"),
                "TaskProducerRabbitConfig 默认 Bean 名称应为 taskProducerRabbitConfig");
        assertNotNull(context.getBean(FetchTaskStatusListener.class));
        assertEquals(expectedQueue, context.getBean(TaskProducerRabbitConfig.class).fetchResultQueueName());

        Queue resultQueue = context.getBean("fetchResultQueue", Queue.class);
        Binding resultBinding = context.getBean("fetchResultBinding", Binding.class);
        DirectExchange resultExchange = context.getBean("fetchResultExchange", DirectExchange.class);
        assertEquals(expectedQueue, resultQueue.getName(),
                "容器创建的 fetchResultQueue Bean 应使用隔离后的队列名");
        assertEquals(BASE_RESULT_EXCHANGE, resultExchange.getName(),
                "容器创建的结果交换机必须保持共用");
        assertEquals(BASE_RESULT_EXCHANGE, resultBinding.getExchange());
        assertEquals(expectedQueue, resultBinding.getDestination());
        assertEquals(expectedRoutingKey, resultBinding.getRoutingKey(),
                "容器创建的 fetchResultBinding 应使用隔离后的结果路由键");

        RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
        List<MessageListenerContainer> containers = new ArrayList<>(registry.getListenerContainers());
        assertEquals(1, containers.size(), "应当恰好注册了一个抓取结果监听端点");
        MessageListenerContainer container = containers.get(0);
        assertTrue(container instanceof AbstractMessageListenerContainer,
                "监听容器应为 AbstractMessageListenerContainer，实际=" + container.getClass().getName());
        assertEquals(List.of(expectedQueue),
                Arrays.asList(((AbstractMessageListenerContainer) container).getQueueNames()),
                "监听端点绑定的队列名应经 Spring SpEL 解析为隔离后的结果队列名");
        assertFalse(container.isRunning(), "最小容器测试不应真正启动监听器连接 RabbitMQ");
    }

    /**
     * 最小容器配置：只启用 RabbitMQ 监听注解处理并提供一个不自动启动的容器工厂，
     * 用 mock ConnectionFactory 占位，避免连接真实 RabbitMQ。
     */
    @Configuration(proxyBeanMethods = false)
    @EnableRabbit
    static class MinimalRabbitConfig {

        @Bean
        ConnectionFactory connectionFactory() {
            return mock(ConnectionFactory.class);
        }

        @Bean
        SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(ConnectionFactory connectionFactory) {
            SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
            factory.setConnectionFactory(connectionFactory);
            factory.setAutoStartup(false);
            return factory;
        }
    }
}
