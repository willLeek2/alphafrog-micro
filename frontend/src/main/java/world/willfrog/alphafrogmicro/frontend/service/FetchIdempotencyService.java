package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminIdempotencyDao;
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminIdempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 管理员抓取批次创建的幂等执行器（表 {@code alphafrog_admin_idempotency}）。
 *
 * <p>幂等键由请求头 {@code Idempotency-Key} 传入，范围是「同一操作人 + 同一动作
 * FETCH_JOB_CREATE + 同一个键」。请求内容的哈希是请求体规范化 JSON（所有对象键按字典序排序）
 * 的 SHA-256 十六进制字符串。</p>
 *
 * <p>流程（impl-contract.md 第 7 节，v1.7 平台 01 并发修复）：
 * <ol>
 *   <li>在同一个数据库事务里先对 {@code (operatorId, action, idempotencyKey)} 获取 PostgreSQL
 *       事务级咨询锁（{@code pg_advisory_xact_lock}，事务提交或回滚时自动释放），保证同一个键
 *       在同一时刻只有一个请求在做「查询 → 插占位 → 创建批次 → 改完成」；</li>
 *   <li>按 {@code (operatorId, action, idempotencyKey)} 查已有记录（不管 target_id）；</li>
 *   <li>已有记录且内容哈希不同 → 409 {@code IDEMPOTENCY_KEY_CONFLICT}；</li>
 *   <li>已有记录且状态 PROCESSING → 409 {@code IDEMPOTENCY_IN_PROGRESS}；</li>
 *   <li>已有记录且状态 COMPLETED → 直接重放保存的响应 JSON，并加 {@code idempotentReplay=true}；</li>
 *   <li>没有记录 → 插入占位行（target_id='pending'，状态 PROCESSING）；插入返回 0 就重新按第 2 步判断；</li>
 *   <li>在同一个事务里执行业务创建回调（校验、配额、插入批次与任务、审计）并
 *       {@code completePlaceholder} 把占位行改成 target_id=jobUuid、状态 COMPLETED、response_json=响应 JSON；</li>
 *   <li>任何异常都会让整个事务回滚，占位行随之消失，不需要再单独删除占位行。</li>
 * </ol>
 * </p>
 *
 * <p>注意：{@link #execute} 自己用 {@link TransactionTemplate} 开启事务，并且只有事务提交成功后
 * 才返回，调用方拿到结果后再触发异步派发，保证派发线程一定能查到已提交的任务。</p>
 */
@Service
@Slf4j
public class FetchIdempotencyService {

    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String PLACEHOLDER_TARGET_ID = "pending";
    public static final int MAX_KEY_LENGTH = 128;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final AdminIdempotencyDao adminIdempotencyDao;
    private final FetchAdvisoryLockDao advisoryLockDao;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public FetchIdempotencyService(AdminIdempotencyDao adminIdempotencyDao,
                                   FetchAdvisoryLockDao advisoryLockDao,
                                   PlatformTransactionManager transactionManager) {
        this(adminIdempotencyDao, advisoryLockDao, new TransactionTemplate(transactionManager));
    }

    /** 单元测试可直接注入 TransactionTemplate（例如用回调式假事务管理器）。 */
    FetchIdempotencyService(AdminIdempotencyDao adminIdempotencyDao,
                            FetchAdvisoryLockDao advisoryLockDao,
                            TransactionTemplate transactionTemplate) {
        this.adminIdempotencyDao = adminIdempotencyDao;
        this.advisoryLockDao = advisoryLockDao;
        this.transactionTemplate = transactionTemplate;
    }

    /** 业务创建结果：目标标识（批次 jobUuid）与要保存/返回的响应体。 */
    public record CreateOutcome(String targetId, Map<String, Object> response) {
    }

    /** 幂等执行结果：response 为返回体，replay=true 表示命中了已完成的同键同内容请求。 */
    public record IdempotencyResult(Map<String, Object> response, boolean replay, String targetId) {
    }

    /**
     * 校验 Idempotency-Key 请求头：缺失、空白或超过 128 个字符都返回 400 {@code IDEMPOTENCY_KEY_REQUIRED}。
     */
    public static String validateKeyHeader(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw FetchApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "缺少 Idempotency-Key 请求头（不能为空）");
        }
        if (rawKey.length() > MAX_KEY_LENGTH) {
            throw FetchApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key 请求头长度不能超过 " + MAX_KEY_LENGTH + " 个字符（当前 " + rawKey.length() + "）");
        }
        return rawKey;
    }

    /**
     * 计算请求体的规范化哈希（SHA-256 十六进制）。
     */
    public static String requestHash(Object body) {
        return sha256Hex(canonicalJson(body));
    }

    /** 把任意 JSON 可序列化对象转成「对象键按字典序排序」的规范化 JSON 字符串。 */
    public static String canonicalJson(Object body) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("无法规范化请求体用于幂等哈希: " + e.getMessage(), e);
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * 幂等执行一次创建操作。
     *
     * @param operatorId  操作人（管理员 userId 字符串）
     * @param action      幂等动作名（批次创建固定 FETCH_JOB_CREATE）
     * @param rawKey      请求头 Idempotency-Key 原值
     * @param requestHash 请求内容规范化哈希
     * @param creator     在事务里执行的业务创建回调（入参是占位行 id，返回 targetId 与响应体）
     * @return 幂等结果；首次创建 replay=false，重放 replay=true 且响应带 idempotentReplay=true
     */
    public IdempotencyResult execute(String operatorId, String action, String rawKey, String requestHash,
                                     Function<Long, CreateOutcome> creator) {
        String key = validateKeyHeader(rawKey);
        if (operatorId == null || operatorId.isBlank()) {
            throw new IllegalArgumentException("operatorId 不能为空");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action 不能为空");
        }
        if (requestHash == null || requestHash.isBlank()) {
            throw new IllegalArgumentException("requestHash 不能为空");
        }

        int lockKey = FetchAdvisoryLockKeys.idempotencyKey(operatorId, action, key);
        IdempotencyResult result;
        try {
            result = transactionTemplate.execute(status -> {
                // 固定加锁顺序第一步：幂等键事务级咨询锁。之后 creator 内部（创建批次）才会获取管理员配额锁。
                advisoryLockDao.acquireXactLock(FetchAdvisoryLockKeys.IDEMPOTENCY_NAMESPACE, lockKey);

                AdminIdempotency existing = adminIdempotencyDao.findByKey(operatorId, action, key);
                if (existing != null) {
                    return handleExisting(existing, requestHash);
                }

                int inserted = adminIdempotencyDao.insertProcessing(
                        operatorId, action, PLACEHOLDER_TARGET_ID, key, requestHash, STATUS_PROCESSING, "{}");
                if (inserted == 0) {
                    AdminIdempotency again = adminIdempotencyDao.findByKey(operatorId, action, key);
                    if (again == null) {
                        // 极端异常：占位冲突后记录又不存在，按处理中返回让调用方稍后重试
                        throw FetchApiException.conflict("IDEMPOTENCY_IN_PROGRESS",
                                "相同 Idempotency-Key 的请求正在处理中，请稍后重试");
                    }
                    return handleExisting(again, requestHash);
                }

                AdminIdempotency placeholder = adminIdempotencyDao.findByKey(operatorId, action, key);
                if (placeholder == null || placeholder.getId() == null) {
                    throw new IllegalStateException("幂等占位记录写入后无法查询到，无法继续创建批次");
                }
                Long placeholderId = placeholder.getId();

                // 业务创建、配额检查、插入任务、完成占位行全在同一个事务里：
                // 任何异常都会整体回滚，占位行不会残留为 PROCESSING。
                CreateOutcome created = creator.apply(placeholderId);
                if (created == null || created.targetId() == null || created.targetId().isBlank()) {
                    throw new IllegalStateException("创建回调没有返回有效的目标标识");
                }
                if (created.response() == null) {
                    throw new IllegalStateException("创建回调没有返回响应体");
                }
                int completed = adminIdempotencyDao.completePlaceholder(
                        placeholderId, created.targetId(), STATUS_COMPLETED, JSON.toJSONString(created.response()));
                if (completed != 1) {
                    throw new IllegalStateException("幂等占位记录完成失败，影响行数=" + completed);
                }
                return new IdempotencyResult(created.response(), false, created.targetId());
            });
        } catch (RuntimeException | Error e) {
            log.warn("幂等创建失败，事务已回滚，占位记录不会残留：operatorId={} action={} key={} 原因={}",
                    operatorId, action, key, e.getMessage());
            throw e;
        }
        if (result == null) {
            throw new IllegalStateException("幂等创建事务没有返回结果");
        }
        return result;
    }

    /**
     * 运维清理：删除早于 {@code cutoff} 仍处于 PROCESSING 状态的残留占位记录，返回删除条数。
     *
     * <p>正常请求在单个事务内完成或回滚，不会留下占位记录；本方法用于清理旧版本遗留在
     * {@code alphafrog_admin_idempotency} 里的 PROCESSING 记录（等价 SQL：
     * {@code DELETE FROM alphafrog_admin_idempotency WHERE status = 'PROCESSING' AND updated_at < :cutoff}）。
     * 调用时应传入明显早于当前时间的 cutoff（例如 10 分钟前），避免删掉正在处理的请求。</p>
     */
    public int cleanupStaleProcessing(OffsetDateTime cutoff) {
        if (cutoff == null) {
            throw new IllegalArgumentException("cutoff 不能为空");
        }
        return adminIdempotencyDao.deleteStaleProcessing(cutoff);
    }

    private IdempotencyResult handleExisting(AdminIdempotency existing, String requestHash) {
        if (!Objects.equals(existing.getRequestHash(), requestHash)) {
            throw FetchApiException.conflict("IDEMPOTENCY_KEY_CONFLICT",
                    "同一个 Idempotency-Key 已被用于内容不同的请求，请使用新的 Idempotency-Key");
        }
        if (STATUS_PROCESSING.equalsIgnoreCase(existing.getStatus())) {
            throw FetchApiException.conflict("IDEMPOTENCY_IN_PROGRESS",
                    "相同 Idempotency-Key 的请求正在处理中，请稍后重试");
        }
        if (!STATUS_COMPLETED.equalsIgnoreCase(existing.getStatus())) {
            throw FetchApiException.conflict("IDEMPOTENCY_IN_PROGRESS",
                    "相同 Idempotency-Key 的请求状态异常（" + existing.getStatus() + "），请稍后重试");
        }
        Map<String, Object> stored;
        try {
            JSONObject parsed = JSON.parseObject(existing.getResponseJson());
            stored = parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception e) {
            throw new IllegalStateException("已完成的幂等记录 response_json 无法解析，id=" + existing.getId(), e);
        }
        stored.put("idempotentReplay", true);
        return new IdempotencyResult(stored, true, existing.getTargetId());
    }
}
