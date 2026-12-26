package world.willfrog.alphafrogmicro.frontend.service;

import jakarta.servlet.http.HttpServletRequest;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把被拒绝的写请求映射成审计里的原操作和目标。
 */
public final class AdminWriteActionMapper {

    public record MappedAction(String intendedAction, String targetType, String targetId) {
    }

    private static final Pattern FETCH_JOB_CANCEL =
            Pattern.compile("^/admin/fetch-jobs/([^/]+):cancel$");
    private static final Pattern FETCH_JOB_DELETE =
            Pattern.compile("^/admin/fetch-jobs/([^/]+)$");
    private static final Pattern FETCH_JOB_RETRY_FAILURES =
            Pattern.compile("^/admin/fetch-jobs/([^/]+):retry-failures$");
    private static final Pattern AGENT_RUN_STOP =
            Pattern.compile("^/admin/agent-runs/([^/]+)/stop$");
    private static final Pattern CREDIT_APPLICATION =
            Pattern.compile("^/admin/credit-applications/([^/]+)/(approve|reject)$");
    private static final Pattern USER_ROLE_OR_STATUS =
            Pattern.compile("^/admin/users/([^/]+)/(role|status)$");
    private static final Pattern USER_CREDIT_ADJUST =
            Pattern.compile("^/admin/users/([^/]+)/credit-adjust$");
    private static final Pattern CONFIG_WRITE =
            Pattern.compile("^/admin/configs/([^/]+)/.+$");
    private static final Pattern AUDIT_EXPORT_REVIEW =
            Pattern.compile("^/admin/console/audit-exports/([^/]+):(approve|reject)$");
    private static final Pattern AUDIT_EXPORT_FILE =
            Pattern.compile("^/admin/console/audit-exports/([^/]+)/file$");
    private static final Pattern CONSOLE_AGENT_RUN =
            Pattern.compile("^/admin/console/agent-runs/([^/]+)$");
    private static final Pattern CONSOLE_AGENT_RUN_EVENTS =
            Pattern.compile("^/admin/console/agent-runs/([^/]+)/events$");
    private static final Pattern CONSOLE_AGENT_RUN_TRACE_CALLS =
            Pattern.compile("^/admin/console/agent-runs/([^/]+)/trace-calls$");
    private static final Pattern CONSOLE_AGENT_RUN_TRACE_CALL =
            Pattern.compile("^/admin/console/agent-runs/([^/]+)/trace-call$");

    private AdminWriteActionMapper() {
    }

    public static MappedAction fromRequest(HttpServletRequest request) {
        if (request == null) {
            return new MappedAction("", "", "");
        }
        return from(request.getMethod(), request.getRequestURI());
    }

    public static MappedAction from(String method, String requestUri) {
        String normalizedMethod = method == null ? "" : method.trim().toUpperCase();
        String path = requestUri == null ? "" : requestUri.trim();
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        if (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }

        if ("POST".equals(normalizedMethod) && "/admin/fetch-jobs".equals(path)) {
            return new MappedAction(
                    AdminOperationActions.FETCH_JOB_CREATE,
                    AdminOperationActions.TARGET_FETCH_JOB,
                    "");
        }
        Matcher cancel = FETCH_JOB_CANCEL.matcher(path);
        if ("POST".equals(normalizedMethod) && cancel.matches()) {
            return new MappedAction(
                    AdminOperationActions.FETCH_JOB_CANCEL,
                    AdminOperationActions.TARGET_FETCH_JOB,
                    cancel.group(1));
        }
        Matcher retryFailures = FETCH_JOB_RETRY_FAILURES.matcher(path);
        if ("POST".equals(normalizedMethod) && retryFailures.matches()) {
            return new MappedAction(
                    AdminOperationActions.FETCH_JOB_RETRY_FAILURES,
                    AdminOperationActions.TARGET_FETCH_JOB,
                    retryFailures.group(1));
        }
        Matcher deleteJob = FETCH_JOB_DELETE.matcher(path);
        if ("DELETE".equals(normalizedMethod) && deleteJob.matches()
                && !path.contains(":")) {
            return new MappedAction(
                    AdminOperationActions.FETCH_JOB_DELETE,
                    AdminOperationActions.TARGET_FETCH_JOB,
                    deleteJob.group(1));
        }
        if ("POST".equals(normalizedMethod) && "/admin/fetch-tasks".equals(path)) {
            return new MappedAction(
                    AdminOperationActions.FETCH_TASK_CREATE,
                    AdminOperationActions.TARGET_FETCH_TASK,
                    "");
        }
        if ("POST".equals(normalizedMethod) && "/admin/fetch-tasks:retry".equals(path)) {
            return new MappedAction(
                    AdminOperationActions.FETCH_TASK_RETRY,
                    AdminOperationActions.TARGET_FETCH_TASK,
                    "");
        }
        Matcher stop = AGENT_RUN_STOP.matcher(path);
        if ("POST".equals(normalizedMethod) && stop.matches()) {
            return new MappedAction(
                    "AGENT_RUN_STOP",
                    AdminOperationActions.TARGET_AGENT_RUN,
                    stop.group(1));
        }
        Matcher credit = CREDIT_APPLICATION.matcher(path);
        if ("POST".equals(normalizedMethod) && credit.matches()) {
            return new MappedAction(
                    "CREDIT_APPLICATION_" + credit.group(2).toUpperCase(),
                    AdminOperationActions.TARGET_CREDIT_APPLICATION,
                    credit.group(1));
        }
        Matcher userField = USER_ROLE_OR_STATUS.matcher(path);
        if ("PUT".equals(normalizedMethod) && userField.matches()) {
            return new MappedAction(
                    "USER_" + userField.group(2).toUpperCase(),
                    AdminOperationActions.TARGET_USER,
                    userField.group(1));
        }
        Matcher creditAdjust = USER_CREDIT_ADJUST.matcher(path);
        if ("POST".equals(normalizedMethod) && creditAdjust.matches()) {
            return new MappedAction("USER_CREDIT_ADJUST", AdminOperationActions.TARGET_USER, creditAdjust.group(1));
        }
        Matcher config = CONFIG_WRITE.matcher(path);
        if (!normalizedMethod.isBlank() && !"GET".equals(normalizedMethod) && config.matches()) {
            return new MappedAction("CONFIG_WRITE", AdminOperationActions.TARGET_CONFIG, config.group(1));
        }
        if ("POST".equals(normalizedMethod) && "/admin/console/audit-exports".equals(path)) {
            return new MappedAction(
                    AdminOperationActions.AUDIT_EXPORT_REQUEST,
                    AdminOperationActions.TARGET_AUDIT_EXPORT,
                    "");
        }
        Matcher exportFile = AUDIT_EXPORT_FILE.matcher(path);
        if ("GET".equals(normalizedMethod) && exportFile.matches()) {
            return new MappedAction(
                    "AUDIT_EXPORT_DOWNLOAD",
                    AdminOperationActions.TARGET_AUDIT_EXPORT,
                    exportFile.group(1));
        }
        if ("GET".equals(normalizedMethod) && "/admin/console/agent-runs".equals(path)) {
            return new MappedAction(
                    AdminOperationActions.RUN_TRACE_VIEW,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    "");
        }
        Matcher consoleRun = CONSOLE_AGENT_RUN.matcher(path);
        if ("GET".equals(normalizedMethod) && consoleRun.matches()) {
            return new MappedAction(
                    AdminOperationActions.RUN_TRACE_VIEW,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    consoleRun.group(1));
        }
        Matcher consoleEvents = CONSOLE_AGENT_RUN_EVENTS.matcher(path);
        if ("GET".equals(normalizedMethod) && consoleEvents.matches()) {
            return new MappedAction(
                    AdminOperationActions.RUN_TRACE_VIEW,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    consoleEvents.group(1));
        }
        Matcher consoleCalls = CONSOLE_AGENT_RUN_TRACE_CALLS.matcher(path);
        if ("GET".equals(normalizedMethod) && consoleCalls.matches()) {
            return new MappedAction(
                    AdminOperationActions.RUN_TRACE_VIEW,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    consoleCalls.group(1));
        }
        Matcher consoleCall = CONSOLE_AGENT_RUN_TRACE_CALL.matcher(path);
        if ("GET".equals(normalizedMethod) && consoleCall.matches()) {
            return new MappedAction(
                    AdminOperationActions.RUN_TRACE_CALL_VIEW,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    consoleCall.group(1));
        }
        Matcher exportReview = AUDIT_EXPORT_REVIEW.matcher(path);
        if ("POST".equals(normalizedMethod) && exportReview.matches()) {
            String review = exportReview.group(2);
            return new MappedAction(
                    "approve".equals(review)
                            ? AdminOperationActions.AUDIT_EXPORT_APPROVE
                            : AdminOperationActions.AUDIT_EXPORT_REJECT,
                    AdminOperationActions.TARGET_AUDIT_EXPORT,
                    exportReview.group(1));
        }
        if (!normalizedMethod.isBlank() && !path.isBlank()) {
            return new MappedAction(normalizedMethod + " " + path, "", "");
        }
        return new MappedAction("", "", "");
    }
}
