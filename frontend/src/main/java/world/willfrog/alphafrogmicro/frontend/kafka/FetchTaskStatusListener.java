package world.willfrog.alphafrogmicro.frontend.kafka;

import com.alibaba.fastjson2.JSONObject;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.frontend.config.TaskProducerRabbitConfig;
import world.willfrog.alphafrogmicro.frontend.service.FetchControlService;

/**
 * 抓取结果消息监听器（队列名由 {@link TaskProducerRabbitConfig#fetchResultQueueName()} 按流量范围隔离，
 * 基础队列名为 {@code fetch.result.queue.frontend}）。
 *
 * <p>v1.7 起本类只做两件事：解析 JSON、交给 {@link FetchControlService#recordAttemptResult} 处理所有
 * 数据库/内存状态流转（带 attempt_uuid 的新结果消息、event=started 开始事件、不带 attempt_uuid 的旧 v1
 * 兼容结果消息都由控制服务处理）。</p>
 *
 * <p>确认策略（impl-contract.md 第 4.3 节）：永远手动 ack——即使处理异常或消息缺少 task_uuid/格式损坏，
 * 也只记日志并 ack，不 nack、不重新入队，避免坏消息或不可避免的异常无限重试堵住队列。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FetchTaskStatusListener {

    private static final int MAX_MESSAGE_LOG_LENGTH = 2000;

    private final FetchControlService fetchControlService;

    @RabbitListener(queues = "#{@taskProducerRabbitConfig.fetchResultQueueName()}")
    public void listenFetchTaskStatus(String message,
                                      Channel channel,
                                      @Header(AmqpHeaders.DELIVERY_TAG) long tag) {
        try {
            if (log.isDebugEnabled()) {
                log.debug("Received fetch task status raw message len={} payload={}",
                        message == null ? 0 : message.length(), trimMessage(message));
            }
            if (message == null || message.isBlank()) {
                log.warn("收到空的抓取结果消息，忽略");
            } else {
                JSONObject payload;
                try {
                    payload = JSONObject.parseObject(message);
                } catch (Exception parseError) {
                    log.error("抓取结果消息不是合法 JSON，忽略并确认消息: {}", trimMessage(message), parseError);
                    payload = null;
                }
                if (payload != null) {
                    fetchControlService.recordAttemptResult(payload);
                }
            }
        } catch (Exception e) {
            // 控制服务内部已捕获大部分异常；这里兜底：记录日志后仍然 ack，不重新入队
            log.error("处理抓取结果消息失败（已确认消息，不重新入队）: {}", trimMessage(message), e);
        } finally {
            acknowledge(channel, tag);
        }
    }

    private void acknowledge(Channel channel, long tag) {
        if (channel == null) {
            return;
        }
        try {
            channel.basicAck(tag, false);
        } catch (Exception ackException) {
            log.error("确认抓取结果消息失败 tag={}", tag, ackException);
        }
    }

    private String trimMessage(String message) {
        if (message == null) {
            return "";
        }
        if (message.length() <= MAX_MESSAGE_LOG_LENGTH) {
            return message;
        }
        return message.substring(0, MAX_MESSAGE_LOG_LENGTH)
                + "...(truncated, total_len=" + message.length() + ")";
    }
}
