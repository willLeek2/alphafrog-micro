package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 任务/批次生命周期事件写入器（表 {@code alphafrog_admin_fetch_task_event}）。
 *
 * <p>写入规则（负责人 2026-12-19 硬要求）：事件写入必须和「带原状态条件的更新」在同一个事务里，
 * 并且只有条件更新影响行数等于 1 时才调用本类；更新影响 0 行（迟到/重复结果）只记日志，
 * 不写事件表。所以本类不做自己的事务，直接使用调用方当前事务；插入失败会抛出异常让事务回滚。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FetchEventRecorder {

    private final AdminFetchTaskEventDao adminFetchTaskEventDao;

    public void record(String jobUuid, String taskUuid, Integer attemptNo,
                       FetchTaskEventType type, Map<String, Object> payload, String actor) {
        record(jobUuid, taskUuid, attemptNo, type.name(), payload, actor);
    }

    /**
     * 写一条事件。
     *
     * @param jobUuid   所属批次；旧 v1 单任务没有批次时允许为 null
     * @param taskUuid  任务标识；批次级事件（如 STOPPED_BY_FAILURE_THRESHOLD）为 null
     * @param attemptNo 尝试序号，可为 null
     * @param eventType 事件类型字符串（一般用 {@link FetchTaskEventType#name()}）
     * @param payload   事件内容 Map，会序列化成 JSON；可为 null
     * @param actor     触发人（管理员登录名或 SYSTEM），可为 null
     */
    public void record(String jobUuid, String taskUuid, Integer attemptNo,
                       String eventType, Map<String, Object> payload, String actor) {
        AdminFetchTaskEvent event = new AdminFetchTaskEvent();
        event.setEventId(UUID.randomUUID().toString());
        event.setJobUuid(jobUuid);
        event.setTaskUuid(taskUuid);
        event.setAttemptNo(attemptNo);
        event.setEventType(eventType);
        event.setPayload(payload == null ? null : JSON.toJSONString(payload));
        event.setActor(actor);
        event.setCreatedAt(OffsetDateTime.now());
        adminFetchTaskEventDao.insert(event);
    }
}
