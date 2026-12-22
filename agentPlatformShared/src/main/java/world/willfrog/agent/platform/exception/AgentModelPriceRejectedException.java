package world.willfrog.agent.platform.exception;

/**
 * 受控写入服务拒绝插入新单价版本，例如新生效时间早于该模型已有最大生效时间。
 */
public class AgentModelPriceRejectedException extends IllegalArgumentException {

    public AgentModelPriceRejectedException(String message) {
        super(message);
    }
}
