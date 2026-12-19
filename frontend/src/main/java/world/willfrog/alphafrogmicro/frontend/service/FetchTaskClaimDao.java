package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 派发原子认领用的行锁查询（PostgreSQL {@code SELECT ... FOR UPDATE SKIP LOCKED}）。
 *
 * <p>为什么放在 frontend 而不是 common 的 MyBatis DAO：负责人 2026-12-19 裁定原子认领方式为
 * PostgreSQL 的 {@code SELECT ... FOR UPDATE SKIP LOCKED}，需要在一个事务里锁住待派发的任务行、
 * 确认没有活跃尝试后插入 PENDING 尝试，提交事务后再入队。该查询只读任务表主键/标识，
 * 由控制面自己用 JdbcTemplate 执行，避免改动 W1 负责的 agentPlatformShared 文件。</p>
 *
 * <p>必须在 Spring 事务内调用，否则行锁会在语句结束后立即释放，起不到认领作用。</p>
 */
@Repository
@RequiredArgsConstructor
public class FetchTaskClaimDao {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 尝试锁住指定任务行（跳过已被其他事务锁住的行）。只锁 status 仍为 PENDING 的任务。
     *
     * @param taskUuid 任务标识
     * @return true 表示已成功锁住这一行（且当前状态是 PENDING）；false 表示行不存在、
     *         状态不是 PENDING，或正被另一个事务锁着（SKIP LOCKED 直接跳过）
     */
    public boolean lockPendingTaskRowSkipLocked(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return false;
        }
        List<Long> ids = jdbcTemplate.query(
                "SELECT id FROM alphafrog_admin_fetch_task " +
                        "WHERE task_uuid = ? AND status = 'PENDING' " +
                        "FOR UPDATE SKIP LOCKED",
                (rs, rowNum) -> rs.getLong(1),
                taskUuid);
        return ids != null && !ids.isEmpty();
    }
}
