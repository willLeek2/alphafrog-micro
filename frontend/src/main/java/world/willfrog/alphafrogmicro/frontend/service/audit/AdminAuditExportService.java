package world.willfrog.alphafrogmicro.frontend.service.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditExportRequestDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminOperationAuditDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditExportRequest;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationAuditLog;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleConfig;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleSettings;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminAuditExportService {

    private final AdminAuditExportRequestDao exportRequestDao;
    private final AdminOperationAuditDao auditDao;
    private final AdminOperationAuditService auditService;
    private final AdminConsoleConfig adminConsoleConfig;

    @Transactional(rollbackFor = Exception.class)
    public AdminAuditExportRequest submit(AdminConsoleAccess access, OffsetDateTime rangeStart,
                                          OffsetDateTime rangeEnd, String reason) {
        if (rangeStart == null || rangeEnd == null || !rangeEnd.isAfter(rangeStart)) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "导出时间范围无效");
        }
        AdminAuditExportRequest request = new AdminAuditExportRequest();
        request.setRequestId(AdminOperationAuditService.newAuditId());
        request.setApplicantId(AdminOperationAuditService.userIdOf(access.user()));
        request.setApplicantUsername(access.username());
        request.setRangeStart(rangeStart);
        request.setRangeEnd(rangeEnd);
        request.setReason(reason == null ? "" : reason);
        request.setStatus(AdminOperationActions.EXPORT_STATUS_PENDING);
        OffsetDateTime now = OffsetDateTime.now();
        request.setCreatedAt(now);
        request.setUpdatedAt(now);
        exportRequestDao.insert(request);
        auditService.record(
                request.getApplicantId(),
                request.getApplicantUsername(),
                AdminOperationActions.ENTRY_CONSOLE,
                AdminOperationActions.AUDIT_EXPORT_REQUEST,
                AdminOperationActions.TARGET_AUDIT_EXPORT,
                request.getRequestId(),
                AdminOperationActions.RESULT_SUCCESS,
                Map.of("rangeStart", rangeStart.toString(), "rangeEnd", rangeEnd.toString())
        );
        return request;
    }

    public List<AdminAuditExportRequest> list(AdminConsoleAccess access, int page, int pageSize) {
        int actualPage = Math.max(page, 1);
        int actualSize = Math.min(Math.max(pageSize, 1), 100);
        int offset = (actualPage - 1) * actualSize;
        if (isApprover(access)) {
            return exportRequestDao.listRecent(actualSize, offset);
        }
        return exportRequestDao.listByApplicant(access.username(), actualSize, offset);
    }

    public int count(AdminConsoleAccess access) {
        if (isApprover(access)) {
            return exportRequestDao.countAll();
        }
        return exportRequestDao.countByApplicant(access.username());
    }

    @Transactional(rollbackFor = Exception.class)
    public AdminAuditExportRequest approve(AdminConsoleAccess reviewer, String requestId) {
        requireApprover(reviewer);
        AdminAuditExportRequest request = requireRequest(requestId);
        if (!AdminOperationActions.EXPORT_STATUS_PENDING.equals(request.getStatus())) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "申请不是待审批状态");
        }
        AdminConsoleSettings settings = adminConsoleConfig.current();
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime retentionStart = now.minusDays(settings.auditRetentionDays());
        if (request.getRangeStart().isBefore(retentionStart)) {
            throw FetchApiException.badRequest("INVALID_REQUEST",
                    "该日期前的记录已超过保留期，最早只能导出保留期内的记录");
        }
        List<AdminOperationAuditLog> rows = auditDao.listByCreatedRange(
                request.getRangeStart(), request.getRangeEnd());
        Path dir = Path.of(settings.auditExportStorageDir()).toAbsolutePath();
        Path file;
        try {
            Files.createDirectories(dir);
            file = dir.resolve("audit-export-" + request.getRequestId() + ".csv");
            Files.writeString(file, toCsv(rows), StandardCharsets.UTF_8);
            deleteFileIfTransactionRollsBack(file);
            request.setFilePath(file.toString());
        } catch (FetchApiException e) {
            throw e;
        } catch (Exception e) {
            log.error("生成审计导出文件失败 requestId={}", requestId, e);
            throw FetchApiException.internalError("INTERNAL_ERROR", "生成导出文件失败");
        }
        request.setStatus(AdminOperationActions.EXPORT_STATUS_APPROVED);
        request.setReviewedBy(reviewer.username());
        request.setReviewedAt(now);
        request.setRecordCount(rows.size());
        request.setFileExpiresAt(now.plusHours(settings.auditExportFileRetentionHours()));
        exportRequestDao.updateReview(request);
        auditService.record(
                AdminOperationAuditService.userIdOf(reviewer.user()),
                reviewer.username(),
                AdminOperationActions.ENTRY_CONSOLE,
                AdminOperationActions.AUDIT_EXPORT_APPROVE,
                AdminOperationActions.TARGET_AUDIT_EXPORT,
                request.getRequestId(),
                AdminOperationActions.RESULT_SUCCESS,
                Map.of("recordCount", rows.size())
        );
        auditService.record(
                request.getApplicantId(),
                request.getApplicantUsername(),
                AdminOperationActions.ENTRY_CONSOLE,
                AdminOperationActions.EXPORT_DATA,
                AdminOperationActions.TARGET_AUDIT_EXPORT,
                request.getRequestId(),
                AdminOperationActions.RESULT_SUCCESS,
                Map.of("approvedBy", reviewer.username())
        );
        return request;
    }

    @Transactional(rollbackFor = Exception.class)
    public AdminAuditExportRequest reject(AdminConsoleAccess reviewer, String requestId, String reason) {
        requireApprover(reviewer);
        AdminAuditExportRequest request = requireRequest(requestId);
        if (!AdminOperationActions.EXPORT_STATUS_PENDING.equals(request.getStatus())) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "申请不是待审批状态");
        }
        request.setStatus(AdminOperationActions.EXPORT_STATUS_REJECTED);
        request.setReviewedBy(reviewer.username());
        request.setReviewedAt(OffsetDateTime.now());
        exportRequestDao.updateReview(request);
        Map<String, Object> detail = new LinkedHashMap<>();
        if (reason != null && !reason.isBlank()) {
            detail.put("reason", reason);
        }
        auditService.record(
                AdminOperationAuditService.userIdOf(reviewer.user()),
                reviewer.username(),
                AdminOperationActions.ENTRY_CONSOLE,
                AdminOperationActions.AUDIT_EXPORT_REJECT,
                AdminOperationActions.TARGET_AUDIT_EXPORT,
                request.getRequestId(),
                AdminOperationActions.RESULT_DENIED,
                detail
        );
        return request;
    }

    public AdminAuditExportRequest requireDownloadable(AdminConsoleAccess access, String requestId) {
        AdminAuditExportRequest request = requireRequest(requestId);
        if (!canView(access, request)) {
            throw AdminAccessDeniedException.forbidden();
        }
        if (!AdminOperationActions.EXPORT_STATUS_APPROVED.equals(request.getStatus())) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "文件尚未生成");
        }
        if (request.getFileExpiresAt() != null && request.getFileExpiresAt().isBefore(OffsetDateTime.now())) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "导出文件已过期");
        }
        if (request.getFilePath() == null || request.getFilePath().isBlank()) {
            throw FetchApiException.notFound("NOT_FOUND", "导出文件不存在");
        }
        return request;
    }

    private void deleteFileIfTransactionRollsBack(Path file) {
        if (file == null || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) {
                    return;
                }
                try {
                    Files.deleteIfExists(file);
                } catch (Exception e) {
                    log.warn("事务回滚后删除导出文件失败 path={}", file, e);
                }
            }
        });
    }

    private void requireApprover(AdminConsoleAccess access) {
        if (!isApprover(access)) {
            throw AdminAccessDeniedException.forbidden();
        }
    }

    boolean isApprover(AdminConsoleAccess access) {
        AdminConsoleSettings settings = adminConsoleConfig.current();
        String username = access.username();
        return username != null && settings.auditExportApproverUsernames().stream()
                .anyMatch(item -> item.equalsIgnoreCase(username));
    }

    private boolean canView(AdminConsoleAccess access, AdminAuditExportRequest request) {
        if (isApprover(access)) {
            return true;
        }
        String username = access.username();
        return username != null && username.equalsIgnoreCase(request.getApplicantUsername());
    }

    private AdminAuditExportRequest requireRequest(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "requestId is required");
        }
        AdminAuditExportRequest request = exportRequestDao.findByRequestId(requestId);
        if (request == null) {
            throw FetchApiException.notFound("NOT_FOUND", "导出申请不存在");
        }
        return request;
    }

    private String toCsv(List<AdminOperationAuditLog> rows) {
        StringBuilder csv = new StringBuilder();
        csv.append("operator_username,created_at,action,target_type,target_id,result\n");
        DateTimeFormatter formatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
        for (AdminOperationAuditLog row : rows) {
            csv.append(csvCell(row.getOperatorUsername())).append(',')
                    .append(csvCell(row.getCreatedAt() == null ? "" : formatter.format(row.getCreatedAt()))).append(',')
                    .append(csvCell(row.getAction())).append(',')
                    .append(csvCell(row.getTargetType())).append(',')
                    .append(csvCell(row.getTargetId())).append(',')
                    .append(csvCell(row.getResult())).append('\n');
        }
        return csv.toString();
    }

    private String csvCell(String value) {
        String raw = value == null ? "" : value;
        return '"' + raw.replace("\"", "\"\"") + '"';
    }

    public Map<String, Object> toMap(AdminAuditExportRequest request) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("requestId", request.getRequestId());
        map.put("applicantUsername", request.getApplicantUsername());
        map.put("rangeStart", request.getRangeStart());
        map.put("rangeEnd", request.getRangeEnd());
        map.put("reason", request.getReason());
        map.put("status", request.getStatus());
        map.put("reviewedBy", request.getReviewedBy());
        map.put("reviewedAt", request.getReviewedAt());
        map.put("recordCount", request.getRecordCount());
        map.put("fileExpiresAt", request.getFileExpiresAt());
        map.put("createdAt", request.getCreatedAt());
        map.put("updatedAt", request.getUpdatedAt());
        return map;
    }
}
