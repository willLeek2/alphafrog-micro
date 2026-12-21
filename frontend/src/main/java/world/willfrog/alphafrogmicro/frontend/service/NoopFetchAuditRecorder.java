package world.willfrog.alphafrogmicro.frontend.service;

import lombok.extern.slf4j.Slf4j;

import java.util.Map;

/**
 * {@link FetchAuditRecorder} 的空实现，供测试或不写库的装配使用。
 * 生产默认实现是 {@link DbFetchAuditRecorder}。
 */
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
