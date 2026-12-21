package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.config.AgentRunTraceProperties;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.entity.AgentRunTraceContentType;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;
import world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 运行轨迹长期留存明细写入服务（同步调用、数据库全部异步落库）。
 *
 * <h2>入口与调用方式</h2>
 * <p>模型调用入口（OpenRouter / DashScope / Finance 补记成功路径）与工具调用入口（ToolRouter 同步工具、
 * 异步等待成员终态、spawnSubAgent 内联创建）只调用本类的公开 {@code write*} 方法：</p>
 * <ul>
 *   <li>{@link #writeModelCall(String, String, OffsetDateTime, String, String, String, AgentRunTraceRawHttp)}
 *       一次提交一次成功模型调用的四类内容（PROMPT、REASONING、MODEL_OUTPUT、RAW_HTTP）；</li>
 *   <li>{@link #writeToolCall(String, String, OffsetDateTime, String, ToolOutputSource)} 与
 *       {@link #writeToolCallText(String, String, OffsetDateTime, String, String)} 一次提交一次工具调用的
 *       TOOL_PARAMS 与 TOOL_OUTPUT；同一调用编号的所有内容必须在同一次写入里提交，才能共用同一
 *       {@code call_seq} 与 {@code expires_at}。</li>
 * </ul>
 *
 * <p>入口方法只做参数校验、UTF-8 字节估算和非阻塞入队，<b>不访问数据库与 Redis、不睡眠、不在调用线程
 * 组装 RAW_HTTP JSON、不在调用线程按 {@code rawRef} 读取原文</b>。所有入口方法内部捕获 {@link Throwable}，
 * 绝不向调用方抛出；写入成功与否不影响原业务调用结果。内容的读取（压缩工具输出按 rawRef 读原文）、
 * RAW_HTTP 的 JSON 转义拼接、脱敏、截断、分片、调用序号分配与数据库写入全部在后台写入线程完成。</p>
 *
 * <h2>准备负载（后台写入线程）</h2>
 * <ol>
 *   <li>一次逻辑调用读取一次 {@link AgentRunTraceSettings#snapshot()} 与一次当前已知密钥值列表
 *       {@link AgentRunTraceSettings#platformModelApiKeys()}；</li>
 *   <li>每项内容先经 {@link AgentRunTraceCredentialMasker#maskWithResult} 脱敏；脱敏失败（含抛异常）
 *       时绝不写原文，改用固定占位符 {@code [REDACTED]} 并计 write.failure（reason=mask_failed）；</li>
 *   <li>再按热配置截断：MODEL_OUTPUT 仅在截断开关打开且 maxChars &gt; 0 时截断；RAW_HTTP 按
 *       rawHttpMaxChars；TOOL_OUTPUT 按 toolOutputMaxChars；PROMPT、REASONING、TOOL_PARAMS 不截断。
 *       截断格式沿用现有约定 {@code 前面部分 + "...[truncated]"}，截断时该内容所有分片
 *       {@code content_truncated=true}；压缩工具输出原文读取失败降级保存信封时同样标记为截断；
 *       压缩工具输出原文读取按本次快照的 toolOutputMaxChars 有界读取（传入读取上限
 *       {@code toolOutputMaxChars + 2}，多出的 2 个字符用于让写入服务判断「确实还有更多」并保留
 *       1 个字符判断代理对边界），读取结果超出上限时仍由本类统一截断并标记截断；</li>
 *   <li>按 100000 字符切片，切片边界不拆开代理对（surrogate pair）；</li>
 *   <li>计算 {@code expires_at = occurred_at + retentionDays}（允许 0 天，此时与 occurred_at 相等）；</li>
 *   <li>为本次逻辑调用分配一次 {@code call_seq}，同一 {@code trace_id} 的所有内容与分片共用该序号与
 *       同一 {@code expires_at}；重试与补写复用已准备好的负载，不重新分配。</li>
 * </ol>
 *
 * <h2>写入、失败与补写</h2>
 * <p>所有分片在同一个数据库事务内写入：事务开头先执行 {@code setLocalLockTimeout} 设置只对当前事务
 * 有效的本地锁等待超时（5 秒）与语句超时（30 秒），再按运行编号获取 PostgreSQL 事务级咨询锁，把同一
 * 运行的写入串行化；再统计该 {@code (run_id, trace_id)} 是否已有行，已有行时整笔按重复到达忽略
 * （插入 0 行，不插入任何新类型或新分片），避免同一调用编号二次到达时混入不同分片并拿到新序号；
 * 没有已有行时，在同一事务内用 {@code countByRunIdAndCallSeq} 核对本次待插入的 {@code call_seq} 是否已被
 * 同一运行的其它调用编号占用，撞号时事务返回会话内约定的哨兵值（不插入任何行），由外层循环在事务
 * 结束后重新向 {@link AgentRunTraceCallSeqAllocator} 申请序号（不在持有咨询锁或数据库事务时访问 Redis）、
 * 重建本次待插入行并重试事务，最多重新分配 {@value #MAX_CALL_SEQ_REASSIGN_ATTEMPTS} 次，不改动数据库
 * 已有行，也不改动已准备的负载，超过上限按写入失败处理；未撞号时调用
 * {@link AgentRunTraceDetailMapper#insertIgnoreBatch} 整笔写入。
 * 唯一约束冲突（{@code ON CONFLICT DO NOTHING}）视为成功并记录重复命中；整笔回滚失败后，把同一份
 * 已准备负载（脱敏、截断、分片、{@code call_seq}、{@code expires_at}、{@code content_truncated}
 * 全部固定）放进进程内待写队列。工作线程只执行一次写入尝试，不在工作线程睡眠或自动重试。</p>
 *
 * <p>补写触发器 {@link #backfillDuePendingPayloads()} 通过 {@code @Scheduled} 每分钟运行一次，
 * 只扫描进程内待写队列（每次最多检查 100 条），把未到期负载非阻塞提交给写入线程池后立即返回，
 * 不直接访问数据库。提交被写入线程池拒绝（队列已满）时，负载留在待写队列等待下一分钟，不丢失、
 * 不重复计补写失败。超过保留窗口仍未写入的负载被移除并计 backfill.failure（reason=expired）：
 * 含 RAW_HTTP 的负载保留窗口为 {@code pendingRetentionHoursRawHttp}（默认 2 小时），其余为
 * {@code pendingRetentionHoursOther}（默认 24 小时）。补写成功移除并计 backfill.success；
 * 补写再次写入失败保留在待写队列并计 backfill.failure（reason=db_error），不计入 write.failure。</p>
 *
 * <h2>队列上限、字节估算与内存最坏占用</h2>
 * <p>写入任务队列受 {@code queueMaxBytes}（默认 64 MB）与 {@code queueMaxItems}（默认 2000）双上限约束；
 * 待写队列受 {@code pendingMaxBytes}（默认 64 MB）与 {@code pendingMaxItems}（默认 1000）双上限约束。
 * 满时一律丢弃新任务/新失败负载并计失败指标与限频率结构化日志，不阻塞调用线程、不淘汰已有负载。</p>
 *
 * <p>字节估算口径为「字符串 UTF-8 字节数 + 固定开销」：任务估算含 {@code TASK_FIXED_OVERHEAD_BYTES}
 * 与请求头/响应头每项的开销；已准备负载按最终行文本的 UTF-8 字节数 + 每行 {@code ROW_FIXED_OVERHEAD_BYTES}
 * + 任务固定开销计算。注意两处瞬时内存放大：</p>
 * <ul>
 *   <li>写入线程组装 RAW_HTTP JSON 的瞬间，原始片段与拼好的 JSON 同时存在，单条负载瞬时内存约为
 *       估算值的<b>两倍</b>；</li>
 *   <li>压缩工具输出按 rawRef 读取原文时，压缩信封、读取回调返回的原文与脱敏后的副本可能同时存在；
 *       入口估算只计入信封与 rawRef（无法预知原文大小），原文部分按固定开销近似。读取回调按本次快照的
 *       {@code toolOutputMaxChars + 2} 有界读取，不再为判断截断而读完整个原文。</li>
 * </ul>
 * <p>字节估算按原始字符串的 UTF-8 字节数计算，未单独计入 JSON 转义后的膨胀；队列容量按约 2 倍的
 * 最坏占用设防，并在运维说明和文档中写明。</p>
 * <p>默认两个队列各 64 MB，最坏排队占用约 128 MB，另加在途 2 个任务与上述瞬时副本；部署环境
 * {@code agentLangchainService} 容器堆为 1 GB 时需按此口径监控堆使用。</p>
 *
 * <h2>优雅停机与崩溃丢失窗口</h2>
 * <p>正常停机（{@link #shutdown()}）时写入线程池停止接收新任务，等待已接受任务（运行中与排队中）
 * 完成，最长等待 {@code shutdownAwaitSeconds}（默认 30 秒）；超时未执行的排队任务与待写队列中的
 * 负载都<b>不持久化</b>，会在停机日志里记录丢弃条数；停机期间写入失败的任务也不再回填待写队列，
 * 直接丢弃并记录。应用重启或硬崩溃同样会丢失「已接受但尚未执行
 * 的写入任务」与「进程内待写队列」中的负载，这是不新增数据库任务表这一设计下的已知丢失窗口。</p>
 *
 * <h2>指标与日志</h2>
 * <p>写入失败、补写尝试、补写成功、补写失败以及工具输出降级保存统一交给
 * {@link AgentRunTraceMetrics} 计数并输出固定前缀 {@code AF_TRAJECTORY_WRITE} 结构化日志，日志限频率，
 * 绝不打印内容原文、请求头、密钥值或异常消息。本服务自身的直接日志（准备失败、数据库写入失败转待写、
 * 待写队列满丢弃、补写写入失败、负载过期移除、停机丢弃、rawRef 读取降级、脱敏失败降级、内部异常、
 * 读取密钥失败、重复到达等）同样按事件名做限频率（每 60 秒每事件最多 10 条），只保留原有中文说明与
 * 关键字段（runId、traceId、contentType、长度、异常类名与计数），不打印内容原文与凭据；停机汇总等
 * 低频 INFO 日志不做限频率。</p>
 *
 * <h2>稳定内联子代理调用编号</h2>
 * <p>{@link #stableInlineTraceId(String, int, String, int, int, int, int, String)} 与
 * {@link #stableInlineTraceId(NodeWorkItemIdentity, int, int, String)} 为 spawnSubAgent 内联路径中
 * 模型未给出工具调用编号的调用生成确定性 UUID 名称哈希，只用作长期明细行的 {@code trace_id}；
 * 现有子运行幂等键（配对编号、{@code ChildRunMemberIdentity.toolCallId}、{@code inlineChildRunId}）
 * 保持不变，不由本服务修改。</p>
 */
@Component
@Slf4j
public class AgentRunTraceDetailWriter {

    /** 单分片最大字符数（按 Java 字符串长度计，不拆代理对）。 */
    public static final int CHUNK_SIZE_CHARS = 100_000;
    /** 截断标记，沿用现有 toolTrace 预览约定。 */
    public static final String TRUNCATED_SUFFIX = "...[truncated]";
    /** 多类内容合并时的固定内容类型标签。 */
    public static final String CONTENT_LABEL_MULTI = AgentRunTraceMetrics.CONTENT_TYPE_MULTI;
    /** 未知内容类型时的固定标签。 */
    public static final String CONTENT_LABEL_UNKNOWN = AgentRunTraceMetrics.CONTENT_TYPE_UNKNOWN;

    /** 后台写入线程数默认值。 */
    static final int DEFAULT_WRITER_THREADS = 2;
    /** 单条任务字节估算的固定开销。 */
    static final long TASK_FIXED_OVERHEAD_BYTES = 1024L;
    /** 已准备负载每个分片行的固定开销。 */
    static final long ROW_FIXED_OVERHEAD_BYTES = 512L;
    /** 每个请求头/响应头条目的固定开销。 */
    static final long HEADER_ENTRY_OVERHEAD_BYTES = 8L;
    /** 补写扫描单次最多检查的待写条目数。 */
    static final int BACKFILL_SCAN_BUDGET = 100;
    /** 补写触发器间隔（毫秒），每分钟一次。 */
    static final long BACKFILL_INTERVAL_MILLIS = 60_000L;
    /** run_id 列宽。 */
    static final int MAX_RUN_ID_LENGTH = 64;
    /** trace_id 列宽。 */
    static final int MAX_TRACE_ID_LENGTH = 256;
    /** 调用序号撞号后最多重新分配次数（换号在事务外进行）。 */
    static final int MAX_CALL_SEQ_REASSIGN_ATTEMPTS = 64;
    /** 写入事务内发现调用序号撞号且未插入任何行时返回的哨兵值。 */
    static final int CALL_SEQ_COLLISION_SENTINEL = -1;
    /** 压缩工具输出原文读取上限在配置上限之外额外多读的字符数（判断截断与代理对边界）。 */
    static final int TOOL_OUTPUT_READ_EXTRA_CHARS = 2;
    /** 写入事务内咨询锁键前缀（与运行编号拼接后做 UUID 名称哈希）。 */
    static final String RUN_WRITE_LOCK_KEY_PREFIX = "agent-run-trace-write|";
    /** 写入服务直接日志限频率窗口（毫秒）。 */
    static final long WRITER_LOG_WINDOW_MILLIS = 60_000L;
    /** 写入服务直接日志每个事件每窗口最多输出条数。 */
    static final int WRITER_MAX_LOGS_PER_WINDOW = 10;

    /** 直接日志事件名：准备失败。 */
    static final String LOG_EVENT_PREPARE_ERROR = "prepare_error";
    /** 直接日志事件名：数据库写入失败转入待写队列。 */
    static final String LOG_EVENT_WRITE_TO_PENDING = "write_to_pending";
    /** 直接日志事件名：待写队列满丢弃新负载。 */
    static final String LOG_EVENT_PENDING_QUEUE_FULL = "pending_queue_full";
    /** 直接日志事件名：补写再次写入失败。 */
    static final String LOG_EVENT_BACKFILL_WRITE_FAILED = "backfill_write_failed";
    /** 直接日志事件名：待写负载超过保留窗口被移除。 */
    static final String LOG_EVENT_PENDING_EXPIRED = "pending_expired";
    /** 直接日志事件名：停机时丢弃未完成的失败负载。 */
    static final String LOG_EVENT_SHUTDOWN_DROP_PAYLOAD = "shutdown_drop_payload";
    /** 直接日志事件名：rawRef 读取降级。 */
    static final String LOG_EVENT_RAW_REF_DEGRADED = "raw_ref_degraded";
    /** 直接日志事件名：脱敏失败降级为占位符。 */
    static final String LOG_EVENT_MASK_FAILED = "mask_failed";
    /** 直接日志事件名：后台处理内部异常。 */
    static final String LOG_EVENT_INTERNAL_ERROR = "internal_error";
    /** 直接日志事件名：RAW_HTTP JSON 组装失败。 */
    static final String LOG_EVENT_RAW_HTTP_ASSEMBLY_FAILED = "raw_http_assembly_failed";
    /** 直接日志事件名：读取平台模型服务方密钥失败。 */
    static final String LOG_EVENT_SECRET_READ_FAILED = "secret_read_failed";
    /** 直接日志事件名：重复到达（INFO）。 */
    static final String LOG_EVENT_DUPLICATE_ARRIVAL = "duplicate_arrival";
    /** 直接日志事件名：补写扫描异常。 */
    static final String LOG_EVENT_BACKFILL_SCAN_ERROR = "backfill_scan_error";
    /** 直接日志事件名：停机过程异常。 */
    static final String LOG_EVENT_SHUTDOWN_ERROR = "shutdown_error";

    /** 每小时毫秒数。 */
    private static final long MILLIS_PER_HOUR = 3_600_000L;
    /** 仅用于 RAW_HTTP 原始片段组装的独立 ObjectMapper（不受应用全局命名策略影响）。 */
    private static final ObjectMapper RAW_HTTP_MAPPER = new ObjectMapper();

    private final AgentRunTraceDetailMapper mapper;
    private final AgentRunTraceSettings settings;
    private final AgentRunTraceCallSeqAllocator callSeqAllocator;
    private final AgentRunTraceMetrics metrics;
    private final TransactionTemplate transactionTemplate;
    private final ContentMasker masker;
    private final LongSupplier clockMillis;
    private final AgentRunTraceWriteExecutor executor;

    private final long pendingMaxBytes;
    private final int pendingMaxItems;
    private final long pendingRetentionRawHttpMillis;
    private final long pendingRetentionOtherMillis;
    private final long shutdownAwaitSeconds;

    private final ReentrantLock pendingLock = new ReentrantLock();
    /** 直接日志按固定事件名的限频率窗口状态；键只有上面定义的少量固定事件名。 */
    private final ConcurrentMap<String, LogWindowState> logWindows = new ConcurrentHashMap<>();
    /** 按首次入队顺序保存的待写负载。 */
    private final LinkedHashMap<Long, PendingEntry> pendingEntries = new LinkedHashMap<>();
    private long pendingBytes;
    private long pendingSequence;
    private volatile boolean shutdown;

    /**
     * Spring 注入构造。
     */
    @Autowired
    public AgentRunTraceDetailWriter(AgentRunTraceDetailMapper mapper,
                                     AgentRunTraceSettings settings,
                                     AgentRunTraceProperties properties,
                                     AgentRunTraceCallSeqAllocator callSeqAllocator,
                                     AgentRunTraceMetrics metrics,
                                     PlatformTransactionManager transactionManager) {
        this(mapper, settings, properties, callSeqAllocator, metrics, transactionManager,
                AgentRunTraceCredentialMasker::maskWithResult, System::currentTimeMillis,
                DEFAULT_WRITER_THREADS);
    }

    /**
     * 测试与手动装配用构造：可注入脱敏入口、时钟与写入线程数。
     */
    AgentRunTraceDetailWriter(AgentRunTraceDetailMapper mapper,
                              AgentRunTraceSettings settings,
                              AgentRunTraceProperties properties,
                              AgentRunTraceCallSeqAllocator callSeqAllocator,
                              AgentRunTraceMetrics metrics,
                              PlatformTransactionManager transactionManager,
                              ContentMasker masker,
                              LongSupplier clockMillis,
                              int writerThreads) {
        this.mapper = mapper;
        this.settings = settings;
        this.callSeqAllocator = callSeqAllocator;
        this.metrics = metrics;
        this.masker = masker == null ? AgentRunTraceCredentialMasker::maskWithResult : masker;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        if (transactionManager == null) {
            this.transactionTemplate = null;
        } else {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.transactionTemplate = template;
        }
        AgentRunTraceProperties.Writer writerProps = properties == null ? null : properties.getWriter();
        long queueMaxBytes = writerProps == null ? 67_108_864L : writerProps.getQueueMaxBytes();
        int queueMaxItems = writerProps == null ? 2000 : writerProps.getQueueMaxItems();
        long pendingMaxBytesValue = writerProps == null ? 67_108_864L : writerProps.getPendingMaxBytes();
        int pendingMaxItemsValue = writerProps == null ? 1000 : writerProps.getPendingMaxItems();
        int rawHttpRetentionHours = writerProps == null ? 2 : writerProps.getPendingRetentionHoursRawHttp();
        int otherRetentionHours = writerProps == null ? 24 : writerProps.getPendingRetentionHoursOther();
        long shutdownAwaitSecondsValue = writerProps == null ? 30L : writerProps.getShutdownAwaitSeconds();

        this.pendingMaxBytes = Math.max(0L, pendingMaxBytesValue);
        this.pendingMaxItems = Math.max(0, pendingMaxItemsValue);
        this.pendingRetentionRawHttpMillis =
                Math.max(0, rawHttpRetentionHours) * MILLIS_PER_HOUR;
        this.pendingRetentionOtherMillis =
                Math.max(0, otherRetentionHours) * MILLIS_PER_HOUR;
        this.shutdownAwaitSeconds = Math.max(0L, shutdownAwaitSecondsValue);
        this.executor = new AgentRunTraceWriteExecutor(writerThreads, Math.max(0L, queueMaxBytes),
                Math.max(0, queueMaxItems), "run-trace-writer-");
    }

    // ==================== 公开入口 ====================

    /**
     * 写入一次成功模型调用的长期明细：提示词、思维链、模型输出、原始请求响应。
     *
     * <p>只做参数校验、UTF-8 字节估算与非阻塞入队；为空的内容类型不写行，全部为空时不入队。
     * 调用方法内部捕获 {@link Throwable}，绝不向调用方抛出。</p>
     *
     * @param runId            运行编号（必填，非空且不超过 64 字符；子运行写自己的 runId）
     * @param traceId          调用编号（必填，非空且不超过 256 字符，通常为 llmTraceId；作为幂等键）
     * @param occurredAt       调用完成时间（必填）
     * @param promptContent    提示词 JSON 文本；可为空
     * @param reasoningContent 思维链纯文本；可为空
     * @param modelOutputContent 模型输出正文纯文本；可为空
     * @param rawHttp          原始请求响应片段；可为空（为空或无内容时不写 RAW_HTTP）
     */
    public void writeModelCall(String runId,
                               String traceId,
                               OffsetDateTime occurredAt,
                               String promptContent,
                               String reasoningContent,
                               String modelOutputContent,
                               AgentRunTraceRawHttp rawHttp) {
        long estimatedBytes = 0L;
        String contentTypeLabel = CONTENT_LABEL_UNKNOWN;
        try {
            if (!isValidIdentity(runId, traceId, occurredAt)) {
                safeRecordWriteFailure("invalid_argument", CONTENT_LABEL_UNKNOWN, 0L, 0L);
                return;
            }
            boolean hasPrompt = hasText(promptContent);
            boolean hasReasoning = hasText(reasoningContent);
            boolean hasModelOutput = hasText(modelOutputContent);
            boolean hasRawHttp = rawHttp != null && rawHttp.hasContent();
            if (!hasPrompt && !hasReasoning && !hasModelOutput && !hasRawHttp) {
                return;
            }
            EnumSet<AgentRunTraceContentType> types = EnumSet.noneOf(AgentRunTraceContentType.class);
            if (hasPrompt) {
                types.add(AgentRunTraceContentType.PROMPT);
            }
            if (hasReasoning) {
                types.add(AgentRunTraceContentType.REASONING);
            }
            if (hasModelOutput) {
                types.add(AgentRunTraceContentType.MODEL_OUTPUT);
            }
            if (hasRawHttp) {
                types.add(AgentRunTraceContentType.RAW_HTTP);
            }
            contentTypeLabel = labelForTypes(types);
            String prompt = hasPrompt ? promptContent : null;
            String reasoning = hasReasoning ? reasoningContent : null;
            String modelOutput = hasModelOutput ? modelOutputContent : null;
            AgentRunTraceRawHttp rawHttpValue = hasRawHttp ? rawHttp : null;
            estimatedBytes = estimateModelCallBytes(prompt, reasoning, modelOutput, rawHttpValue);
            ModelCallTask task = new ModelCallTask(runId, traceId, occurredAt, prompt, reasoning,
                    modelOutput, rawHttpValue, contentTypeLabel, estimatedBytes);
            if (!trySubmitTask(() -> processInitialTask(task), estimatedBytes)) {
                safeRecordWriteFailure("queue_full", contentTypeLabel, estimatedBytes, 0L);
            }
        } catch (Throwable t) {
            safeRecordWriteFailure("enqueue_error", contentTypeLabel, estimatedBytes, 0L);
        }
    }

    /**
     * 写入一次工具调用的长期明细：工具参数与工具输出。
     *
     * <p>工具输出既可直接传文本（{@link ToolOutputSource#ofText(String)}），也可传压缩信封 + rawRef +
     * 读取回调（{@link ToolOutputSource#ofCompressed(String, String, RawToolOutputReader)}）；
     * 读取回调只在后台写入线程执行，读取失败时保存压缩信封并记录降级计数与日志。</p>
     *
     * @param runId      运行编号（必填）
     * @param traceId    调用编号（必填，通常为持久化工具调用编号；作为幂等键）
     * @param occurredAt 调用完成/结果产生时间（必填）
     * @param toolParams 工具参数 JSON 文本；可为空
     * @param toolOutput 工具输出来源；可为空
     */
    public void writeToolCall(String runId,
                              String traceId,
                              OffsetDateTime occurredAt,
                              String toolParams,
                              ToolOutputSource toolOutput) {
        long estimatedBytes = 0L;
        String contentTypeLabel = CONTENT_LABEL_UNKNOWN;
        try {
            if (!isValidIdentity(runId, traceId, occurredAt)) {
                safeRecordWriteFailure("invalid_argument", CONTENT_LABEL_UNKNOWN, 0L, 0L);
                return;
            }
            boolean hasParams = hasText(toolParams);
            boolean hasOutput = toolOutput != null && toolOutput.hasContent();
            if (!hasParams && !hasOutput) {
                return;
            }
            EnumSet<AgentRunTraceContentType> types = EnumSet.noneOf(AgentRunTraceContentType.class);
            if (hasParams) {
                types.add(AgentRunTraceContentType.TOOL_PARAMS);
            }
            if (hasOutput) {
                types.add(AgentRunTraceContentType.TOOL_OUTPUT);
            }
            contentTypeLabel = labelForTypes(types);
            String paramsValue = hasParams ? toolParams : null;
            ToolOutputSource outputValue = hasOutput ? toolOutput : null;
            estimatedBytes = estimateToolCallBytes(paramsValue, outputValue);
            ToolCallTask task = new ToolCallTask(runId, traceId, occurredAt, paramsValue, outputValue,
                    contentTypeLabel, estimatedBytes);
            if (!trySubmitTask(() -> processInitialTask(task), estimatedBytes)) {
                safeRecordWriteFailure("queue_full", contentTypeLabel, estimatedBytes, 0L);
            }
        } catch (Throwable t) {
            safeRecordWriteFailure("enqueue_error", contentTypeLabel, estimatedBytes, 0L);
        }
    }

    /**
     * 写入一次工具调用的长期明细，工具输出直接传文本（同步工具与异步终态的常用入口）。
     *
     * <p>与 {@link #writeToolCall(String, String, OffsetDateTime, String, ToolOutputSource)} 分开命名，
     * 避免把 {@code null} 字面量传给重载时产生歧义。</p>
     */
    public void writeToolCallText(String runId,
                                  String traceId,
                                  OffsetDateTime occurredAt,
                                  String toolParams,
                                  String toolOutputText) {
        try {
            ToolOutputSource source = hasText(toolOutputText) ? ToolOutputSource.ofText(toolOutputText) : null;
            writeToolCall(runId, traceId, occurredAt, toolParams, source);
        } catch (Throwable ignored) {
            // writeToolCall 已自行捕获全部异常；这里再兜底一次，保证入口绝不抛出。
        }
    }

    /**
     * 为 spawnSubAgent 内联路径中模型未给出工具调用编号的调用生成稳定调用编号。
     *
     * <p>生成规则：把「运行编号 + 节点分段身份（计划代际、节点编号、节点尝试、分段序号）+ 模型回合 +
     * 回复内调用序号 + 工具名」拼成固定格式字符串，按 UTF-8 字节做 UUID 名称哈希（
     * {@link UUID#nameUUIDFromBytes(byte[])}），返回 36 字符的 UUID 字符串。同一运行内不同分段/回合/
     * 调用序号/工具名得到不同编号，重试或重新领取同一分段时输入不变、编号不变；不使用空串或随机值。</p>
     *
     * <p>该编号只作为长期明细行的 {@code trace_id}；现有子运行幂等键（配对编号
     * {@code waitcall-<序号>}/{@code inlinecall-<序号>}、{@code ChildRunMemberIdentity.toolCallId}、
     * {@code inlineChildRunId}）保持不变，不由本方法替换或修改。</p>
     *
     * @throws IllegalArgumentException 任一身份字段为空或序号为负数（编程错误，调用方应保证入参完整）
     */
    public static String stableInlineTraceId(String runId,
                                             int planGeneration,
                                             String nodeId,
                                             int nodeAttempt,
                                             int segmentSequence,
                                             int modelTurn,
                                             int callIndex,
                                             String toolName) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        if (toolName == null || toolName.isBlank()) {
            throw new IllegalArgumentException("toolName 不能为空");
        }
        if (planGeneration < 0 || nodeAttempt < 0 || segmentSequence < 0
                || modelTurn < 0 || callIndex < 0) {
            throw new IllegalArgumentException("计划代际、节点尝试、分段序号、模型回合与调用序号不能为负数");
        }
        String source = "agent-run-trace-inline|run=" + runId
                + "|planGeneration=" + planGeneration
                + "|nodeId=" + nodeId
                + "|nodeAttempt=" + nodeAttempt
                + "|segmentSequence=" + segmentSequence
                + "|modelTurn=" + modelTurn
                + "|callIndex=" + callIndex
                + "|toolName=" + toolName;
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * 以节点分段身份对象生成稳定内联调用编号，供持有 {@link NodeWorkItemIdentity} 的调用方直接使用。
     */
    public static String stableInlineTraceId(NodeWorkItemIdentity segment,
                                             int modelTurn,
                                             int callIndex,
                                             String toolName) {
        if (segment == null) {
            throw new IllegalArgumentException("segment 不能为空");
        }
        return stableInlineTraceId(segment.runId(), segment.planGeneration(), segment.nodeId(),
                segment.nodeAttempt(), segment.segmentSequence(), modelTurn, callIndex, toolName);
    }

    // ==================== 补写触发器 ====================

    /**
     * 补写扫描触发器：每分钟运行一次，只扫描进程内待写队列（最多检查 {@value #BACKFILL_SCAN_BUDGET} 条），
     * 把未到期负载非阻塞提交到写入线程池后立即返回，不直接访问数据库。
     *
     * <p>提交被写入线程池拒绝（队列满）时，负载留在待写队列等待下一分钟，不丢失、不重复计补写失败。
     * 超过保留窗口的负载被移除并计 backfill.failure（reason=expired）；补写成功在写入线程完成后
     * 移除并计 backfill.success。</p>
     */
    @Scheduled(fixedDelay = BACKFILL_INTERVAL_MILLIS, initialDelay = BACKFILL_INTERVAL_MILLIS)
    public void backfillDuePendingPayloads() {
        try {
            if (shutdown) {
                return;
            }
            long nowMillis = clockMillis.getAsLong();
            List<ExpiredEntry> expiredEntries = new ArrayList<>();
            pendingLock.lock();
            try {
                Iterator<Map.Entry<Long, PendingEntry>> iterator = pendingEntries.entrySet().iterator();
                int examined = 0;
                while (iterator.hasNext() && examined < BACKFILL_SCAN_BUDGET) {
                    PendingEntry entry = iterator.next().getValue();
                    examined++;
                    if (entry.inFlight) {
                        continue;
                    }
                    long retentionMillis = entry.payload().containsRawHttp()
                            ? pendingRetentionRawHttpMillis : pendingRetentionOtherMillis;
                    if (nowMillis - entry.enqueuedAtMillis() >= retentionMillis) {
                        iterator.remove();
                        pendingBytes -= entry.estimatedBytes();
                        expiredEntries.add(new ExpiredEntry(entry, Math.max(0L, nowMillis - entry.enqueuedAtMillis())));
                        continue;
                    }
                    boolean accepted = executor.trySubmit(() -> executeBackfill(entry), entry.estimatedBytes());
                    if (accepted) {
                        entry.inFlight = true;
                    } else {
                        // 写入线程池队列已满：负载留在待写队列等下一分钟；本轮后面的候选同样会被拒绝，直接停止。
                        break;
                    }
                }
            } finally {
                pendingLock.unlock();
            }
            for (ExpiredEntry expired : expiredEntries) {
                PendingEntry entry = expired.entry();
                PreparedTracePayload payload = entry.payload();
                metrics.recordBackfillFailure("expired", payload.contentTypeLabel(),
                        entry.estimatedBytes(), expired.ageMillis());
                if (allowLog(LOG_EVENT_PENDING_EXPIRED)) {
                    log.warn("运行轨迹待写负载超过保留窗口，已移除: runId={} traceId={} contentType={} bytes={} ageMs={}",
                            payload.runId(), payload.traceId(), payload.contentTypeLabel(),
                            entry.estimatedBytes(), expired.ageMillis());
                }
            }
        } catch (Throwable t) {
            if (allowLog(LOG_EVENT_BACKFILL_SCAN_ERROR)) {
                log.warn("运行轨迹补写扫描异常: error={}", t.getClass().getSimpleName());
            }
        }
    }

    // ==================== 优雅停机 ====================

    /**
     * 优雅停机：等待已接受写入任务完成，最长等待 {@code shutdownAwaitSeconds} 秒；
     * 进程内待写队列不持久化，停机时丢弃并记录条数与字节数。
     */
    @PreDestroy
    public void shutdown() {
        try {
            shutdown = true;
            executor.shutdown(shutdownAwaitSeconds);
            int pendingCount;
            long pendingBytesSnapshot;
            pendingLock.lock();
            try {
                pendingCount = pendingEntries.size();
                pendingBytesSnapshot = pendingBytes;
                pendingEntries.clear();
                pendingBytes = 0L;
            } finally {
                pendingLock.unlock();
            }
            long queuedDropped = executor.droppedOnShutdownCount();
            long queuedDroppedBytes = executor.droppedOnShutdownBytes();
            log.info("运行轨迹长期明细写入服务已停止: pendingDropped={} pendingBytes={} "
                            + "queuedTaskDropped={} queuedBytesDropped={} awaitSeconds={}",
                    pendingCount, pendingBytesSnapshot, queuedDropped, queuedDroppedBytes, shutdownAwaitSeconds);
        } catch (Throwable t) {
            if (allowLog(LOG_EVENT_SHUTDOWN_ERROR)) {
                log.warn("运行轨迹长期明细写入服务停机异常: error={}", t.getClass().getSimpleName());
            }
        }
    }

    // ==================== 后台写入线程：初始任务 ====================

    private void processInitialTask(RawTask task) {
        try {
            doProcessInitialTask(task);
        } catch (Throwable t) {
            try {
                metrics.recordWriteFailure("internal_error", task.contentTypeLabel(), task.estimatedBytes(), 0L);
                if (allowLog(LOG_EVENT_INTERNAL_ERROR)) {
                    log.warn("运行轨迹长期明细后台处理异常: runId={} traceId={} contentType={} error={}",
                            task.runId(), task.traceId(), task.contentTypeLabel(), t.getClass().getSimpleName());
                }
            } catch (Throwable ignored) {
                // 兜底，避免工作线程退出。
            }
        }
    }

    private void doProcessInitialTask(RawTask task) {
        long startedMillis = clockMillis.getAsLong();
        PreparedTracePayload payload;
        try {
            payload = preparePayload(task);
        } catch (Throwable t) {
            long durationMs = Math.max(0L, clockMillis.getAsLong() - startedMillis);
            metrics.recordWriteFailure("prepare_error", task.contentTypeLabel(), task.estimatedBytes(), durationMs);
            if (allowLog(LOG_EVENT_PREPARE_ERROR)) {
                log.warn("运行轨迹长期明细准备失败: runId={} traceId={} contentType={} error={}",
                        task.runId(), task.traceId(), task.contentTypeLabel(), t.getClass().getSimpleName());
            }
            return;
        }
        if (payload == null) {
            return;
        }
        try {
            int inserted = insertRows(payload);
            logDuplicateIfAny(payload, inserted);
        } catch (Throwable t) {
            long durationMs = Math.max(0L, clockMillis.getAsLong() - startedMillis);
            metrics.recordWriteFailure("db_error", payload.contentTypeLabel(), payload.estimatedBytes(), durationMs);
            if (shutdown) {
                // 停机等待超时后工作线程被中断：待写队列不持久化，此处丢弃并记录，不再重新放回待写队列。
                if (allowLog(LOG_EVENT_SHUTDOWN_DROP_PAYLOAD)) {
                    log.info("运行轨迹写入服务已停机，丢弃未完成的失败负载: runId={} traceId={} contentType={} bytes={}",
                            payload.runId(), payload.traceId(), payload.contentTypeLabel(), payload.estimatedBytes());
                }
                return;
            }
            if (allowLog(LOG_EVENT_WRITE_TO_PENDING)) {
                log.warn("运行轨迹长期明细写入失败，转入进程内待写队列: runId={} traceId={} contentType={} bytes={} error={}",
                        payload.runId(), payload.traceId(), payload.contentTypeLabel(),
                        payload.estimatedBytes(), t.getClass().getSimpleName());
            }
            boolean added = offerPending(payload, clockMillis.getAsLong());
            if (!added) {
                if (shutdown) {
                    if (allowLog(LOG_EVENT_SHUTDOWN_DROP_PAYLOAD)) {
                        log.info("运行轨迹写入服务已停机，丢弃未完成的失败负载: runId={} traceId={} contentType={} bytes={}",
                                payload.runId(), payload.traceId(), payload.contentTypeLabel(), payload.estimatedBytes());
                    }
                    return;
                }
                metrics.recordBackfillFailure("queue_full", payload.contentTypeLabel(), payload.estimatedBytes(), 0L);
                if (allowLog(LOG_EVENT_PENDING_QUEUE_FULL)) {
                    log.error("运行轨迹待写队列已满，丢弃新的失败负载: runId={} traceId={} contentType={} bytes={}",
                            payload.runId(), payload.traceId(), payload.contentTypeLabel(), payload.estimatedBytes());
                }
            }
        }
    }

    /**
     * 写入一次逻辑调用的全部行。每次写入事务内只做串行化、重复到达判断、调用序号核对与整笔插入，
     * 不在持有咨询锁或数据库事务时访问 Redis：
     * <ol>
     *   <li>事务开头先调用 {@code setLocalLockTimeout} 设置仅当前事务有效的本地锁等待超时与语句超时；</li>
     *   <li>按运行编号获取 PostgreSQL 事务级咨询锁，同一运行的写入串行化到事务结束；</li>
     *   <li>统计该 {@code (run_id, trace_id)} 是否已有行，已有行时整笔视为重复到达，直接返回 0，
     *       不插入任何新内容类型或新分片，避免同一调用编号对应两个 {@code call_seq}；</li>
     *   <li>核对本次负载的 {@code call_seq} 是否已被同一运行的其它 {@code trace_id} 占用；
     *       被占用时不插入任何行，事务返回哨兵值 {@link #CALL_SEQ_COLLISION_SENTINEL}；</li>
     *   <li>未撞号时调用 {@link AgentRunTraceDetailMapper#insertIgnoreBatch} 整笔写入。</li>
     * </ol>
     *
     * <p>事务返回哨兵值之后，外层循环才向分配器申请新序号（此时事务已结束、咨询锁已释放）、
     * 重建本次待插入行并重新开启事务核对与写入；最多重新分配
     * {@value #MAX_CALL_SEQ_REASSIGN_ATTEMPTS} 次，超过上限抛异常按写入失败处理。</p>
     */
    private int insertRows(PreparedTracePayload payload) {
        if (payload.rows().isEmpty()) {
            return 0;
        }
        if (transactionTemplate == null) {
            throw new IllegalStateException("事务管理器不可用");
        }
        List<AgentRunTraceDetail> rows = payload.rows();
        int reassignments = 0;
        while (true) {
            List<AgentRunTraceDetail> candidateRows = rows;
            Integer result = transactionTemplate.execute(status -> {
                mapper.setLocalLockTimeout();
                mapper.acquireRunWriteLock(runWriteLockKey(payload.runId()));
                if (mapper.countByRunIdAndTraceId(payload.runId(), payload.traceId()) > 0) {
                    return 0;
                }
                long callSeq = candidateRows.get(0).getCallSeq();
                if (mapper.countByRunIdAndCallSeq(payload.runId(), callSeq) > 0) {
                    return CALL_SEQ_COLLISION_SENTINEL;
                }
                return mapper.insertIgnoreBatch(candidateRows);
            });
            int inserted = result == null ? 0 : result;
            if (inserted != CALL_SEQ_COLLISION_SENTINEL) {
                return inserted;
            }
            if (reassignments >= MAX_CALL_SEQ_REASSIGN_ATTEMPTS) {
                throw new IllegalStateException("调用序号连续被占用，放弃本次写入: reassignments=" + reassignments);
            }
            long newCallSeq = callSeqAllocator.next(payload.runId());
            reassignments++;
            rows = rebuildRowsWithCallSeq(payload.rows(), newCallSeq);
        }
    }

    /**
     * 用指定调用序号重建本次待插入行；撞号换号只影响本次插入的行，
     * 已准备的负载（补写重试复用）保持不变。
     */
    private static List<AgentRunTraceDetail> rebuildRowsWithCallSeq(List<AgentRunTraceDetail> rows, long callSeq) {
        List<AgentRunTraceDetail> rebuilt = new ArrayList<>(rows.size());
        for (AgentRunTraceDetail row : rows) {
            rebuilt.add(copyRowWithCallSeq(row, callSeq));
        }
        return rebuilt;
    }

    private static AgentRunTraceDetail copyRowWithCallSeq(AgentRunTraceDetail row, long callSeq) {
        return AgentRunTraceDetail.builder()
                .id(row.getId())
                .runId(row.getRunId())
                .callSeq(callSeq)
                .traceId(row.getTraceId())
                .contentType(row.getContentType())
                .chunkNo(row.getChunkNo())
                .chunkTotal(row.getChunkTotal())
                .content(row.getContent())
                .contentTruncated(row.getContentTruncated())
                .occurredAt(row.getOccurredAt())
                .expiresAt(row.getExpiresAt())
                .createdAt(row.getCreatedAt())
                .build();
    }

    /** 按运行编号计算 PostgreSQL 事务级咨询锁的 64 位锁键：固定前缀 + runId 的 UUID 名称哈希高 64 位。 */
    static long runWriteLockKey(String runId) {
        String source = RUN_WRITE_LOCK_KEY_PREFIX + (runId == null ? "" : runId);
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).getMostSignificantBits();
    }

    /**
     * 写入服务直接日志限频率判断：同一事件名在 60 秒窗口内最多允许输出 10 条。
     * 事件名只来自本类内固定的少量常量，状态表大小有界；使用注入时钟便于单元测试。
     */
    boolean allowLog(String eventName) {
        if (eventName == null || WRITER_MAX_LOGS_PER_WINDOW <= 0) {
            return false;
        }
        long now = clockMillis.getAsLong();
        long window = Math.floorDiv(now, WRITER_LOG_WINDOW_MILLIS);
        LogWindowState state = logWindows.computeIfAbsent(eventName, ignored -> new LogWindowState());
        synchronized (state) {
            if (state.window != window) {
                state.window = window;
                state.count = 0;
            }
            if (state.count >= WRITER_MAX_LOGS_PER_WINDOW) {
                return false;
            }
            state.count++;
            return true;
        }
    }

    private void logDuplicateIfAny(PreparedTracePayload payload, int inserted) {
        int total = payload.rows().size();
        if (inserted < total && allowLog(LOG_EVENT_DUPLICATE_ARRIVAL)) {
            log.info("运行轨迹明细重复到达，按唯一约束冲突忽略: runId={} traceId={} inserted={} total={}",
                    payload.runId(), payload.traceId(), Math.max(0, inserted), total);
        }
    }

    // ==================== 后台写入线程：补写任务 ====================

    private void executeBackfill(PendingEntry entry) {
        PreparedTracePayload payload = entry.payload();
        long startedMillis = clockMillis.getAsLong();
        try {
            String lastFailureReason;
            pendingLock.lock();
            try {
                lastFailureReason = entry.lastFailureReason;
            } finally {
                pendingLock.unlock();
            }
            long waitMillis = Math.max(0L, startedMillis - entry.enqueuedAtMillis());
            metrics.recordWriteRetry(lastFailureReason, payload.contentTypeLabel(), entry.estimatedBytes(), waitMillis);
            int inserted = insertRows(payload);
            long durationMs = Math.max(0L, clockMillis.getAsLong() - startedMillis);
            pendingLock.lock();
            try {
                PendingEntry removed = pendingEntries.remove(entry.sequence);
                if (removed != null) {
                    pendingBytes -= removed.estimatedBytes();
                }
            } finally {
                pendingLock.unlock();
            }
            logDuplicateIfAny(payload, inserted);
            metrics.recordBackfillSuccess("ok", payload.contentTypeLabel(), entry.estimatedBytes(), durationMs);
        } catch (Throwable t) {
            long durationMs = Math.max(0L, clockMillis.getAsLong() - startedMillis);
            pendingLock.lock();
            try {
                entry.inFlight = false;
                entry.lastFailureReason = "db_error";
            } finally {
                pendingLock.unlock();
            }
            // 补写再次写入失败属于补写失败计数（backfill.failure{reason=db_error}），不重复计入 write.failure。
            metrics.recordBackfillFailure("db_error", payload.contentTypeLabel(), entry.estimatedBytes(), durationMs);
            if (allowLog(LOG_EVENT_BACKFILL_WRITE_FAILED)) {
                log.warn("运行轨迹补写写入失败，保留在待写队列等待下一轮: runId={} traceId={} contentType={} bytes={} error={}",
                        payload.runId(), payload.traceId(), payload.contentTypeLabel(),
                        entry.estimatedBytes(), t.getClass().getSimpleName());
            }
        }
    }

    // ==================== 负载准备 ====================

    private PreparedTracePayload preparePayload(RawTask task) {
        AgentRunTraceSettings.Snapshot snapshot = settings.snapshot();
        List<String> knownSecretValues = readKnownSecretValues();
        List<PreparedItem> items = new ArrayList<>();
        if (task instanceof ModelCallTask modelTask) {
            addTextItem(items, AgentRunTraceContentType.PROMPT, modelTask.promptContent(),
                    snapshot, knownSecretValues);
            addTextItem(items, AgentRunTraceContentType.REASONING, modelTask.reasoningContent(),
                    snapshot, knownSecretValues);
            addTextItem(items, AgentRunTraceContentType.MODEL_OUTPUT, modelTask.modelOutputContent(),
                    snapshot, knownSecretValues);
            addRawHttpItem(items, modelTask.rawHttp(), snapshot, knownSecretValues);
        } else if (task instanceof ToolCallTask toolTask) {
            addTextItem(items, AgentRunTraceContentType.TOOL_PARAMS, toolTask.toolParams(),
                    snapshot, knownSecretValues);
            addToolOutputItem(items, toolTask.toolOutput(), snapshot, knownSecretValues);
        }
        if (items.isEmpty()) {
            return null;
        }
        List<PreparedChunkedItem> chunkedItems = new ArrayList<>();
        EnumSet<AgentRunTraceContentType> types = EnumSet.noneOf(AgentRunTraceContentType.class);
        for (PreparedItem item : items) {
            List<String> chunks = splitIntoChunks(item.content());
            if (chunks.isEmpty()) {
                continue;
            }
            chunkedItems.add(new PreparedChunkedItem(item.type(), chunks, item.truncated()));
            types.add(item.type());
        }
        if (chunkedItems.isEmpty()) {
            return null;
        }
        OffsetDateTime expiresAt = task.occurredAt().plusDays(snapshot.retentionDays());
        long callSeq = callSeqAllocator.next(task.runId());
        List<AgentRunTraceDetail> rows = new ArrayList<>();
        for (PreparedChunkedItem chunked : chunkedItems) {
            int chunkTotal = chunked.chunks().size();
            for (int chunkNo = 0; chunkNo < chunkTotal; chunkNo++) {
                rows.add(AgentRunTraceDetail.builder()
                        .runId(task.runId())
                        .callSeq(callSeq)
                        .traceId(task.traceId())
                        .contentType(chunked.type().code())
                        .chunkNo(chunkNo)
                        .chunkTotal(chunkTotal)
                        .content(chunked.chunks().get(chunkNo))
                        .contentTruncated(chunked.truncated())
                        .occurredAt(task.occurredAt())
                        .expiresAt(expiresAt)
                        .build());
            }
        }
        long estimatedBytes = estimatePreparedBytes(rows);
        return new PreparedTracePayload(task.runId(), task.traceId(), task.occurredAt(), expiresAt,
                callSeq, List.copyOf(rows), estimatedBytes,
                types.contains(AgentRunTraceContentType.RAW_HTTP), labelForTypes(types));
    }

    private List<String> readKnownSecretValues() {
        try {
            List<String> keys = settings.platformModelApiKeys();
            return keys == null ? List.of() : keys;
        } catch (Throwable t) {
            if (allowLog(LOG_EVENT_SECRET_READ_FAILED)) {
                log.warn("读取平台模型服务方密钥值失败，本次脱敏仅使用文本规则: error={}",
                        t.getClass().getSimpleName());
            }
            return List.of();
        }
    }

    private void addTextItem(List<PreparedItem> items,
                             AgentRunTraceContentType type,
                             String rawContent,
                             AgentRunTraceSettings.Snapshot snapshot,
                             List<String> knownSecretValues) {
        if (!hasText(rawContent)) {
            return;
        }
        ResolvedContent masked = maskContent(type, rawContent, knownSecretValues);
        if (masked == null || !hasText(masked.content())) {
            return;
        }
        TruncatedContent truncated = truncateContent(type, masked.content(), snapshot);
        items.add(new PreparedItem(type, truncated.content(), truncated.truncated()));
    }

    private void addRawHttpItem(List<PreparedItem> items,
                                AgentRunTraceRawHttp rawHttp,
                                AgentRunTraceSettings.Snapshot snapshot,
                                List<String> knownSecretValues) {
        if (rawHttp == null || !rawHttp.hasContent()) {
            return;
        }
        String assembled;
        try {
            assembled = assembleRawHttp(rawHttp);
        } catch (Throwable t) {
            metrics.recordWriteFailure("raw_http_assembly_failed", AgentRunTraceContentType.RAW_HTTP.code(), 0L, 0L);
            if (allowLog(LOG_EVENT_RAW_HTTP_ASSEMBLY_FAILED)) {
                log.warn("原始请求响应 JSON 组装失败，跳过 RAW_HTTP: error={}", t.getClass().getSimpleName());
            }
            return;
        }
        ResolvedContent masked = maskContent(AgentRunTraceContentType.RAW_HTTP, assembled, knownSecretValues);
        if (masked == null || !hasText(masked.content())) {
            return;
        }
        TruncatedContent truncated = truncateContent(AgentRunTraceContentType.RAW_HTTP, masked.content(), snapshot);
        items.add(new PreparedItem(AgentRunTraceContentType.RAW_HTTP, truncated.content(), truncated.truncated()));
    }

    private void addToolOutputItem(List<PreparedItem> items,
                                   ToolOutputSource toolOutput,
                                   AgentRunTraceSettings.Snapshot snapshot,
                                   List<String> knownSecretValues) {
        if (toolOutput == null || !toolOutput.hasContent()) {
            return;
        }
        ResolvedToolOutput resolved = resolveToolOutput(toolOutput, snapshot);
        if (resolved == null || !hasText(resolved.content())) {
            return;
        }
        ResolvedContent masked = maskContent(AgentRunTraceContentType.TOOL_OUTPUT, resolved.content(), knownSecretValues);
        if (masked == null || !hasText(masked.content())) {
            return;
        }
        TruncatedContent truncated = truncateContent(AgentRunTraceContentType.TOOL_OUTPUT, masked.content(), snapshot);
        boolean truncatedFlag = truncated.truncated() || resolved.degraded();
        items.add(new PreparedItem(AgentRunTraceContentType.TOOL_OUTPUT, truncated.content(), truncatedFlag));
    }

    private ResolvedContent maskContent(AgentRunTraceContentType type,
                                        String rawContent,
                                        List<String> knownSecretValues) {
        AgentRunTraceCredentialMasker.MaskResult result;
        try {
            result = masker.mask(type.code(), rawContent, knownSecretValues);
        } catch (Throwable t) {
            result = null;
        }
        if (result == null || result.failed()) {
            long bytes = utf8Length(rawContent);
            metrics.recordWriteFailure("mask_failed", type.code(), bytes, 0L);
            if (allowLog(LOG_EVENT_MASK_FAILED)) {
                log.warn("运行轨迹内容脱敏失败，按保守占位符保存: contentType={} bytes={}", type.code(), bytes);
            }
            // 脱敏失败绝不使用原始内容，固定写保守占位符。
            return new ResolvedContent(AgentRunTraceCredentialMasker.REDACTED);
        }
        String masked = result.content();
        if (masked == null) {
            return new ResolvedContent(AgentRunTraceCredentialMasker.REDACTED);
        }
        return new ResolvedContent(masked);
    }

    /**
     * 在后台写入线程组装 RAW_HTTP JSON：
     * {@code {"request":{"url","method","headers","body"},"response":{"statusCode","headers","body"}}}。
     */
    private String assembleRawHttp(AgentRunTraceRawHttp rawHttp) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("url", rawHttp.requestUrl());
        request.put("method", rawHttp.requestMethod());
        request.put("headers", rawHttp.requestHeaders() == null ? Collections.emptyMap() : rawHttp.requestHeaders());
        request.put("body", rawHttp.requestBody());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("statusCode", rawHttp.responseStatusCode());
        response.put("headers", rawHttp.responseHeaders() == null ? Collections.emptyMap() : rawHttp.responseHeaders());
        response.put("body", rawHttp.responseBody());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("request", request);
        root.put("response", response);
        return RAW_HTTP_MAPPER.writeValueAsString(root);
    }

    private ResolvedToolOutput resolveToolOutput(ToolOutputSource source, AgentRunTraceSettings.Snapshot snapshot) {
        if (source == null) {
            return null;
        }
        if (!source.isCompressed()) {
            return hasText(source.text()) ? new ResolvedToolOutput(source.text(), false, null) : null;
        }
        String envelope = source.text();
        String rawRef = source.rawRef();
        RawToolOutputReader reader = source.rawReader();
        if (!hasText(rawRef) || reader == null) {
            String reason = !hasText(rawRef) ? "raw_ref_missing" : "raw_reader_missing";
            metrics.recordToolOutputDegraded(reason, utf8Length(envelope), 0L);
            return hasText(envelope) ? new ResolvedToolOutput(envelope, true, reason) : null;
        }
        long readStarted = clockMillis.getAsLong();
        try {
            // 按本次快照的工具输出上限有界读取：多读 2 个字符用于后续截断判断是否确实更长，
            // 并保留 1 个字符判断代理对边界；读取结果超出上限时由 truncateContent 统一截断并标记。
            int readLimit = toolOutputRawReadLimit(snapshot.toolOutputMaxChars());
            String raw = reader.read(readLimit);
            long readDuration = Math.max(0L, clockMillis.getAsLong() - readStarted);
            if (hasText(raw)) {
                return new ResolvedToolOutput(raw, false, null);
            }
            metrics.recordToolOutputDegraded("raw_read_empty", utf8Length(envelope), readDuration);
            if (allowLog(LOG_EVENT_RAW_REF_DEGRADED)) {
                log.warn("工具输出 rawRef 原文读取为空，降级保存压缩信封: envelopeBytes={} rawRefLength={}",
                        utf8Length(envelope), rawRef.length());
            }
            return hasText(envelope) ? new ResolvedToolOutput(envelope, true, "raw_read_empty") : null;
        } catch (Throwable t) {
            long readDuration = Math.max(0L, clockMillis.getAsLong() - readStarted);
            metrics.recordToolOutputDegraded("raw_read_failed", utf8Length(envelope), readDuration);
            if (allowLog(LOG_EVENT_RAW_REF_DEGRADED)) {
                log.warn("工具输出 rawRef 原文读取失败，降级保存压缩信封: envelopeBytes={} rawRefLength={} error={}",
                        utf8Length(envelope), rawRef.length(), t.getClass().getSimpleName());
            }
            return hasText(envelope) ? new ResolvedToolOutput(envelope, true, "raw_read_failed") : null;
        }
    }

    /**
     * 计算压缩工具输出原文的读取上限：配置上限为正时多读 {@value #TOOL_OUTPUT_READ_EXTRA_CHARS} 个字符，
     * 便于后续截断判断「确实还有更多」并保留 1 个字符判断代理对边界；上限为非正或接近 int 上界时
     * 返回 {@link Integer#MAX_VALUE}，保证传给读取回调的字符上限始终为正且不发生 int 溢出。
     */
    static int toolOutputRawReadLimit(int toolOutputMaxChars) {
        if (toolOutputMaxChars <= 0) {
            return Integer.MAX_VALUE;
        }
        if (toolOutputMaxChars > Integer.MAX_VALUE - TOOL_OUTPUT_READ_EXTRA_CHARS) {
            return Integer.MAX_VALUE;
        }
        return toolOutputMaxChars + TOOL_OUTPUT_READ_EXTRA_CHARS;
    }

    private TruncatedContent truncateContent(AgentRunTraceContentType type,
                                             String content,
                                             AgentRunTraceSettings.Snapshot snapshot) {
        int maxChars = switch (type) {
            case MODEL_OUTPUT -> snapshot.effectiveModelOutputMaxChars();
            case RAW_HTTP -> snapshot.rawHttpMaxChars();
            case TOOL_OUTPUT -> snapshot.toolOutputMaxChars();
            case PROMPT, REASONING, TOOL_PARAMS -> 0;
        };
        if (maxChars <= 0 || content.length() <= maxChars) {
            return new TruncatedContent(content, false);
        }
        int cutIndex = safeCutIndex(content, maxChars);
        return new TruncatedContent(content.substring(0, cutIndex) + TRUNCATED_SUFFIX, true);
    }

    /** 截断边界不拆开代理对，避免产生非法 UTF-16/UTF-8 字符。 */
    private static int safeCutIndex(String content, int maxChars) {
        int cut = Math.min(maxChars, content.length());
        if (cut > 0 && cut < content.length()
                && Character.isHighSurrogate(content.charAt(cut - 1))
                && Character.isLowSurrogate(content.charAt(cut))) {
            return cut - 1;
        }
        return cut;
    }

    /**
     * 按 100000 字符切片，切片边界落在代理对中间时向前退一格，保证每片都是合法字符序列。
     */
    static List<String> splitIntoChunks(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> chunks = new ArrayList<>();
        int length = content.length();
        int position = 0;
        while (position < length) {
            int end = Math.min(position + CHUNK_SIZE_CHARS, length);
            if (end < length
                    && Character.isHighSurrogate(content.charAt(end - 1))
                    && Character.isLowSurrogate(content.charAt(end))) {
                end--;
            }
            chunks.add(content.substring(position, end));
            position = end;
        }
        return chunks;
    }

    // ==================== 待写队列 ====================

    private boolean offerPending(PreparedTracePayload payload, long nowMillis) {
        long bytes = payload.estimatedBytes();
        pendingLock.lock();
        try {
            if (shutdown) {
                return false;
            }
            if (pendingMaxItems <= 0 || pendingMaxBytes <= 0) {
                return false;
            }
            if (pendingEntries.size() >= pendingMaxItems) {
                return false;
            }
            if (bytes > pendingMaxBytes - pendingBytes) {
                return false;
            }
            long sequence = ++pendingSequence;
            pendingEntries.put(sequence, new PendingEntry(sequence, payload, nowMillis));
            pendingBytes += bytes;
            return true;
        } finally {
            pendingLock.unlock();
        }
    }

    // ==================== 字节估算 ====================

    static long estimateModelCallBytes(String prompt,
                                       String reasoning,
                                       String modelOutput,
                                       AgentRunTraceRawHttp rawHttp) {
        long bytes = TASK_FIXED_OVERHEAD_BYTES;
        bytes += utf8Length(prompt);
        bytes += utf8Length(reasoning);
        bytes += utf8Length(modelOutput);
        if (rawHttp != null) {
            bytes += utf8Length(rawHttp.requestUrl());
            bytes += utf8Length(rawHttp.requestMethod());
            bytes += utf8Length(rawHttp.requestBody());
            bytes += utf8Length(rawHttp.responseBody());
            Integer statusCode = rawHttp.responseStatusCode();
            if (statusCode != null) {
                bytes += String.valueOf(statusCode).length();
            }
            bytes += estimateHeadersBytes(rawHttp.requestHeaders());
            bytes += estimateHeadersBytes(rawHttp.responseHeaders());
        }
        return bytes;
    }

    static long estimateToolCallBytes(String toolParams, ToolOutputSource toolOutput) {
        long bytes = TASK_FIXED_OVERHEAD_BYTES;
        bytes += utf8Length(toolParams);
        if (toolOutput != null) {
            bytes += toolOutput.estimateContentBytes();
        }
        return bytes;
    }

    private static long estimateHeadersBytes(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return 0L;
        }
        long bytes = 0L;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            bytes += utf8Length(entry.getKey());
            bytes += utf8Length(entry.getValue());
            bytes += HEADER_ENTRY_OVERHEAD_BYTES;
        }
        return bytes;
    }

    private static long estimatePreparedBytes(List<AgentRunTraceDetail> rows) {
        long bytes = TASK_FIXED_OVERHEAD_BYTES;
        for (AgentRunTraceDetail row : rows) {
            bytes += utf8Length(row.getContent());
            bytes += ROW_FIXED_OVERHEAD_BYTES;
        }
        return bytes;
    }

    /** 计算字符串按 UTF-8 编码后的字节数（不产生中间字节数组；孤立代理项按 3 字节保守计）。 */
    static long utf8Length(CharSequence text) {
        if (text == null) {
            return 0L;
        }
        long bytes = 0L;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < length
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    // ==================== 其他工具方法 ====================

    private boolean trySubmitTask(Runnable task, long estimatedBytes) {
        return executor.trySubmit(task, estimatedBytes);
    }

    private void safeRecordWriteFailure(String reason, String contentType, long bytes, long durationMs) {
        try {
            metrics.recordWriteFailure(reason, contentType, bytes, durationMs);
        } catch (Throwable ignored) {
            // 入口异常隔离：指标组件即使出现意外也不得影响调用方。
        }
    }

    private static boolean isValidIdentity(String runId, String traceId, OffsetDateTime occurredAt) {
        return runId != null && !runId.isBlank() && runId.length() <= MAX_RUN_ID_LENGTH
                && traceId != null && !traceId.isBlank() && traceId.length() <= MAX_TRACE_ID_LENGTH
                && occurredAt != null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    static String labelForTypes(Collection<AgentRunTraceContentType> types) {
        if (types == null || types.isEmpty()) {
            return CONTENT_LABEL_UNKNOWN;
        }
        if (types.size() == 1) {
            return types.iterator().next().code();
        }
        return CONTENT_LABEL_MULTI;
    }

    int pendingQueueSize() {
        pendingLock.lock();
        try {
            return pendingEntries.size();
        } finally {
            pendingLock.unlock();
        }
    }

    long pendingQueueBytes() {
        pendingLock.lock();
        try {
            return pendingBytes;
        } finally {
            pendingLock.unlock();
        }
    }

    int queuedTaskCount() {
        return executor.queuedCount();
    }

    int runningTaskCount() {
        return executor.runningCount();
    }

    int pendingInFlightCount() {
        pendingLock.lock();
        try {
            int count = 0;
            for (PendingEntry entry : pendingEntries.values()) {
                if (entry.inFlight) {
                    count++;
                }
            }
            return count;
        } finally {
            pendingLock.unlock();
        }
    }

    // ==================== 内部类型 ====================

    /**
     * 内容脱敏入口，默认直接调用 {@link AgentRunTraceCredentialMasker#maskWithResult}；
     * 抽出接口是为了在单元测试里验证传入参数与模拟脱敏失败，不改变生产行为。
     */
    @FunctionalInterface
    interface ContentMasker {
        AgentRunTraceCredentialMasker.MaskResult mask(String contentType,
                                                      String content,
                                                      Collection<String> knownSecretValues);
    }

    /**
     * 压缩工具输出原文读取回调：只在后台写入线程被调用，调用线程只传递引用、不做 I/O。
     */
    @FunctionalInterface
    public interface RawToolOutputReader {
        /**
         * 有界读取工具输出原文（例如通过 {@code ToolOutputRefService.read} 按 rawRef 分页读取，
         * 累计读到 {@code maxChars} 个字符即停止翻页）。
         *
         * @param maxChars 本次最多需要读取的字符数，始终为正；通常为配置的 toolOutputMaxChars 加 2，
         *                 多出的字符用于让写入服务判断是否确实还有更多内容并保留代理对边界判断
         * @return 原文（可能略多于 {@code maxChars} 或完整内容，交由写入服务按配置上限统一截断）；
         *         返回 null 或空串按读取失败降级处理
         * @throws Exception 读取失败时抛出，写入服务会保存压缩信封并记录降级
         */
        String read(int maxChars) throws Exception;
    }

    /**
     * 工具输出来源：直接文本，或压缩信封 + rawRef + 后台读取回调。
     */
    public static final class ToolOutputSource {
        private final String text;
        private final String rawRef;
        private final RawToolOutputReader rawReader;
        private final boolean compressed;

        private ToolOutputSource(String text, String rawRef, RawToolOutputReader rawReader, boolean compressed) {
            this.text = text;
            this.rawRef = rawRef;
            this.rawReader = rawReader;
            this.compressed = compressed;
        }

        /** 直接传完整文本工具输出（非压缩）。 */
        public static ToolOutputSource ofText(String text) {
            return new ToolOutputSource(text, null, null, false);
        }

        /**
         * 传压缩信封 + rawRef + 读取回调。
         *
         * <p>后台写入线程会先按本次快照的 toolOutputMaxChars 算出有界读取上限（上限 + 2）并调用
         * {@code rawReader.read(maxChars)} 读取原文；读取失败或返回空时保存
         * {@code envelope}，并把该内容行标记为 {@code content_truncated=true}、记录降级计数与日志。
         * {@code rawRef} 为空或 {@code rawReader} 为空时不调用回调，直接保存信封并记录降级。</p>
         *
         * @param envelope  压缩信封文本（去掉 rawRef 后的可读摘要信封）
         * @param rawRef    原始输出引用编号，例如持久化产物编号；可为空
         * @param rawReader 后台读取原文的回调；可为空
         */
        public static ToolOutputSource ofCompressed(String envelope,
                                                    String rawRef,
                                                    RawToolOutputReader rawReader) {
            return new ToolOutputSource(envelope, rawRef, rawReader, true);
        }

        boolean hasContent() {
            if (!compressed) {
                return text != null && !text.isEmpty();
            }
            return (text != null && !text.isEmpty())
                    || (rawRef != null && !rawRef.isEmpty())
                    || rawReader != null;
        }

        boolean isCompressed() {
            return compressed;
        }

        String text() {
            return text;
        }

        String rawRef() {
            return rawRef;
        }

        RawToolOutputReader rawReader() {
            return rawReader;
        }

        long estimateContentBytes() {
            return utf8Length(text) + utf8Length(rawRef);
        }
    }

    private interface RawTask {
        String runId();

        String traceId();

        OffsetDateTime occurredAt();

        String contentTypeLabel();

        long estimatedBytes();
    }

    private record ModelCallTask(String runId,
                                 String traceId,
                                 OffsetDateTime occurredAt,
                                 String promptContent,
                                 String reasoningContent,
                                 String modelOutputContent,
                                 AgentRunTraceRawHttp rawHttp,
                                 String contentTypeLabel,
                                 long estimatedBytes) implements RawTask {
    }

    private record ToolCallTask(String runId,
                                String traceId,
                                OffsetDateTime occurredAt,
                                String toolParams,
                                ToolOutputSource toolOutput,
                                String contentTypeLabel,
                                long estimatedBytes) implements RawTask {
    }

    private record PreparedItem(AgentRunTraceContentType type, String content, boolean truncated) {
    }

    private record PreparedChunkedItem(AgentRunTraceContentType type, List<String> chunks, boolean truncated) {
    }

    private record TruncatedContent(String content, boolean truncated) {
    }

    private record ResolvedContent(String content) {
    }

    private record ResolvedToolOutput(String content, boolean degraded, String degradeReason) {
    }

    private record PreparedTracePayload(String runId,
                                        String traceId,
                                        OffsetDateTime occurredAt,
                                        OffsetDateTime expiresAt,
                                        long callSeq,
                                        List<AgentRunTraceDetail> rows,
                                        long estimatedBytes,
                                        boolean containsRawHttp,
                                        String contentTypeLabel) {
    }

    private record ExpiredEntry(PendingEntry entry, long ageMillis) {
    }

    /** 单个日志事件的限频率窗口状态，按事件名在并发表中各存一条。 */
    private static final class LogWindowState {
        private long window = Long.MIN_VALUE;
        private int count;
    }

    private static final class PendingEntry {
        private final long sequence;
        private final PreparedTracePayload payload;
        private final long enqueuedAtMillis;
        private boolean inFlight;
        private String lastFailureReason = "db_error";

        private PendingEntry(long sequence, PreparedTracePayload payload, long enqueuedAtMillis) {
            this.sequence = sequence;
            this.payload = payload;
            this.enqueuedAtMillis = enqueuedAtMillis;
        }

        private long sequence() {
            return sequence;
        }

        private PreparedTracePayload payload() {
            return payload;
        }

        private long enqueuedAtMillis() {
            return enqueuedAtMillis;
        }

        private long estimatedBytes() {
            return payload.estimatedBytes();
        }
    }
}
