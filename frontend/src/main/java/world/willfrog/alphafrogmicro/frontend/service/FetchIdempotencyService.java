package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminIdempotencyDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminIdempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
 * <p>流程（impl-contract.md 第 7 节）：
 * <ol>
 *   <li>先按 {@code (operatorId, action, idempotencyKey)} 查已有记录（不管 target_id）；</li>
 *   <li>已有记录且内容哈希不同 → 409 {@code IDEMPOTENCY_KEY_CONFLICT}；</li>
 *   <li>已有记录且状态 PROCESSING → 409 {@code IDEMPOTENCY_IN_PROGRESS}；</li>
 *   <li>已有记录且状态 COMPLETED → 直接重放保存的响应 JSON，并加 {@code idempotentReplay=true}；</li>
 *   <li>没有记录 → 插入占位行（target_id='pending'，状态 PROCESSING）；插入返回 0（并发冲突）就重新按第 1 步判断；</li>
 *   <li>在同一个数据库事务里执行业务创建回调（校验、配额、插入批次与任务、审计）并
 *       {@code completePlaceholder} 把占位行改成 target_id=jobUuid、状态 COMPLETED、response_json=响应 JSON；</li>
 *   <li>任何异常（校验失败、配额超限、数据库回滚等）都会删除占位行后再把异常抛出。</li>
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
    private final TransactionTemplate transactionTemplate;

    public FetchIdempotencyService(AdminIdempotencyDao adminIdempotencyDao,
                                   PlatformTransactionManager transactionManager) {
        this(adminIdempotencyDao, new TransactionTemplate(transactionManager));
    }

    /** 单元测试可直接注入 TransactionTemplate（例如用回调式假事务管理器）。 */
    FetchIdempotencyService(AdminIdempotencyDao adminIdempotencyDao,
                            TransactionTemplate transactionTemplate) {
        this.adminIdempotencyDao = adminIdempotencyDao;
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

        AdminIdempotency existing = adminIdempotencyDao.findByKey(operatorId, action, key);
        if (existing != null) {
            return handleExisting(existing, requestHash);
        }

        int inserted = adminIdempotencyDao.insertProcessing(
                operatorId, action, PLACEHOLDER_TARGET_ID, key, requestHash, STATUS_PROCESSING, "{}");
        if (inserted == 0) {
            AdminIdempotency again = adminIdempotencyDao.findByKey(operatorId, action, key);
            if (again == null) {
                // 极罕见：占位冲突后立刻被失败请求删掉，按处理中返回让调用方稍后重试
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

        try {
            CreateOutcome outcome = transactionTemplate.execute(status -> {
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
                return created;
            });
            if (outcome == null) {
                throw new IllegalStateException("创建事务没有返回结果");
            }
            return new IdempotencyResult(outcome.response(), false, outcome.targetId());
        } catch (RuntimeException | Error e) {
            try {
                adminIdempotencyDao.deleteById(placeholderId);
            } catch (Exception cleanupError) {
                log.error("幂等占位记录清理失败 id={}，可能残留 PROCESSING 占位行，请人工检查", placeholderId, cleanupError);
            }
            throw e;
        }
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
