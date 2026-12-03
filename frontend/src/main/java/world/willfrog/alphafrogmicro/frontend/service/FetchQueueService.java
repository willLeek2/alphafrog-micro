package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.frontend.config.TaskProducerRabbitConfig;

import java.util.Properties;

@Service
@RequiredArgsConstructor
@Slf4j
public class FetchQueueService {

    private final RabbitTemplate rabbitTemplate;
    private final TaskProducerRabbitConfig taskProducerRabbitConfig;

    public FetchQueueStats getFetchQueueStats() {
        String queueName = taskProducerRabbitConfig.fetchTaskQueueName();
        try {
            Properties props = rabbitTemplate.execute(channel -> {
                var declareOk = channel.queueDeclarePassive(queueName);
                Properties p = new Properties();
                p.put("messageCount", declareOk.getMessageCount());
                p.put("consumerCount", declareOk.getConsumerCount());
                return p;
            });
            int messageCount = props != null ? (int) props.get("messageCount") : 0;
            int consumerCount = props != null ? (int) props.get("consumerCount") : 0;
            return new FetchQueueStats(queueName, messageCount, consumerCount);
        } catch (Exception e) {
            log.error("Failed to fetch queue stats", e);
            throw new RuntimeException("Failed to fetch queue stats", e);
        }
    }

    public record FetchQueueStats(String queue, long pending, int consumers) {
    }
}
