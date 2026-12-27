package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

/**
 * 运行事件归档实体，对应表 {@code alphafrog_agent_run_trace_event}。
 *
 * <p>保存现有事件裁剪前、凭据替换后的文本。幂等身份是 {@code (runId, seq)}：
 * 重复到达由数据库唯一约束与 {@code ON CONFLICT DO NOTHING} 只保留第一条。
 * 不设运行外键；运行删除后归档继续保留到各自 {@link #expiresAt} 到期。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunTraceEvent {

    /** 主键；插入后由数据库回填。 */
    private Long id;

    /** 运行编号，与现有事件表同宽。 */
    private String runId;

    /** 写入时的运行发起人副本。 */
    private String userId;

    /** 现有事件实际提交的序号，不重新分配。 */
    private Integer seq;

    /** 与现有持久事件一致的类型。 */
    private String eventType;

    /** 裁剪前文本，写库前已按现有规则替换凭据；不一定仍是合法 JSON。 */
    private String payloadJson;

    /** 正常写入固定为 {@code false}，表示此行不是现有大小规则生成的摘要。 */
    private Boolean payloadTruncated;

    /** 归档文本的 SHA-256 小写十六进制。 */
    private String payloadDigest;

    /** 从裁剪前原始 JSON 提取的调用编号；无效时为空。 */
    private String traceId;

    /** 本版固定为 {@code LIVE}。 */
    private String source;

    /** 规范行的逻辑去重键；普通追加为空。 */
    private String dedupeKey;

    /** 现有事件规范行的 {@code created_at}。 */
    private OffsetDateTime occurredAt;

    /** 归档写入事务的数据库时间。 */
    private OffsetDateTime archivedAt;

    /** 记录到期时间，等于 {@link #occurredAt} 加上写入时保留天数。 */
    private OffsetDateTime expiresAt;
}
