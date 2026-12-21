package world.willfrog.agent.platform.service;

import org.slf4j.Logger;

import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型调用入口接入运行轨迹长期留存时的公用小工具。
 *
 * <p>本类只服务于三个模型调用入口（{@link OpenRouterProviderRoutedChatModel}、
 * {@link DashScopeChatModel}、{@link FinanceMethodResolverModelService}），负责三件小事：</p>
 * <ol>
 *   <li>统一捕获写入服务调用异常（即使写入服务实现或其测试替身抛出 {@link Throwable}，也不翻转成功模型调用）；</li>
 *   <li>提取真实 HTTP 响应头，供长期留存的 {@code RAW_HTTP} 原始片段使用（不依赖 {@code RawHttpLogger}）；</li>
 *   <li>记录「provider 入口是否已经尝试写入长期明细」的线程级标记，供 Finance 补记分支避免重复写入。</li>
 * </ol>
 *
 * <p>标记只在同一次线程内、同一次模型调用紧邻的调用栈上使用：OpenRouter/DashScope 成功路径在调用写入服务后
 * 置位，Finance 每次调用模型前先清空、返回后立即消费并清空，避免线程复用导致标记残留。</p>
 */
final class ModelCallTraceHooks {

    private static final ThreadLocal<Boolean> PROVIDER_TRACE_WRITTEN = new ThreadLocal<>();

    private ModelCallTraceHooks() {
    }

    /** 清空当前线程的 provider 长期明细已写标记。 */
    static void clearProviderTraceWritten() {
        PROVIDER_TRACE_WRITTEN.remove();
    }

    /** 标记当前线程刚完成的 OpenRouter/DashScope 成功调用已尝试写入长期明细。 */
    static void markProviderTraceWritten() {
        PROVIDER_TRACE_WRITTEN.set(Boolean.TRUE);
    }

    /** 读取并清空当前线程的 provider 长期明细已写标记。 */
    static boolean consumeProviderTraceWritten() {
        boolean written = Boolean.TRUE.equals(PROVIDER_TRACE_WRITTEN.get());
        PROVIDER_TRACE_WRITTEN.remove();
        return written;
    }

    /**
     * 从 HTTP 响应对象提取真实响应头（同名多值以逗号加空格拼接，与现有 {@code RawHttpLogger.extractHeaders} 口径一致）。
     */
    static Map<String, String> extractResponseHeaders(HttpResponse<?> response) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (response == null || response.headers() == null) {
            return headers;
        }
        response.headers().map().forEach((key, values) -> {
            if (values != null && !values.isEmpty()) {
                headers.put(key, String.join(", ", values));
            }
        });
        return headers;
    }

    /**
     * 安全调用长期明细写入服务：捕获所有 {@link Throwable}，不改变模型调用结果。
     *
     * @return 是否真正发起了写入尝试（写入服务为空或 runId 为空时返回 false，供调用方决定是否标记已写）
     */
    static boolean safeWriteModelCall(AgentRunTraceDetailWriter writer,
                                      Logger log,
                                      String entryName,
                                      String runId,
                                      String traceId,
                                      OffsetDateTime occurredAt,
                                      String promptContent,
                                      String reasoningContent,
                                      String modelOutputContent,
                                      AgentRunTraceRawHttp rawHttp) {
        if (writer == null) {
            return false;
        }
        try {
            if (runId == null || runId.isBlank()) {
                log.warn("运行轨迹长期留存跳过模型调用写入（runId 为空）: entry={} traceId={}", entryName, traceId);
                return false;
            }
            writer.writeModelCall(runId, traceId, occurredAt, promptContent, reasoningContent,
                    modelOutputContent, rawHttp);
            return true;
        } catch (Throwable t) {
            // 写入服务自身已捕获所有异常；这里再兜底一次，确保测试替身或未来实现抛异常也不翻转成功调用。
            log.warn("运行轨迹长期留存模型调用写入异常（已忽略）: entry={} runId={} traceId={} error={}",
                    entryName, runId, traceId, t.getClass().getSimpleName());
            return true;
        }
    }
}
