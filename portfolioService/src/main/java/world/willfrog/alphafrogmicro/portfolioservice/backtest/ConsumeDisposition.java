package world.willfrog.alphafrogmicro.portfolioservice.backtest;

/**
 * 回测消息消费后的确认方式。
 */
public enum ConsumeDisposition {
    ACK,
    NACK_NO_REQUEUE
}
