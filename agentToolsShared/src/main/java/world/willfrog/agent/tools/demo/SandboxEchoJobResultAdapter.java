package world.willfrog.agent.tools.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResultAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * executeSandboxEcho 的结果适配器（演示补丁，只用于验收）。
 *
 * <p>把沙箱终态结果整理成与 ToolRouter 通用信封一致的 JSON：成功时给 stdout，
 * 失败时给状态名、退出码与 stderr。同步返回与后台终态注入两条路共用这一个出口。</p>
 */
public final class SandboxEchoJobResultAdapter implements SandboxJobResultAdapter {

    private final ObjectMapper objectMapper;

    public SandboxEchoJobResultAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isSuccess(SandboxTerminalResultView result) {
        return "SUCCEEDED".equals(result.statusName())
                && result.exitCode() != null && result.exitCode() == 0;
    }

    @Override
    public String errorCodeOf(SandboxTerminalResultView result) {
        return "CANCELED".equals(result.statusName())
                ? "SANDBOX_ECHO_CANCELED" : "SANDBOX_ECHO_FAILED";
    }

    @Override
    public String formatTerminalResult(SandboxTerminalResultView result, Object formatContext) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", isSuccess(result));
        envelope.put("tool", SandboxEchoTool.TOOL_NAME);
        if (isSuccess(result)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("stdout", result.stdout() == null ? "" : result.stdout().trim());
            data.put("status", result.statusName());
            envelope.put("data", data);
        } else {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", errorCodeOf(result));
            error.put("message", "沙箱状态 " + result.statusName()
                    + "，退出码 " + result.exitCode());
            error.put("stderr", result.stderr() == null ? "" : result.stderr());
            envelope.put("error", error);
        }
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception serializationFailure) {
            throw new IllegalStateException("沙箱终态结果序列化失败", serializationFailure);
        }
    }

    @Override
    public PromptText formatTerminalResultText(SandboxTerminalResultView result, Object formatContext) {
        return PromptText.runtimeData(formatTerminalResult(result, formatContext));
    }
}
