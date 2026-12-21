package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;

import java.util.Map;

/**
 * 把平台 01 已埋好的抓取写操作审计调用点接到人工操作审计表。
 * 调用发生在业务写入同一事务内，插入失败则整笔回滚。
 */
@Component
@Primary
@RequiredArgsConstructor
public class DbFetchAuditRecorder implements FetchAuditRecorder {

    private final AdminOperationAuditService adminOperationAuditService;

    @Override
    public void record(String action, String targetType, String targetId, String operator, Map<String, Object> detail) {
        adminOperationAuditService.recordFetchAction(action, targetType, targetId, operator, detail);
    }
}
