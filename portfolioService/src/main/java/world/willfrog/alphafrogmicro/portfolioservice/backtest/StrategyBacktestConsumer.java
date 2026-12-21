package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@ConditionalOnProperty(name = "portfolio.backtest.consumer-enabled", havingValue = "true", matchIfMissing = true)
public class StrategyBacktestConsumer {

    private final ObjectMapper objectMapper;
    private final BacktestRunLifecycle lifecycle;

    public StrategyBacktestConsumer(ObjectMapper objectMapper, BacktestRunLifecycle lifecycle) {
        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
    }

    @RabbitListener(queues = "#{@backtestQueue.name}")
    public void onMessage(String message,
                          Channel channel,
                          @Header(AmqpHeaders.DELIVERY_TAG) long tag) {
        ConsumeDisposition disposition = ConsumeDisposition.NACK_NO_REQUEUE;
        try {
            StrategyBacktestRunEvent event = objectMapper.readValue(message, StrategyBacktestRunEvent.class);
            disposition = lifecycle.handle(event);
        } catch (Exception e) {
            log.error("Failed to consume backtest message: {}", message, e);
            disposition = ConsumeDisposition.NACK_NO_REQUEUE;
        } finally {
            try {
                if (disposition == ConsumeDisposition.ACK) {
                    channel.basicAck(tag, false);
                } else {
                    channel.basicNack(tag, false, false);
                }
            } catch (Exception ackException) {
                log.error("Failed to ack/nack backtest message", ackException);
            }
        }
    }
}
