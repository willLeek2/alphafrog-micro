package world.willfrog.alphafrogmicro.frontend.service;

import java.util.Map;

/**
 * 抓取任务控制面的审计记录接口（平台 05 审计能力接入点）。
 *
 * <p>本版本（平台 01）平台 05 的审计表还没有建，所以默认实现是
 * {@link NoopFetchAuditRecorder}，只打调试日志、不落库。等平台 05 提供表结构和写入服务后，
 * 只需要把默认实现换掉即可，各写操作点已经在事务内调用 {@link #record}。</p>
 *
 * <p>动作名（action）和目标类型（targetType）按 impl-contract.md 第 5 节「审计调用点」约定。</p>
 */
public interface FetchAuditRecorder {

    String ACTION_FETCH_JOB_CREATE = "FETCH_JOB_CREATE";
    String ACTION_FETCH_JOB_CANCEL = "FETCH_JOB_CANCEL";
    String ACTION_FETCH_JOB_DELETE = "FETCH_JOB_DELETE";
    String ACTION_FETCH_JOB_RETRY_FAILURES = "FETCH_JOB_RETRY_FAILURES";
    String ACTION_FETCH_TASK_CREATE = "FETCH_TASK_CREATE";
    String ACTION_FETCH_TASK_RETRY = "FETCH_TASK_RETRY";

    String TARGET_FETCH_JOB = "FETCH_JOB";
    String TARGET_FETCH_TASK = "FETCH_TASK";

    /**
     * 记录一条管理员写操作审计。
     *
     * @param action     动作名，使用本接口常量
     * @param targetType 目标类型（FETCH_JOB / FETCH_TASK）
     * @param targetId   目标标识（jobUuid 或 taskUuid）
     * @param operator   操作人（管理员登录名，旧流程没有操作人时可传空字符串）
     * @param detail     补充细节（只放可公开字段，不要放敏感信息）
     */
    void record(String action, String targetType, String targetId, String operator, Map<String, Object> detail);
}
