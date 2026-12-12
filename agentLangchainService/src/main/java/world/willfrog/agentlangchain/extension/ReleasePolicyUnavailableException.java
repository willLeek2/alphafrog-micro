package world.willfrog.agentlangchain.extension;

/**
 * 验收扩展这一侧的放行策略读不出来、或者写法有歧义时抛出的中立异常。
 *
 * <p>生产源码不认识验收专用的异常类型，所以验收实现把那一类异常翻译成这个异常再往回抛。
 * 消息保留原文（形如 {@code acceptance_fixture_xxx: 说明}），节点失败原因与成员失败说明直接引用它。</p>
 */
public class ReleasePolicyUnavailableException extends RuntimeException {

    public ReleasePolicyUnavailableException(String detail) {
        super(detail);
    }

    public ReleasePolicyUnavailableException(String detail, Throwable cause) {
        super(detail, cause);
    }
}
