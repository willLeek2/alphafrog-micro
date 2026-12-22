package world.willfrog.agentlangchain.cost;

import java.time.OffsetDateTime;

/**
 * 模型调用成本到期清理任务使用的数据库端口。
 *
 * <p>清理必须在同一条专用连接上持有会话级咨询锁并分批提交短事务。单元测试可以用内存实现
 * 验证任务循环，不需要启动真实 PostgreSQL。</p>
 */
public interface AgentLlmCallCostCleanupDatabase {

    /**
     * 打开一条清理专用连接并尝试获取会话级咨询锁。
     *
     * @param lockKey 固定的咨询锁键（bigint）
     * @return 已持有咨询锁的会话；锁被其他连接占用时返回 {@code null}，连接已关闭
     */
    Session openLockedSession(long lockKey);

    /** 持有一条专用连接和会话级咨询锁的清理会话。 */
    interface Session extends AutoCloseable {

        /**
         * 在一个独立短事务里设置本地超时，先归档一批到期行再删除原表对应行。
         *
         * @param cutoff            {@code called_at} 早于该时刻的行视为到期
         * @param batchSize         本批最多处理行数
         * @param lockTimeoutMs     {@code lock_timeout}，毫秒
         * @param statementTimeoutMs {@code statement_timeout}，毫秒
         * @return 本批实际删除行数
         */
        long archiveAndDeleteDueBatch(OffsetDateTime cutoff,
                                      int batchSize,
                                      long lockTimeoutMs,
                                      long statementTimeoutMs);

        /**
         * 统计当前剩余到期行数，供达到单次批次上限时写 {@code remainingDueRows}。
         */
        long countDue(OffsetDateTime cutoff, long lockTimeoutMs, long statementTimeoutMs);

        /**
         * 释放咨询锁并关闭专用连接；实现不得向外抛出异常掩盖本轮结果。
         */
        @Override
        void close();
    }
}
