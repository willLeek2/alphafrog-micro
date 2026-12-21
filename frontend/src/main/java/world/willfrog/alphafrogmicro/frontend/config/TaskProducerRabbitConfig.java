package world.willfrog.alphafrogmicro.frontend.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.alphafrogmicro.common.lane.LaneQueueNames;

@Configuration
public class TaskProducerRabbitConfig {

    public static final String FETCH_EXCHANGE = "fetch.exchange";
    public static final String FETCH_TASK_ROUTING_KEY = "fetch.task";
    public static final String FETCH_TASK_QUEUE = "fetch.task.queue.domesticFetchService";

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String trafficScopeId;

    public String fetchTaskRoutingKey() {
        return LaneQueueNames.qualify(FETCH_TASK_ROUTING_KEY, trafficScopeId);
    }

    public String fetchTaskQueueName() {
        return LaneQueueNames.qualify(FETCH_TASK_QUEUE, trafficScopeId);
    }

    public static final String FETCH_RESULT_EXCHANGE = "fetch.result.exchange";
    public static final String FETCH_RESULT_QUEUE = "fetch.result.queue.frontend";
    public static final String FETCH_RESULT_ROUTING_KEY = "fetch.result";

    public String fetchResultQueueName() {
        return LaneQueueNames.qualify(FETCH_RESULT_QUEUE, trafficScopeId);
    }

    public String fetchResultRoutingKey() {
        return LaneQueueNames.qualify(FETCH_RESULT_ROUTING_KEY, trafficScopeId);
    }

    @Bean
    public DirectExchange fetchExchange() {
        return new DirectExchange(FETCH_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange fetchResultExchange() {
        return new DirectExchange(FETCH_RESULT_EXCHANGE, true, false);
    }

    @Bean
    public Queue fetchResultQueue() {
        return QueueBuilder.durable(fetchResultQueueName()).build();
    }

    @Bean
    public Binding fetchResultBinding(Queue fetchResultQueue, DirectExchange fetchResultExchange) {
        return BindingBuilder.bind(fetchResultQueue).to(fetchResultExchange).with(fetchResultRoutingKey());
    }
}
