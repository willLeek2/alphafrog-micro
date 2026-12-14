package world.willfrog.agent.platform.display;

import java.util.Map;

/**
 * 生成单行工具展示摘要所需的输入事实。
 *
 * @param toolName           工具英文名
 * @param displayName        工具中文短名（未登记时为 null）
 * @param arguments          调用参数（开始与结束摘要都可用于提取检索词等）
 * @param output             工具原始输出文本（异步完成事件从结果载荷中提取）
 * @param success            业务是否成功
 * @param rejectedByThrottle 是否被并发限流拒绝
 * @param budgetExceeded     是否因单工具调用次数上限被跳过
 * @param errorCode          失败错误码（可空）
 * @param errorMessage       失败说明（可空）
 * @param startPhase         true 表示开始阶段摘要，false 表示结束阶段摘要
 * @param durationMillis     可选的耗时毫秒数（异步终态写回可用）
 */
public record ToolDisplaySummaryContext(
        String toolName,
        String displayName,
        Map<String, Object> arguments,
        String output,
        boolean success,
        boolean rejectedByThrottle,
        boolean budgetExceeded,
        String errorCode,
        String errorMessage,
        boolean startPhase,
        Long durationMillis) {

    public static ToolDisplaySummaryContext forStart(String toolName,
                                                     String displayName,
                                                     Map<String, Object> arguments) {
        return new ToolDisplaySummaryContext(toolName, displayName, arguments, null, true,
                false, false, null, null, true, null);
    }

    public static ToolDisplaySummaryContext forFinish(String toolName,
                                                      String displayName,
                                                      Map<String, Object> arguments,
                                                      String output,
                                                      boolean success,
                                                      boolean rejectedByThrottle,
                                                      boolean budgetExceeded,
                                                      String errorCode,
                                                      String errorMessage,
                                                      Long durationMillis) {
        return new ToolDisplaySummaryContext(toolName, displayName, arguments, output, success,
                rejectedByThrottle, budgetExceeded, errorCode, errorMessage, false, durationMillis);
    }

    public static ToolDisplaySummaryContext forAsync(String toolName,
                                                     String displayName,
                                                     String output,
                                                     boolean success,
                                                     String errorCode,
                                                     String errorMessage,
                                                     Long durationMillis) {
        return new ToolDisplaySummaryContext(toolName, displayName, Map.of(), output, success,
                false, false, errorCode, errorMessage, false, durationMillis);
    }
}
