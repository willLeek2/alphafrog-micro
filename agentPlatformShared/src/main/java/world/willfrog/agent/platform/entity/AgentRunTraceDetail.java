package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

/**
 * 运行轨迹长期明细实体，对应表 {@code alphafrog_agent_run_trace_detail}。
 *
 * <p>一次逻辑调用的每一类内容按固定长度切成多个分片，每个分片一行。幂等身份是
 * {@code (runId, traceId, contentType, chunkNo)}：重复到达（调用方重试、补写重放、
 * 同步失败与异步终态重复触发）由数据库唯一约束与 {@code ON CONFLICT DO NOTHING} 只保留第一条。</p>
 *
 * <p>本实体不包含 {@code userId}，也不设指向运行表的外键；运行被删除后明细继续保留到各自
 * {@link #expiresAt} 到期。写入前内容已完成凭据脱敏、按上限截断与分片，本实体只负责承载落库字段。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunTraceDetail {

    /** 主键；插入后由数据库回填。 */
    private Long id;

    /** 运行编号，与 {@code alphafrog_agent_run.id} 同宽。 */
    private String runId;

    /** 调用序号，只用于排序、不保证连续；同一 {@code traceId} 的六类内容共用同一值。 */
    private Long callSeq;

    /** 调用编号：模型调用用 llmTraceId，工具调用用持久化工具调用编号。 */
    private String traceId;

    /** 内容类型英文短码，取值见 {@link AgentRunTraceContentType}。 */
    private String contentType;

    /** 分片序号，从 0 开始。 */
    private Integer chunkNo;

    /** 该内容的总分片数。 */
    private Integer chunkTotal;

    /** 分片文本（已脱敏、已按上限截断）。 */
    private String content;

    /** 该内容是否被配置上限截断；同一内容的所有分片取相同值。 */
    private Boolean contentTruncated;

    /** 调用完成或内容产生时的服务端时间；保留期从该时间起算。 */
    private OffsetDateTime occurredAt;

    /** 记录到期时间，等于准备负载时的热配置保留天数加到 {@link #occurredAt}。 */
    private OffsetDateTime expiresAt;

    /** 写库时间；为空时由数据库当前时间填充。 */
    private OffsetDateTime createdAt;
}
