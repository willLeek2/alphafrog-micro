package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StrategyBacktestConsumerTest {

    @Mock
    private BacktestRunLifecycle lifecycle;
    @Mock
    private Channel channel;

    private StrategyBacktestConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new StrategyBacktestConsumer(new ObjectMapper(), lifecycle);
    }

    @Test
    void acksWhenLifecycleReturnsAck() throws Exception {
        when(lifecycle.handle(any())).thenReturn(ConsumeDisposition.ACK);

        consumer.onMessage("{\"runId\":41,\"strategyId\":7,\"userId\":\"user-1\"}", channel, 9L);

        verify(channel).basicAck(9L, false);
        verify(channel, never()).basicNack(eq(9L), eq(false), eq(false));
    }

    @Test
    void nacksWithoutRequeueWhenLifecycleReturnsNack() throws Exception {
        when(lifecycle.handle(any())).thenReturn(ConsumeDisposition.NACK_NO_REQUEUE);

        consumer.onMessage("{\"runId\":41,\"strategyId\":7,\"userId\":\"user-1\"}", channel, 9L);

        verify(channel).basicNack(9L, false, false);
        verify(channel, never()).basicAck(eq(9L), eq(false));
    }

    @Test
    void acksFailedRunWrittenByLifecycle() throws Exception {
        when(lifecycle.handle(any())).thenReturn(ConsumeDisposition.ACK);

        consumer.onMessage("{\"runId\":41,\"strategyId\":7,\"userId\":\"user-1\"}", channel, 3L);

        verify(lifecycle).handle(new StrategyBacktestRunEvent(41L, 7L, "user-1"));
        verify(channel).basicAck(3L, false);
    }

    @Test
    void nacksWithoutRequeueWhenMessageIsInvalid() throws Exception {
        consumer.onMessage("not-json", channel, 4L);

        verify(lifecycle, never()).handle(any());
        verify(channel).basicNack(4L, false, false);
    }
}
