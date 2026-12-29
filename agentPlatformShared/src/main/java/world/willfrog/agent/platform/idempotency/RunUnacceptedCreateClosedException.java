package world.willfrog.agent.platform.idempotency;

/**
 * 幂等键读回时发现上一次创建已被「未受理关闭」：原运行已关闭为 FAILED 且 last_error 带固定前缀
 * {@code unaccepted_create_closed:}，不能当作成功读回，也不能新建第二条运行。
 */
public class RunUnacceptedCreateClosedException extends IllegalStateException {

    public RunUnacceptedCreateClosedException(String message) {
        super(message);
    }
}
