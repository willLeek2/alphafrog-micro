package world.willfrog.agent.tools.python;

import world.willfrog.agent.platform.finance.FinanceToolResultFormatter;
import world.willfrog.agent.platform.prompt.TerminalResultPromptTexts;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResultAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;

import java.util.List;

/**
 * executePython 的结果适配器：终态结果到模型文本的唯一出口。
 *
 * <p>格式化逻辑从原 {@code PythonSandboxTools.formatResult} 逐字搬入：进程 exit code 为 0
 * 时走成功包装；非零时仍附带 stdout/stderr 到失败详情，方便模型读取输出内容的同时
 * 识别执行失败。formatContext 只接受 {@link FinanceToolResultFormatter.FailureDetail} 或 null。</p>
 */
public final class PythonSandboxJobResultAdapter implements SandboxJobResultAdapter {

    private final FinanceToolResultFormatter financeToolResultFormatter;
    private final TerminalResultPromptTexts promptTexts;

    public PythonSandboxJobResultAdapter(FinanceToolResultFormatter financeToolResultFormatter) {
        this(financeToolResultFormatter, null);
    }

    public PythonSandboxJobResultAdapter(FinanceToolResultFormatter financeToolResultFormatter,
                                         TerminalResultPromptTexts promptTexts) {
        this.financeToolResultFormatter = financeToolResultFormatter;
        this.promptTexts = promptTexts;
    }

    /** 业务成功判定：SUCCEEDED 且退出码为 0（与结果接收侧的既有口径一致）。 */
    @Override
    public boolean isSuccess(SandboxTerminalResultView result) {
        return "SUCCEEDED".equals(result.statusName())
                && result.exitCode() != null && result.exitCode() == 0;
    }

    @Override
    public String errorCodeOf(SandboxTerminalResultView result) {
        if (isWorkspaceDirty(result.statusName(), result.nativePayload())) {
            return "WORKSPACE_DIRTY";
        }
        if ("RESULT_LOST".equals(result.statusName())) {
            return "PYTHON_RESULT_LOST";
        }
        return "CANCELED".equals(result.statusName())
                ? "PYTHON_EXECUTION_CANCELED" : "PYTHON_EXECUTION_FAILED";
    }

    /** 排队任务因同一工作区前一个任务失败而被跳过时，沙箱在资源用量中给出明确原因。 */
    public static boolean isWorkspaceDirty(String statusName, Object nativePayload) {
        return "FAILED".equals(statusName)
                && nativePayload instanceof TaskResultResponse response
                && response.hasResourceUsage()
                && "WORKSPACE_DIRTY".equals(response.getResourceUsage().getExitReason());
    }

    @Override
    public String formatTerminalResult(SandboxTerminalResultView result, Object formatContext) {
        return formatTerminalResult(result, formatContext, false,
                financeToolResultFormatter::formatSuccess, financeToolResultFormatter::formatFailure);
    }

    @Override
    public PromptText formatTerminalResultText(SandboxTerminalResultView result, Object formatContext) {
        return formatTerminalResult(result, formatContext, true,
                financeToolResultFormatter::formatSuccessText, financeToolResultFormatter::formatFailureText);
    }

    private <T> T formatTerminalResult(SandboxTerminalResultView result, Object formatContext, boolean withSources,
                                        SuccessFormat<T> successFormat, FailureFormat<T> failureFormat) {
        FinanceToolResultFormatter.FailureDetail guidance = formatContext instanceof FinanceToolResultFormatter.FailureDetail detail
                ? detail : null;
        if (formatContext != null && guidance == null) {
            throw new IllegalArgumentException("Unsupported Python result format context");
        }
        String stdout = nvl(result.stdout());
        String stderr = nvl(result.stderr());

        if ("SUCCEEDED".equals(result.statusName())
                && result.exitCode() != null && result.exitCode() == 0) {
            return successFormat.format(stdout, List.of(), List.of());
        }

        boolean dirty = isWorkspaceDirty(result.statusName(), result.nativePayload());
        boolean resultLost = "RESULT_LOST".equals(result.statusName());
        boolean retryable = !dirty && !resultLost && Boolean.TRUE.equals(result.retryable());
        String errorCode = errorCodeOf(result);
        String message = "RESULT_LOST".equals(result.statusName()) ? "沙箱结果永久丢失"
                : dirty ? "同一 Run 的前一个任务失败，工作区已标脏；本任务未执行"
                : "CANCELED".equals(result.statusName())
                ? "Python 执行已取消" : "Python 执行失败";
        String action = resultLost ? "重新提交计算任务"
                : dirty ? "检查前一个任务的失败原因后，使用新的 Run 重新执行"
                : retryable ? "根据 stderr 修正代码或输入后重试"
                : "检查输入和资源限制；如问题持续，请联系管理员";
        FinanceToolResultFormatter.FailureDetail detail;
        if (guidance != null) {
            detail = new FinanceToolResultFormatter.FailureDetail(errorCode, guidance.message(), retryable,
                    guidance.action(), guidance.messagePrompt(), guidance.actionPrompt());
        } else if (withSources) {
            if (promptTexts == null) {
                throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                        "Python终态操作建议未配置正文来源");
            }
            String fragment = resultLost ? "pythonResultLostAction" : dirty ? "pythonWorkspaceDirtyAction"
                    : retryable ? "pythonRetryableFailureAction" : "pythonNonRetryableFailureAction";
            detail = FinanceToolResultFormatter.FailureDetail.withPrompts(errorCode, PromptText.runtimeData(message),
                    retryable, promptTexts.instruction(fragment));
        } else {
            detail = new FinanceToolResultFormatter.FailureDetail(errorCode, message, retryable, action);
        }
        return failureFormat.format(stdout, stderr, detail);
    }

    @FunctionalInterface
    private interface SuccessFormat<T> {
        T format(String stdout, List<FinanceToolResultFormatter.FinanceModelResult> results,
                 List<FinanceToolResultFormatter.ModelNotice> notices);
    }

    @FunctionalInterface
    private interface FailureFormat<T> {
        T format(String stdout, String stderr, FinanceToolResultFormatter.FailureDetail failure);
    }

    private static String nvl(String text) {
        return text == null ? "" : text;
    }
}
