package world.willfrog.alphafrogmicro.frontend.controller.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.time.LocalDate;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * RAG 元数据查询 / 状态更新公网侧入口。
 *
 * <p>校验当前 JWT 主体为启用状态的管理员用户，通过后经注册中心调用资讯服务。
 * 按指数成分股筛选（{@code tsCode.type == "select"}）在本网关展开：逐个指数调用行情服务的
 * 成分股接口，把成分股代码去重合并成裸代码数组后再转发，资讯服务不再做跨库子查询。</p>
 */
@RestController
@RequestMapping("/rag/records")
@Slf4j
public class RagRecordController {

    /** 知识库记录日期与成分股交易日同用北京时间零点毫秒口径。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;
    private static final long ONE_DAY_MS = 86_400_000L;

    private final AdminUserAccessService adminUserAccessService;
    private final ExternalInfoDubboService externalInfoDubboService;
    private final DomesticIndexService domesticIndexService;

    public RagRecordController(AdminUserAccessService adminUserAccessService,
                               ExternalInfoDubboService externalInfoDubboService,
                               @Qualifier("domesticPageIndexService") DomesticIndexService domesticIndexService) {
        this.adminUserAccessService = adminUserAccessService;
        this.externalInfoDubboService = externalInfoDubboService;
        this.domesticIndexService = domesticIndexService;
    }

    @PostMapping("/list-unprocessed")
    public ResponseEntity<?> listUnprocessed(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized listUnprocessed attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        Map<String, Object> request = body == null ? new LinkedHashMap<>() : body;
        if (isSelectTsCode(request)) {
            List<String> codes;
            try {
                codes = expandSelectTsCode(request.get("tsCode"));
            } catch (IllegalArgumentException e) {
                // 请求里的指数筛选条件不合法：返回 400 并说明原因
                log.info("[RagRecordController] Invalid select tsCode: {}", e.getMessage());
                return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
            } catch (Exception e) {
                // 取成分股的远程调用失败不能当作空成分股（否则会被当成该指数没有记录）
                log.error("[RagRecordController] Failed to expand index members: {}", e.getMessage());
                return RagAdminDubboBodies.failedToFetchIndexMembers();
            }
            // 展开结果改写成裸代码数组（可能为空数组，服务端按原语义返回 0 条）再走原有转换
            Map<String, Object> expanded = new LinkedHashMap<>(request);
            expanded.put("tsCode", codes);
            request = expanded;
        }
        try {
            var response = externalInfoDubboService.ragListUnprocessed(RagAdminDubboBodies.listRequest(request));
            log.info("[RagRecordController] Dubbo listUnprocessed status={}", response.getHttpStatus());
            return RagAdminDubboBodies.listResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragListUnprocessed: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }

    @PostMapping("/mark-oss-uploaded")
    public ResponseEntity<?> markOssUploaded(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized markOssUploaded attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragMarkOssUploaded(RagAdminDubboBodies.markRequest(body));
            log.info("[RagRecordController] Dubbo markOssUploaded status={}", response.getHttpStatus());
            return RagAdminDubboBodies.markResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragMarkOssUploaded: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }

    @PostMapping("/mark-vectorized")
    public ResponseEntity<?> markVectorized(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized markVectorized attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragMarkVectorized(RagAdminDubboBodies.markRequest(body));
            log.info("[RagRecordController] Dubbo markVectorized status={}", response.getHttpStatus());
            return RagAdminDubboBodies.markResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragMarkVectorized: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }

    /** 判断请求里的 tsCode 是否是「按指数成分股筛选」形态：对象且 type == "select"。 */
    private static boolean isSelectTsCode(Map<String, Object> body) {
        Object tsCode = body.get("tsCode");
        return tsCode instanceof Map<?, ?> select && "select".equals(String.valueOf(select.get("type")));
    }

    /**
     * 把按指数筛选的条件展开成去重后的成分股代码列表。
     *
     * <p>成员日期口径：{@code member_date_from} 的北京时间零点毫秒为起点；{@code member_date_to}
     * 的北京时间零点毫秒加一天减一毫秒为终点（原 SQL 是 {@code >= from AND < to + 一天}，
     * 成分股接口是闭区间 BETWEEN，两者取值集合一致）。没给起点传 0、没给终点传当前毫秒，取全部历史。</p>
     *
     * @throws IllegalArgumentException 条件结构不对、index_codes 为空或日期格式错误（网关回 400）
     * @throws Exception                成分股远程调用失败（网关回 500，不当作空成分股）
     */
    private List<String> expandSelectTsCode(Object tsCodeValue) {
        Map<?, ?> select = (Map<?, ?>) tsCodeValue;
        if (!(select.get("conditions") instanceof Map<?, ?> conditions)) {
            throw new IllegalArgumentException("tsCode.conditions 必须是对象");
        }
        if (!(conditions.get("index_codes") instanceof List<?> indexCodes) || indexCodes.isEmpty()) {
            throw new IllegalArgumentException("tsCode.conditions.index_codes 不能为空");
        }
        long startDate = 0L;
        long endDate = System.currentTimeMillis();
        Object dateFrom = conditions.get("member_date_from");
        if (dateFrom != null && !String.valueOf(dateFrom).isBlank()) {
            startDate = yyyymmddToMs(String.valueOf(dateFrom).trim(), "member_date_from");
        }
        Object dateTo = conditions.get("member_date_to");
        if (dateTo != null && !String.valueOf(dateTo).isBlank()) {
            endDate = yyyymmddToMs(String.valueOf(dateTo).trim(), "member_date_to") + ONE_DAY_MS - 1;
        }
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (Object item : indexCodes) {
            if (item == null) {
                continue;
            }
            String indexCode = String.valueOf(item);
            DomesticIndexWeightByTsCodeAndDateRangeResponse response =
                    domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                            DomesticIndexWeightByTsCodeAndDateRangeRequest.newBuilder()
                                    .setTsCode(indexCode)
                                    .setStartDate(startDate)
                                    .setEndDate(endDate)
                                    .build());
            response.getItemsList().forEach(weight -> {
                if (!weight.getConCode().isBlank()) {
                    codes.add(weight.getConCode());
                }
            });
        }
        return new ArrayList<>(codes);
    }

    /** 把 yyyyMMdd 日期换成北京时间零点毫秒；格式错误抛 IllegalArgumentException（网关回 400）。 */
    private static long yyyymmddToMs(String yyyymmdd, String fieldName) {
        try {
            return LocalDate.parse(yyyymmdd, YYYYMMDD).atStartOfDay(ZONE).toInstant().toEpochMilli();
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(fieldName + " 必须是 yyyyMMdd 格式的日期: " + yyyymmdd);
        }
    }
}
