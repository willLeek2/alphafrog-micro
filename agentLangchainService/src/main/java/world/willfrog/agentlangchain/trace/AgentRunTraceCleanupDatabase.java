package world.willfrog.agentlangchain.trace;

/**
 * 运行轨迹到期清理任务使用的数据库端口。
 *
 * <p>清理必须在同一条专用连接上持有会话级咨询锁并分批提交短事务，所以这里把「打开锁会话」
 * 与「会话内的批次删除、到期计数、关闭释放」封装成两个小接口。单元测试可以用内存实现
 * 验证任务循环、日志和异常处理，不需要启动真实 PostgreSQL。</p>
 *
 * <p>接口方法使用非受检异常：连接获取、SQL 执行失败都以 {@link RuntimeException} 抛出，
 * 由调用方统一记录清理失败日志并结束本轮。</p>
 */
public interface AgentRunTraceCleanupDatabase {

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
         * 在一个独立短事务里设置本地超时并删除一批长期明细到期行。
         *
         * @param batchSize         本批最多删除行数
         * @param lockTimeoutMs     {@code lock_timeout}，毫秒
         * @param statementTimeoutMs {@code statement_timeout}，毫秒
         * @return 本批实际删除行数
         */
        long deleteDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs);

        /**
         * 统计长期明细表当前剩余已到期行数，供达到单次批次上限时写 {@code remainingDueRows}。
         *
         * @param lockTimeoutMs     {@code lock_timeout}，毫秒
         * @param statementTimeoutMs {@code statement_timeout}，毫秒
         */
        long countDue(long lockTimeoutMs, long statementTimeoutMs);

        /**
         * 在一个独立短事务里设置本地超时并删除一批归档事件到期行。
         */
        long deleteArchiveEventDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs);

        /**
         * 统计归档事件表当前剩余已到期行数。
         */
        long countArchiveEventDue(long lockTimeoutMs, long statementTimeoutMs);

        /**
         * 释放咨询锁并关闭专用连接；实现不得向外抛出异常掩盖本轮结果。
         */
        @Override
        void close();
    }
}
