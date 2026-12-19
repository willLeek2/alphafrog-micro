package world.willfrog.alphafrogmicro.frontend.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * {@link FetchAuditRecorder} 的默认空实现。
 *
 * <p>平台 05 审计表尚未创建（impl-contract.md 第 4.5 节、第 9 节待裁定事项），
 * 本版本只保留调用点并打调试日志，不真正写库。等平台 05 提供表与写入服务后替换本实现。</p>
 */
@Component
@Slf4j
public class NoopFetchAuditRecorder implements FetchAuditRecorder {

    @Override
    public void record(String action, String targetType, String targetId, String operator, Map<String, Object> detail) {
        if (log.isDebugEnabled()) {
            log.debug("[audit-noop] action={} targetType={} targetId={} operator={} detail={}",
                    action, targetType, targetId, operator, detail);
        }
    }
}
