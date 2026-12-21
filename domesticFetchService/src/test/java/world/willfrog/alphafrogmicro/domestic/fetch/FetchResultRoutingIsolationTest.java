package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.config.DomesticFetchRabbitConfig;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagAnnouncementFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagResearchReportFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.TiingoUsMarketFetchJob;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 执行侧抓取结果路由键的泳道隔离测试。
 *
 * <p>背景：v1.7 平台 01 验收发现候选泳道 {@code v17-platform01} 发出的结果消息仍使用共享路由键
 * {@code fetch.result}，被主实例旧版 frontend 的共享结果队列消费，导致候选泳道批次的
 * {@code finished_at} 被清空。本次修复要求：结果交换机继续保持共用
 * {@code fetch.result.exchange}，结果路由键和结果队列名一样按 {@code AF_LANE_TRAFFIC_SCOPE_ID}
 * 隔离。</p>
 *
 * <p>本测试覆盖两类验证：</p>
 * <ol>
 *   <li>直接调用 {@link FetchTopicConsumer#sendResultPayload} 验证空 scope 与泳道 scope 下实际发送的
 *       exchange / routingKey；</li>
 *   <li>用最小 Spring 容器真实创建 {@link DomesticFetchRabbitConfig} 与 {@link FetchTopicConsumer}，
 *       不连接 RabbitMQ、数据库、Nacos、Redis，确认容器启动成功、监听端点绑定到隔离后的任务队列，
 *       并由容器注入的 {@code trafficScopeId} 生成正确的结果路由键。</li>
 * </ol>
 */
class FetchResultRoutingIsolationTest {

    private static final String LANE_SCOPE = "v17-platform01";
    private static final String BASE_TASK_QUEUE = "fetch.task.queue.domesticFetchService";
    private static final String BASE_RESULT_EXCHANGE = "fetch.result.exchange";
    private static final String BASE_RESULT_ROUTING_KEY = "fetch.result";
    private static final String TASK_UUID = "task-1";

    @Test
    void sendResultPayloadKeepsOriginalRoutingKeyWhenScopeEmpty() throws Exception {
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        FetchTopicConsumer consumer = newConsumer(rabbitTemplate, "");

        sendResultPayload(consumer, TASK_UUID, resultPayload());

        assertSentExchangeAndRoutingKey(rabbitTemplate, BASE_RESULT_ROUTING_KEY);
    }

    @Test
    void sendResultPayloadUsesQualifiedRoutingKeyInLaneScope() throws Exception {
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        FetchTopicConsumer consumer = newConsumer(rabbitTemplate, LANE_SCOPE);

        sendResultPayload(consumer, TASK_UUID, resultPayload());

        assertSentExchangeAndRoutingKey(rabbitTemplate, BASE_RESULT_ROUTING_KEY + "." + LANE_SCOPE);
    }

    @Test
    void minimalContainerStartsWithOriginalResultRoutingKeyWhenScopeEmpty() {
        withMinimalContainer("", (context, rabbitTemplate) -> {
            assertContainerWiring(context, rabbitTemplate,
                    BASE_TASK_QUEUE, BASE_RESULT_ROUTING_KEY);
        });
    }

    @Test
    void minimalContainerStartsWithQualifiedResultRoutingKeyInLaneScope() {
        withMinimalContainer(LANE_SCOPE, (context, rabbitTemplate) -> {
            assertContainerWiring(context, rabbitTemplate,
                    BASE_TASK_QUEUE + "." + LANE_SCOPE,
                    BASE_RESULT_ROUTING_KEY + "." + LANE_SCOPE);
        });
    }

    private static void assertContainerWiring(AnnotationConfigApplicationContext context,
                                              RabbitTemplate rabbitTemplate,
                                              String expectedTaskQueue,
                                              String expectedResultRoutingKey) {
        assertTrue(context.containsBean("domesticFetchRabbitConfig"),
                "DomesticFetchRabbitConfig 默认 Bean 名称应为 domesticFetchRabbitConfig");
        assertTrue(context.containsBean("fetchTopicConsumer"),
                "FetchTopicConsumer 默认 Bean 名称应为 fetchTopicConsumer");
        assertNotNull(context.getBean(DomesticFetchRabbitConfig.class));
        FetchTopicConsumer consumer = context.getBean(FetchTopicConsumer.class);
        assertNotNull(consumer);

        // 结果交换机仍为共用的 fetch.result.exchange
        DomesticFetchRabbitConfig rabbitConfig = context.getBean(DomesticFetchRabbitConfig.class);
        assertEquals(BASE_RESULT_EXCHANGE, rabbitConfig.fetchResultExchange().getName());
        // 任务队列仍按原有方式隔离
        Queue taskQueue = context.getBean("fetchTaskQueue", Queue.class);
        assertEquals(expectedTaskQueue, taskQueue.getName());

        // 监听端点通过 #{@fetchTaskQueue.name} 解析到隔离后的任务队列，且未真正启动连接 RabbitMQ
        RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
        List<MessageListenerContainer> containers = new ArrayList<>(registry.getListenerContainers());
        assertEquals(1, containers.size(), "最小容器应恰好注册一个抓取任务监听端点");
        MessageListenerContainer container = containers.get(0);
        assertTrue(container instanceof AbstractMessageListenerContainer,
                "监听容器应为 AbstractMessageListenerContainer，实际=" + container.getClass().getName());
        assertEquals(List.of(expectedTaskQueue),
                Arrays.asList(((AbstractMessageListenerContainer) container).getQueueNames()),
                "监听端点绑定的队列名应经 Spring SpEL 解析为隔离后的任务队列名");
        assertFalse(container.isRunning(), "最小容器测试不应真正启动监听器连接 RabbitMQ");

        // 用容器里创建的消费者实例走真实 sendResultPayload 路径，验证容器注入的 trafficScopeId 生效
        try {
            sendResultPayload(consumer, TASK_UUID, resultPayload());
        } catch (Exception e) {
            throw new IllegalStateException("调用 sendResultPayload 失败", e);
        }
        assertSentExchangeAndRoutingKey(rabbitTemplate, expectedResultRoutingKey);
    }

    private static void assertSentExchangeAndRoutingKey(RabbitTemplate rabbitTemplate,
                                                        String expectedRoutingKey) {
        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rabbitTemplate).convertAndSend(
                eq(BASE_RESULT_EXCHANGE), eq(expectedRoutingKey), bodyCaptor.capture());
        JSONObject sent = JSONObject.parseObject(bodyCaptor.getValue());
        assertEquals("result", sent.getString("event"));
        assertEquals(TASK_UUID, sent.getString("task_uuid"));
    }

    private static void sendResultPayload(FetchTopicConsumer consumer, String taskUuid, JSONObject payload)
            throws Exception {
        Method method = FetchTopicConsumer.class.getDeclaredMethod(
                "sendResultPayload", String.class, JSONObject.class);
        method.setAccessible(true);
        method.invoke(consumer, taskUuid, payload);
    }

    private static JSONObject resultPayload() {
        JSONObject payload = new JSONObject();
        payload.put("event", "result");
        payload.put("task_uuid", TASK_UUID);
        return payload;
    }

    private static FetchTopicConsumer newConsumer(RabbitTemplate rabbitTemplate, String trafficScopeId) {
        FetchTopicConsumer consumer = new FetchTopicConsumer(
                mock(DomesticIndexFetchServiceImpl.class),
                mock(DomesticFundFetchServiceImpl.class),
                mock(DomesticStockFetchServiceImpl.class),
                mock(DomesticTradeCalendarFetchService.class),
                mock(RagAnnouncementFetchJob.class),
                mock(RagResearchReportFetchJob.class),
                mock(TiingoUsMarketFetchJob.class),
                rabbitTemplate,
                mock(FetchTaskParamResolver.class),
                mock(TushareRequestTraceService.class),
                mock(FetchTaskLeaseManager.class),
                mock(FetchAttemptHeartbeatDao.class),
                FetchTestSupport.configReturning(AdminFetchSettings.DEFAULT));
        try {
            Field field = FetchTopicConsumer.class.getDeclaredField("trafficScopeId");
            field.setAccessible(true);
            field.set(consumer, trafficScopeId);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("设置 trafficScopeId 失败", e);
        }
        return consumer;
    }

    private static void withMinimalContainer(String scope,
                                             java.util.function.BiConsumer<AnnotationConfigApplicationContext,
                                                     RabbitTemplate> assertions) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Map<String, Object> properties = new HashMap<>();
            properties.put("AF_LANE_TRAFFIC_SCOPE_ID", scope);
            properties.put("spring.rabbitmq.listener.simple.auto-startup", "false");
            properties.put("af.fetch.concurrency", "1");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));

            context.register(MinimalRabbitListenerConfig.class,
                    DomesticFetchRabbitConfig.class,
                    FetchTopicConsumer.class);
            context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
            RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
            // DomesticFetchRabbitConfig 自身会创建名为 rabbitTemplate 的 Bean（用 mock ConnectionFactory，不建立连接）；
            // 这里注册一个主 Bean 供 FetchTopicConsumer 注入，便于断言实际发送的 exchange / routingKey。
            context.registerBean("mockRabbitTemplate", RabbitTemplate.class, () -> rabbitTemplate,
                    definition -> definition.setPrimary(true));

            context.registerBean(DomesticIndexFetchServiceImpl.class,
                    () -> mock(DomesticIndexFetchServiceImpl.class));
            context.registerBean(DomesticFundFetchServiceImpl.class,
                    () -> mock(DomesticFundFetchServiceImpl.class));
            context.registerBean(DomesticStockFetchServiceImpl.class,
                    () -> mock(DomesticStockFetchServiceImpl.class));
            context.registerBean(DomesticTradeCalendarFetchService.class,
                    () -> mock(DomesticTradeCalendarFetchService.class));
            context.registerBean(RagAnnouncementFetchJob.class,
                    () -> mock(RagAnnouncementFetchJob.class));
            context.registerBean(RagResearchReportFetchJob.class,
                    () -> mock(RagResearchReportFetchJob.class));
            context.registerBean(TiingoUsMarketFetchJob.class,
                    () -> mock(TiingoUsMarketFetchJob.class));
            context.registerBean(FetchTaskParamResolver.class,
                    () -> mock(FetchTaskParamResolver.class));
            context.registerBean(TushareRequestTraceService.class,
                    () -> mock(TushareRequestTraceService.class));
            context.registerBean(FetchTaskLeaseManager.class,
                    () -> mock(FetchTaskLeaseManager.class));
            context.registerBean(FetchAttemptHeartbeatDao.class,
                    () -> mock(FetchAttemptHeartbeatDao.class));
            context.registerBean(AdminFetchConfig.class,
                    () -> FetchTestSupport.configReturning(AdminFetchSettings.DEFAULT));

            context.refresh();

            assertions.accept(context, rabbitTemplate);
        }
    }

    /**
     * 最小容器配置：只启用 RabbitMQ 监听注解处理；容器工厂由 {@link DomesticFetchRabbitConfig} 提供，
     * 并通过 {@code spring.rabbitmq.listener.simple.auto-startup=false} 禁止自动启动，避免连接真实 RabbitMQ。
     */
    @Configuration(proxyBeanMethods = false)
    @EnableRabbit
    static class MinimalRabbitListenerConfig {
    }
}
